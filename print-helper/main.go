package main

import (
	"bufio"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"time"
)

// DefaultServer is the DineX API address, set at build time (-ldflags "-X main.DefaultServer=https://api.example.in").
var DefaultServer = ""

// Config is kept in %APPDATA%\DineX\print-helper.json (before the rename it was %APPDATA%\Tellex; the folder is moved on first start). The device token is sealed for this Windows user (DPAPI).
type Config struct {
	Server      string `json:"server"`
	DeviceID    string `json:"deviceId"`
	Label       string `json:"label"`
	Outlet      string `json:"outlet"`
	TokenSealed string `json:"token"`
}

func configDir() string {
	d, err := os.UserConfigDir()
	if err != nil {
		d = "."
	}
	dir := filepath.Join(d, "DineX")
	if _, err := os.Stat(dir); err != nil {
		// a helper installed before the rename keeps its registration: move the old settings folder over
		if old := filepath.Join(d, "Tellex"); dirExists(old) {
			_ = os.Rename(old, dir)
		}
	}
	return dir
}

func dirExists(p string) bool {
	st, err := os.Stat(p)
	return err == nil && st.IsDir()
}

func configPath() string { return filepath.Join(configDir(), "print-helper.json") }

func loadConfig() (*Config, string, error) {
	b, err := os.ReadFile(configPath())
	if err != nil {
		return nil, "", err
	}
	var c Config
	if err := json.Unmarshal(b, &c); err != nil {
		return nil, "", fmt.Errorf("the settings file is damaged: register again (%w)", err)
	}
	sealed, err := base64.StdEncoding.DecodeString(c.TokenSealed)
	if err != nil {
		return nil, "", err
	}
	token, err := unseal(sealed)
	if err != nil {
		return nil, "", fmt.Errorf("the saved sign-in cannot be read on this Windows account: register again (%w)", err)
	}
	return &c, string(token), nil
}

func saveConfig(c *Config, token string) error {
	sealed, err := seal([]byte(token))
	if err != nil {
		return err
	}
	c.TokenSealed = base64.StdEncoding.EncodeToString(sealed)
	b, _ := json.MarshalIndent(c, "", "  ")
	if err := os.MkdirAll(configDir(), 0o700); err != nil {
		return err
	}
	tmp := configPath() + ".tmp"
	if err := os.WriteFile(tmp, b, 0o600); err != nil {
		return err
	}
	return os.Rename(tmp, configPath())
}

const usage = `DineX print helper %s

Prints DineX KOTs and bills on this computer's printers (USB and any printer installed in Windows).

  dinex-print-helper                    run (registers first if needed)
  dinex-print-helper -register CODE     register with the code from the website (Devices → Add → Print helper)
  dinex-print-helper -printers          list this computer's printers
  dinex-print-helper -test "Printer"    print a test slip on a printer
  dinex-print-helper -startup on|off    start (or not) when this Windows user signs in
  dinex-print-helper -status            show what it is connected to
`

func main() {
	register := flag.String("register", "", "device code from the DineX website")
	server := flag.String("server", "", "DineX server address (only if your Account Manager gives you one)")
	printers := flag.Bool("printers", false, "list printers")
	test := flag.String("test", "", "print a test slip on this printer")
	startup := flag.String("startup", "", "on or off")
	status := flag.Bool("status", false, "show status")
	flag.Usage = func() { showConsole(); fmt.Fprintf(os.Stderr, usage, Version) }
	flag.Parse()

	spool := newSpooler()
	switch {
	case *printers:
		showConsole()
		names, err := spool.Printers()
		exitOn(err)
		for _, n := range names {
			fmt.Println(n)
		}
		return
	case *test != "":
		showConsole()
		exitOn(spool.PrintRaw(*test, "DineX test", testSlip()))
		fmt.Println("Sent to", *test)
		return
	case *startup != "":
		showConsole()
		exitOn(setStartup(*startup == "on"))
		fmt.Println("Start with Windows:", *startup)
		return
	case *status:
		showConsole()
		c, _, err := loadConfig()
		if err != nil {
			fmt.Println("Not registered. Run: dinex-print-helper -register CODE")
			return
		}
		fmt.Printf("Registered as %s for %s\nServer: %s\nSettings: %s\nLog: %s\n", c.Label, c.Outlet, c.Server, configPath(), logPath())
		return
	}

	cfg, token, err := loadConfig()
	if *register != "" || err != nil {
		code := *register
		if code == "" {
			showConsole()
			fmt.Printf("DineX print helper %s\n\nIn the DineX website open Devices → Add → Print helper, then type the 8-character code here.\nCode: ", Version)
			line, _ := bufio.NewReader(os.Stdin).ReadString('\n')
			code = strings.TrimSpace(line)
		}
		srv := firstNonEmpty(*server, DefaultServer)
		if srv == "" {
			showConsole()
			exitOn(errors.New("no server address: run with -server https://<your DineX API address>"))
		}
		if !secureServer(srv) {
			showConsole()
			exitOn(errors.New("the server address must start with https://"))
		}
		host, _ := os.Hostname()
		ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
		r, rerr := NewClient(srv, "").Register(ctx, code, host)
		cancel()
		if rerr != nil {
			showConsole()
			exitOn(fmt.Errorf("could not register: %w", rerr))
		}
		moved := strings.TrimRight(r.Server, "/")
		if !secureServer(moved) {
			moved = ""
		}
		cfg = &Config{Server: firstNonEmpty(moved, srv), DeviceID: r.DeviceID, Label: r.Label, Outlet: r.OutletName}
		token = r.Token
		exitOn(saveConfig(cfg, token))
		if err := setStartup(true); err != nil {
			fmt.Println("Could not set it to start with Windows:", err)
		}
		fmt.Printf("Registered as %s for %s. It now runs in the background and starts with Windows.\nIn the website, open Kitchens & printers and choose this computer's printers.\n", r.Label, r.OutletName)
		hideConsole()
	}

	if !singleInstance() {
		return // already running
	}
	logger := openLog()
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt)
	defer stop()
	h := NewHelper(NewClient(cfg.Server, token), spool, logger)
	h.OnServer = func(s string) { cfg.Server = s; _ = saveConfig(cfg, token) }
	logger.Printf("DineX print helper %s starting (%s)", Version, cfg.Label)
	if err := h.Run(ctx); err != nil {
		logger.Print(err)
		if errors.Is(err, ErrRevoked) {
			_ = os.Remove(configPath())
			_ = setStartup(false)
			alert("DineX print helper", "This print helper was removed in the DineX website. Run it again and type a new code to register it.")
		}
		os.Exit(1)
	}
}

func firstNonEmpty(s ...string) string {
	for _, x := range s {
		if strings.TrimSpace(x) != "" {
			return strings.TrimSpace(x)
		}
	}
	return ""
}

func exitOn(err error) {
	if err == nil {
		return
	}
	fmt.Fprintln(os.Stderr, "Error:", err)
	pause()
	os.Exit(1)
}

func logPath() string { return filepath.Join(configDir(), "print-helper.log") }

// openLog writes to print-helper.log next to the settings, starting afresh when it passes 2 MB.
func openLog() *log.Logger {
	_ = os.MkdirAll(configDir(), 0o700)
	if st, err := os.Stat(logPath()); err == nil && st.Size() > 2<<20 {
		_ = os.Rename(logPath(), logPath()+".old")
	}
	f, err := os.OpenFile(logPath(), os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o600)
	var w io.Writer = os.Stderr
	if err == nil {
		w = f
	}
	return log.New(w, "", log.LstdFlags)
}

// testSlip is a small ESC/POS slip: initialise, centred bold title, a line, feed and cut.
func testSlip() []byte {
	var b []byte
	b = append(b, 0x1B, 0x40)       // initialise
	b = append(b, 0x1B, 0x61, 0x01) // centre
	b = append(b, 0x1B, 0x45, 0x01) // bold
	b = append(b, []byte("DineX print helper\n")...)
	b = append(b, 0x1B, 0x45, 0x00)
	b = append(b, []byte("This printer works.\n"+time.Now().Format("02 Jan 2006 15:04")+"\n\n\n\n")...)
	b = append(b, 0x1D, 0x56, 0x42, 0x00) // feed and cut
	return b
}

// secureServer: the device token only ever travels over https (plain http only to this computer, for testing).
func secureServer(s string) bool {
	return strings.HasPrefix(s, "https://") || strings.HasPrefix(s, "http://localhost:") || strings.HasPrefix(s, "http://127.0.0.1:")
}
