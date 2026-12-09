//go:build !windows

package main

// Stand-ins so the helper builds and can be tried on a developer's Mac or Linux machine: "printing" writes the bytes
// to files under the settings folder. The real program is built for Windows.

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"time"
)

type fileSpooler struct{ dir string }

func newSpooler() Spooler { return fileSpooler{dir: filepath.Join(configDir(), "printed")} }

func (s fileSpooler) Printers() ([]string, error) { return []string{"File printer"}, nil }

var unsafeName = regexp.MustCompile(`[^A-Za-z0-9._-]+`)

func (s fileSpooler) PrintRaw(printer, title string, data []byte) error {
	if err := os.MkdirAll(s.dir, 0o700); err != nil {
		return err
	}
	name := fmt.Sprintf("%s-%d.bin", unsafeName.ReplaceAllString(printer, "_"), time.Now().UnixNano())
	return os.WriteFile(filepath.Join(s.dir, name), data, 0o600)
}

// Off Windows the settings file is only readable by this user; there is no DPAPI to seal the token with.
func seal(b []byte) ([]byte, error)   { return b, nil }
func unseal(b []byte) ([]byte, error) { return b, nil }

func setStartup(on bool) error {
	if on {
		return errors.New("start with Windows is only available on Windows")
	}
	return nil
}

func singleInstance() bool     { return true }
func showConsole()             {}
func hideConsole()             {}
func pause()                   {}
func alert(title, text string) { fmt.Fprintln(os.Stderr, title+": "+text) }
