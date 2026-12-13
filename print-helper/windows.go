//go:build windows

package main

import (
	"bufio"
	"errors"
	"fmt"
	"os"
	"unsafe"

	"golang.org/x/sys/windows"
	"golang.org/x/sys/windows/registry"
)

var (
	winspool          = windows.NewLazySystemDLL("winspool.drv")
	procOpenPrinter   = winspool.NewProc("OpenPrinterW")
	procClosePrinter  = winspool.NewProc("ClosePrinter")
	procStartDoc      = winspool.NewProc("StartDocPrinterW")
	procEndDoc        = winspool.NewProc("EndDocPrinter")
	procStartPage     = winspool.NewProc("StartPagePrinter")
	procEndPage       = winspool.NewProc("EndPagePrinter")
	procWritePrinter  = winspool.NewProc("WritePrinter")
	procEnumPrinters  = winspool.NewProc("EnumPrintersW")
	kernel32          = windows.NewLazySystemDLL("kernel32.dll")
	procAllocConsole  = kernel32.NewProc("AllocConsole")
	procAttachConsole = kernel32.NewProc("AttachConsole")
	procFreeConsole   = kernel32.NewProc("FreeConsole")
	user32            = windows.NewLazySystemDLL("user32.dll")
	procMessageBox    = user32.NewProc("MessageBoxW")
)

type docInfo1 struct {
	DocName    *uint16
	OutputFile *uint16
	Datatype   *uint16
}

type printerInfo4 struct {
	PrinterName *uint16
	ServerName  *uint16
	Attributes  uint32
}

type winSpooler struct{}

func newSpooler() Spooler { return winSpooler{} }

// Printers lists local printers and printer connections (shared printers), as Windows names them.
func (winSpooler) Printers() ([]string, error) {
	const flags = 0x2 | 0x4 // PRINTER_ENUM_LOCAL | PRINTER_ENUM_CONNECTIONS
	var needed, count uint32
	procEnumPrinters.Call(flags, 0, 4, 0, 0, uintptr(unsafe.Pointer(&needed)), uintptr(unsafe.Pointer(&count)))
	if needed == 0 {
		return nil, nil
	}
	buf := make([]byte, needed)
	r, _, err := procEnumPrinters.Call(flags, 0, 4, uintptr(unsafe.Pointer(&buf[0])), uintptr(needed),
		uintptr(unsafe.Pointer(&needed)), uintptr(unsafe.Pointer(&count)))
	if r == 0 {
		return nil, fmt.Errorf("cannot list printers: %w", err)
	}
	infos := unsafe.Slice((*printerInfo4)(unsafe.Pointer(&buf[0])), count)
	names := make([]string, 0, count)
	for _, p := range infos {
		names = append(names, windows.UTF16PtrToString(p.PrinterName))
	}
	return names, nil
}

// PrintRaw sends the bytes through the spooler untouched ("RAW"), which every thermal printer driver accepts.
// Printers with the newer XPS-only drivers take the same bytes as "XPS_PASS".
func (winSpooler) PrintRaw(printer, title string, data []byte) error {
	name, err := windows.UTF16PtrFromString(printer)
	if err != nil {
		return err
	}
	var h windows.Handle
	if r, _, err := procOpenPrinter.Call(uintptr(unsafe.Pointer(name)), uintptr(unsafe.Pointer(&h)), 0); r == 0 {
		return fmt.Errorf("printer %q is not installed on this computer (%v)", printer, err)
	}
	defer procClosePrinter.Call(uintptr(h))
	doc, _ := windows.UTF16PtrFromString(title)
	var job uintptr
	for _, dt := range []string{"RAW", "XPS_PASS"} {
		t, _ := windows.UTF16PtrFromString(dt)
		di := docInfo1{DocName: doc, Datatype: t}
		job, _, err = procStartDoc.Call(uintptr(h), 1, uintptr(unsafe.Pointer(&di)))
		if job != 0 {
			break
		}
	}
	if job == 0 {
		return fmt.Errorf("the printer refused the job (%v)", err)
	}
	defer procEndDoc.Call(uintptr(h))
	if r, _, err := procStartPage.Call(uintptr(h)); r == 0 {
		return fmt.Errorf("the printer refused the page (%v)", err)
	}
	defer procEndPage.Call(uintptr(h))
	for len(data) > 0 {
		var written uint32
		r, _, err := procWritePrinter.Call(uintptr(h), uintptr(unsafe.Pointer(&data[0])), uintptr(len(data)), uintptr(unsafe.Pointer(&written)))
		if r == 0 || written == 0 {
			return fmt.Errorf("writing to the printer failed (%v)", err)
		}
		data = data[written:]
	}
	return nil
}

// seal protects the device token for this Windows user (DPAPI): the settings file is useless on another account or PC.
func seal(b []byte) ([]byte, error) {
	in := windows.DataBlob{Size: uint32(len(b)), Data: &b[0]}
	var out windows.DataBlob
	if err := windows.CryptProtectData(&in, nil, nil, 0, nil, 0x1, &out); err != nil {
		return nil, err
	}
	defer windows.LocalFree(windows.Handle(unsafe.Pointer(out.Data)))
	return append([]byte(nil), unsafe.Slice(out.Data, out.Size)...), nil
}

func unseal(b []byte) ([]byte, error) {
	if len(b) == 0 {
		return nil, errors.New("empty")
	}
	in := windows.DataBlob{Size: uint32(len(b)), Data: &b[0]}
	var out windows.DataBlob
	if err := windows.CryptUnprotectData(&in, nil, nil, 0, nil, 0x1, &out); err != nil {
		return nil, err
	}
	defer windows.LocalFree(windows.Handle(unsafe.Pointer(out.Data)))
	return append([]byte(nil), unsafe.Slice(out.Data, out.Size)...), nil
}

const runKey = `Software\Microsoft\Windows\CurrentVersion\Run`

// setStartup starts the helper when this Windows user signs in (no administrator rights needed).
func setStartup(on bool) error {
	k, err := registry.OpenKey(registry.CURRENT_USER, runKey, registry.SET_VALUE)
	if err != nil {
		return err
	}
	defer k.Close()
	if !on {
		for _, name := range []string{"DineXPrintHelper", "TellexPrintHelper"} { // the second is the name before the rename
			if err := k.DeleteValue(name); err != nil && !errors.Is(err, registry.ErrNotExist) {
				return err
			}
		}
		return nil
	}
	exe, err := os.Executable()
	if err != nil {
		return err
	}
	_ = k.DeleteValue("TellexPrintHelper") // an entry from before the rename would start the old program too
	return k.SetStringValue("DineXPrintHelper", `"`+exe+`"`)
}

var instance windows.Handle

// singleInstance is false when the helper is already running for this user.
func singleInstance() bool {
	name, _ := windows.UTF16PtrFromString(`Local\DineXPrintHelper`)
	h, err := windows.CreateMutex(nil, false, name)
	if errors.Is(err, windows.ERROR_ALREADY_EXISTS) {
		return false
	}
	instance = h
	return true
}

var ownConsole bool

// showConsole gives the program (built without a console window) one: the command prompt it was started from, else a new one.
func showConsole() {
	const attachParent = ^uintptr(0)
	if r, _, _ := procAttachConsole.Call(attachParent); r == 0 {
		if r, _, _ := procAllocConsole.Call(); r == 0 {
			return
		}
		ownConsole = true
	}
	if f, err := os.OpenFile("CONOUT$", os.O_RDWR, 0); err == nil {
		os.Stdout, os.Stderr = f, f
	}
	if f, err := os.OpenFile("CONIN$", os.O_RDWR, 0); err == nil {
		os.Stdin = f
	}
}

func hideConsole() {
	if ownConsole {
		pause()
	}
	procFreeConsole.Call()
}

// pause keeps a window the helper opened itself on screen until Enter, so the message can be read.
func pause() {
	if !ownConsole {
		return
	}
	fmt.Print("\nPress Enter to close this window.")
	_, _ = bufio.NewReader(os.Stdin).ReadString('\n')
}

func alert(title, text string) {
	t, _ := windows.UTF16PtrFromString(title)
	m, _ := windows.UTF16PtrFromString(text)
	procMessageBox.Call(0, uintptr(unsafe.Pointer(m)), uintptr(unsafe.Pointer(t)), 0x30)
}
