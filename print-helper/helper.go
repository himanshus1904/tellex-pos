// Package main is the Tellex print helper: a small Windows program that prints Tellex KOTs and bills on the printers
// installed on its computer (USB thermal printers above all), and can open the cash drawer.
//
// The cloud renders every job to ESC/POS bytes at the printer's paper width; the helper only claims jobs, hands the
// bytes to the Windows print spooler as RAW data, and reports printed / failed. A job not reported within the cloud's
// lease (45 s) is handed out again marked "reprint", so a crash or power cut never loses a KOT.
package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"slices"
	"strings"
	"time"
)

// Version is set at build time (-ldflags "-X main.Version=1.0.0").
var Version = "dev"

// drawerKick opens the cash drawer wired to the printer (ESC p 0 25 250), as the Android counter does.
var drawerKick = []byte{0x1B, 0x70, 0x00, 0x19, 0xFA}

// Spooler is the computer's printing: the Windows spooler in the real program, a fake in tests.
type Spooler interface {
	// Printers lists the installed printers by the names Windows uses.
	Printers() ([]string, error)
	// PrintRaw sends [data] unchanged to [printer] as one document named [title].
	PrintRaw(printer, title string, data []byte) error
}

// Job is one print job as the cloud hands it out (POST /v1/print/claim).
type Job struct {
	ID          string `json:"id"`
	Kind        string `json:"kind"`
	Title       string `json:"title"`
	PrinterName string `json:"printerName"`
	Connection  string `json:"connection"`
	Address     string `json:"address"`
	PaperMm     int    `json:"paperMm"`
	Copies      int    `json:"copies"`
	OpenDrawer  bool   `json:"openDrawer"`
	Again       bool   `json:"again"`
	EscPos      string `json:"escpos"`
}

// APIError is a refusal from the cloud, with its code (UNAUTHORIZED, DEVICE_REVOKED, ...).
type APIError struct {
	Status int
	Code   string
	Msg    string
}

func (e *APIError) Error() string { return fmt.Sprintf("%d %s: %s", e.Status, e.Code, e.Msg) }

// Revoked is true when the device token is no longer accepted: the helper must be registered again.
func (e *APIError) Revoked() bool { return e.Status == http.StatusUnauthorized }

// Client talks to the Tellex cloud as a registered device.
type Client struct {
	Server string
	Token  string
	HTTP   *http.Client
}

func NewClient(server, token string) *Client {
	return &Client{Server: strings.TrimRight(server, "/"), Token: token, HTTP: &http.Client{Timeout: 30 * time.Second}}
}

func (c *Client) call(ctx context.Context, method, path string, body any, out any) error {
	var rd io.Reader
	if body != nil {
		b, err := json.Marshal(body)
		if err != nil {
			return err
		}
		rd = bytes.NewReader(b)
	}
	req, err := http.NewRequestWithContext(ctx, method, c.Server+path, rd)
	if err != nil {
		return err
	}
	if c.Token != "" {
		req.Header.Set("Authorization", "Device "+c.Token)
	}
	req.Header.Set("X-Tellex", "1")
	req.Header.Set("Accept", "application/json")
	req.Header.Set("User-Agent", "TellexPrintHelper/"+Version)
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	res, err := c.HTTP.Do(req)
	if err != nil {
		return err
	}
	defer res.Body.Close()
	data, err := io.ReadAll(io.LimitReader(res.Body, 32<<20))
	if err != nil {
		return err
	}
	if res.StatusCode/100 != 2 {
		var e struct {
			Error string `json:"error"`
			Code  string `json:"code"`
		}
		_ = json.Unmarshal(data, &e)
		return &APIError{Status: res.StatusCode, Code: e.Code, Msg: e.Error}
	}
	if out != nil && len(data) > 0 {
		return json.Unmarshal(data, out)
	}
	return nil
}

// Registration is what the cloud returns for a device code.
type Registration struct {
	DeviceID   string `json:"deviceId"`
	Token      string `json:"token"`
	Kind       string `json:"kind"`
	Label      string `json:"label"`
	OutletName string `json:"outletName"`
	Business   string `json:"businessName"`
	Server     string `json:"server"`
}

// Register trades the 8-character code from the website (Devices → Add → Print helper) for a device token.
func (c *Client) Register(ctx context.Context, code, name string) (*Registration, error) {
	var r Registration
	err := c.call(ctx, http.MethodPost, "/v1/devices/register", map[string]string{
		"code": strings.ToUpper(strings.ReplaceAll(strings.TrimSpace(code), "-", "")), "name": name, "platform": "windows", "appVersion": Version,
	}, &r)
	if err != nil {
		return nil, err
	}
	if r.Kind != "PRINTER" {
		return nil, fmt.Errorf("this code is for a %s, not a print helper: make a Print helper code in the website", strings.ToLower(r.Kind))
	}
	return &r, nil
}

// Hello is the device's start-of-day check; [Server] is the address to use from now on (the cloud may move).
type Hello struct {
	Label      string `json:"label"`
	Name       string `json:"name"`
	OutletName string `json:"outletName"`
	Server     string `json:"server"`
}

func (c *Client) Hello(ctx context.Context) (*Hello, error) {
	var h Hello
	return &h, c.call(ctx, http.MethodGet, "/v1/device/hello2", nil, &h)
}

func (c *Client) Claim(ctx context.Context) ([]Job, error) {
	var jobs []Job
	return jobs, c.call(ctx, http.MethodPost, "/v1/print/claim", map[string]any{}, &jobs)
}

func (c *Client) Done(ctx context.Context, id string, ok bool, msg string) error {
	return c.call(ctx, http.MethodPost, "/v1/print/"+id+"/done", map[string]any{"ok": ok, "error": msg}, nil)
}

func (c *Client) ReportPrinters(ctx context.Context, names []string) error {
	return c.call(ctx, http.MethodPost, "/v1/print/printers", map[string]any{"names": names}, nil)
}

// Helper is the running print station.
type Helper struct {
	API     *Client
	Spool   Spooler
	Log     *log.Logger
	Idle    time.Duration // between claims when there is nothing to print
	MaxWait time.Duration // longest wait after repeated network errors
	// PrintTimeout bounds one job, so a printer that hangs cannot stop every other printer.
	PrintTimeout time.Duration
	// OnServer is told when the cloud gives a new address (saved for the next start).
	OnServer func(string)

	reported []string
}

func NewHelper(api *Client, spool Spooler, logger *log.Logger) *Helper {
	return &Helper{API: api, Spool: spool, Log: logger, Idle: 2 * time.Second, MaxWait: 30 * time.Second, PrintTimeout: 30 * time.Second}
}

// ErrRevoked stops the helper: it was removed in the website (or its token is no longer valid).
var ErrRevoked = errors.New("this print helper was removed in the Tellex website; register it again with a new code")

// Run prints until [ctx] ends or the device is revoked.
func (h *Helper) Run(ctx context.Context) error {
	if hello, err := h.API.Hello(ctx); err == nil {
		h.Log.Printf("connected as %s %q for %s", hello.Label, hello.Name, hello.OutletName)
		if s := strings.TrimRight(hello.Server, "/"); s != "" && s != h.API.Server && strings.HasPrefix(s, "https://") {
			h.Log.Printf("the Tellex server moved to %s", s)
			h.API.Server = s
			if h.OnServer != nil {
				h.OnServer(s)
			}
		}
	} else if revoked(err) {
		return ErrRevoked
	}
	wait := h.Idle
	lastReport := time.Time{}
	for {
		if time.Since(lastReport) > 5*time.Minute {
			if err := h.reportPrinters(ctx); revoked(err) {
				return ErrRevoked
			}
			lastReport = time.Now()
		}
		n, err := h.Drain(ctx)
		switch {
		case revoked(err):
			return ErrRevoked
		case err != nil && ctx.Err() == nil:
			h.Log.Printf("cannot reach Tellex: %v", err)
			wait = min(wait*2, h.MaxWait)
		case n > 0:
			wait = 0 // more may be waiting
		default:
			wait = h.Idle
		}
		select {
		case <-ctx.Done():
			return nil
		case <-time.After(wait):
		}
	}
}

func revoked(err error) bool {
	var e *APIError
	return errors.As(err, &e) && e.Revoked()
}

// reportPrinters sends the installed printers when they changed since the last report.
func (h *Helper) reportPrinters(ctx context.Context) error {
	names, err := h.Spool.Printers()
	if err != nil {
		h.Log.Printf("cannot list printers: %v", err)
		return nil
	}
	slices.Sort(names)
	if slices.Equal(names, h.reported) {
		return nil
	}
	if err := h.API.ReportPrinters(ctx, names); err != nil {
		return err
	}
	h.reported = names
	h.Log.Printf("printers on this computer: %s", strings.Join(names, ", "))
	return nil
}

// Drain claims one batch of jobs and prints them. Returns how many were claimed.
func (h *Helper) Drain(ctx context.Context) (int, error) {
	jobs, err := h.API.Claim(ctx)
	if err != nil {
		return 0, err
	}
	for _, j := range jobs {
		err := h.print(j)
		msg := ""
		if err != nil {
			msg = fmt.Sprintf("Printer '%s' did not print: %v", j.PrinterName, err)
			h.Log.Print(msg)
		} else {
			h.Log.Printf("printed %s %q on %s", j.Kind, j.Title, j.Address)
		}
		// if the report fails the lease runs out and the cloud hands the job out again, marked as a reprint
		if rerr := h.API.Done(ctx, j.ID, err == nil, trim(msg, 200)); rerr != nil {
			if revoked(rerr) {
				return len(jobs), rerr
			}
			h.Log.Printf("could not report job %s: %v", j.ID, rerr)
		}
	}
	return len(jobs), nil
}

func (h *Helper) print(j Job) error {
	if j.Connection != "" && j.Connection != "WINDOWS" {
		return fmt.Errorf("this printer is set up as %s; only Windows printers are printed by the print helper", strings.ToLower(j.Connection))
	}
	if strings.TrimSpace(j.Address) == "" {
		return errors.New("no Windows printer name is set for it in the website")
	}
	// Only a printer installed on this computer. A name typed in the website could otherwise point Windows at a print
	// server elsewhere (\\host\name), which signs in there as the person using this computer.
	installed, err := h.Spool.Printers()
	if err != nil {
		return fmt.Errorf("cannot list this computer's printers: %v", err)
	}
	if !slices.ContainsFunc(installed, func(n string) bool { return strings.EqualFold(n, j.Address) }) {
		return fmt.Errorf("there is no printer named %q on this computer; pick one of its printers in the website", trim(j.Address, 80))
	}
	data, err := base64.StdEncoding.DecodeString(j.EscPos)
	if err != nil || len(data) == 0 {
		return errors.New("the job arrived empty")
	}
	if j.OpenDrawer {
		data = append(data, drawerKick...)
	}
	copies := max(1, min(j.Copies, 5))
	title := "Tellex " + j.Kind
	if j.Title != "" {
		title += " " + j.Title
	}
	done := make(chan error, 1)
	go func() {
		var err error
		for i := 0; i < copies && err == nil; i++ {
			err = h.Spool.PrintRaw(j.Address, trim(title, 60), data)
		}
		done <- err
	}()
	select {
	case err := <-done:
		return err
	case <-time.After(h.PrintTimeout):
		return errors.New("the printer did not answer in time")
	}
}

func trim(s string, n int) string {
	r := []rune(s)
	if len(r) <= n {
		return s
	}
	return string(r[:n])
}
