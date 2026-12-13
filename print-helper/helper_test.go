package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

type fakeSpool struct {
	mu       sync.Mutex
	printers []string
	printed  map[string][][]byte
	fail     map[string]error
	hang     bool
}

func (f *fakeSpool) Printers() ([]string, error) { return f.printers, nil }
func (f *fakeSpool) PrintRaw(p, title string, data []byte) error {
	if f.hang {
		time.Sleep(time.Second)
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	if err := f.fail[p]; err != nil {
		return err
	}
	if f.printed == nil {
		f.printed = map[string][][]byte{}
	}
	f.printed[p] = append(f.printed[p], data)
	return nil
}

// fakeCloud hands out [jobs] once and records what the helper reports.
type fakeCloud struct {
	mu       sync.Mutex
	jobs     []Job
	done     map[string]map[string]any
	reported []string
	revoked  bool
	auth     []string
}

func (c *fakeCloud) handler() http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		c.mu.Lock()
		defer c.mu.Unlock()
		c.auth = append(c.auth, r.Header.Get("Authorization"))
		if r.Header.Get("X-DineX") != "1" {
			w.WriteHeader(403)
			return
		}
		if c.revoked {
			w.WriteHeader(401)
			_, _ = io.WriteString(w, `{"error":"This device was removed.","code":"DEVICE_REVOKED"}`)
			return
		}
		body, _ := io.ReadAll(r.Body)
		switch {
		case r.URL.Path == "/v1/device/hello2":
			_, _ = io.WriteString(w, `{"label":"P1","name":"Billing PC","outletName":"Spice Route","server":""}`)
		case r.URL.Path == "/v1/print/claim":
			b, _ := json.Marshal(c.jobs)
			c.jobs = nil
			_, _ = w.Write(b)
		case r.URL.Path == "/v1/print/printers":
			var x struct{ Names []string }
			_ = json.Unmarshal(body, &x)
			c.reported = x.Names
		case strings.HasPrefix(r.URL.Path, "/v1/print/") && strings.HasSuffix(r.URL.Path, "/done"):
			var x map[string]any
			_ = json.Unmarshal(body, &x)
			if c.done == nil {
				c.done = map[string]map[string]any{}
			}
			c.done[strings.TrimSuffix(strings.TrimPrefix(r.URL.Path, "/v1/print/"), "/done")] = x
		case r.URL.Path == "/v1/devices/register":
			_, _ = io.WriteString(w, `{"deviceId":"d1","token":"tok-123","kind":"PRINTER","label":"P1","outletName":"Spice Route","server":"https://api.example.in"}`)
		default:
			w.WriteHeader(404)
		}
	})
}

func job(id, printer string, data []byte, copies int, drawer bool) Job {
	return Job{ID: id, Kind: "KOT", Title: "KOT 12", PrinterName: "Kitchen", Connection: "WINDOWS", Address: printer, PaperMm: 80,
		Copies: copies, OpenDrawer: drawer, EscPos: base64.StdEncoding.EncodeToString(data)}
}

func setup(t *testing.T, c *fakeCloud, s *fakeSpool) *Helper {
	srv := httptest.NewServer(c.handler())
	t.Cleanup(srv.Close)
	h := NewHelper(NewClient(srv.URL, "tok-123"), s, log.New(io.Discard, "", 0))
	h.Idle, h.MaxWait, h.PrintTimeout = 10*time.Millisecond, 20*time.Millisecond, 200*time.Millisecond
	return h
}

func TestPrintsCopiesAndOpensTheDrawer(t *testing.T) {
	c := &fakeCloud{jobs: []Job{job("j1", "EPSON TM-T82", []byte("KOT"), 2, false), job("j2", "EPSON TM-T82", []byte("BILL"), 1, true)}}
	s := &fakeSpool{printers: []string{"EPSON TM-T82", "Microsoft Print to PDF"}}
	h := setup(t, c, s)
	n, err := h.Drain(context.Background())
	if err != nil || n != 2 {
		t.Fatalf("drain = %d, %v", n, err)
	}
	got := s.printed["EPSON TM-T82"]
	if len(got) != 3 || string(got[0]) != "KOT" || string(got[1]) != "KOT" {
		t.Fatalf("printed %q", got)
	}
	if !bytes.Equal(got[2], append([]byte("BILL"), drawerKick...)) {
		t.Fatalf("drawer kick missing: %v", got[2])
	}
	if c.done["j1"]["ok"] != true || c.done["j2"]["ok"] != true {
		t.Fatalf("reports %v", c.done)
	}
	if c.auth[0] != "Device tok-123" {
		t.Fatalf("auth header %q", c.auth[0])
	}
}

func TestFailuresAreReportedWithTheReason(t *testing.T) {
	c := &fakeCloud{jobs: []Job{
		job("j1", "Missing", []byte("KOT"), 1, false),
		job("j2", "", []byte("KOT"), 1, false),
		{ID: "j3", Kind: "BILL", Connection: "WINDOWS", Address: "EPSON", EscPos: ""},
		{ID: "j4", Kind: "BILL", Connection: "NETWORK", Address: "192.168.1.9", EscPos: base64.StdEncoding.EncodeToString([]byte("x"))},
		job("j5", `\\attacker.example\p`, []byte("KOT"), 1, false),
		job("j6", "Gone", []byte("KOT"), 1, false),
	}}
	s := &fakeSpool{printers: []string{"EPSON", "Gone"}, fail: map[string]error{"Gone": errors.New(`printer "Gone" is not installed on this computer`)}}
	h := setup(t, c, s)
	if _, err := h.Drain(context.Background()); err != nil {
		t.Fatal(err)
	}
	for id, want := range map[string]string{"j1": "no printer named", "j2": "no Windows printer name", "j3": "arrived empty", "j4": "only Windows printers",
		"j5": "no printer named", "j6": "not installed"} {
		if c.done[id]["ok"] != false || !strings.Contains(c.done[id]["error"].(string), want) {
			t.Errorf("%s: %v", id, c.done[id])
		}
	}
	if len(s.printed) != 0 {
		t.Fatalf("nothing should reach the spooler: %v", s.printed)
	}
}

func TestAHungPrinterTimesOut(t *testing.T) {
	c := &fakeCloud{jobs: []Job{job("j1", "Slow", []byte("KOT"), 1, false)}}
	h := setup(t, c, &fakeSpool{printers: []string{"Slow"}, hang: true})
	start := time.Now()
	if _, err := h.Drain(context.Background()); err != nil {
		t.Fatal(err)
	}
	if time.Since(start) > 900*time.Millisecond || c.done["j1"]["ok"] != false {
		t.Fatalf("did not time out: %v", c.done)
	}
}

func TestRunReportsPrintersAndStopsWhenRemoved(t *testing.T) {
	c := &fakeCloud{jobs: []Job{job("j1", "EPSON", []byte("KOT"), 1, false)}}
	s := &fakeSpool{printers: []string{"Microsoft Print to PDF", "EPSON"}}
	h := setup(t, c, s)
	ctx, cancel := context.WithCancel(context.Background())
	errc := make(chan error, 1)
	go func() { errc <- h.Run(ctx) }()
	deadline := time.Now().Add(2 * time.Second)
	for {
		c.mu.Lock()
		ok := c.done["j1"] != nil && len(c.reported) == 2
		c.mu.Unlock()
		if ok {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("job not printed or printers not reported")
		}
		time.Sleep(10 * time.Millisecond)
	}
	if c.reported[0] != "EPSON" {
		t.Fatalf("printers not sorted: %v", c.reported)
	}
	c.mu.Lock()
	c.revoked = true
	c.mu.Unlock()
	select {
	case err := <-errc:
		if !errors.Is(err, ErrRevoked) {
			t.Fatalf("want revoked, got %v", err)
		}
	case <-time.After(2 * time.Second):
		cancel()
		t.Fatal("did not stop after being removed")
	}
	cancel()
}

func TestRegisterAcceptsOnlyAPrintHelperCode(t *testing.T) {
	c := &fakeCloud{}
	srv := httptest.NewServer(c.handler())
	defer srv.Close()
	r, err := NewClient(srv.URL, "").Register(context.Background(), "abcd-efgh", "PC")
	if err != nil || r.Token != "tok-123" || r.Label != "P1" {
		t.Fatalf("register = %+v, %v", r, err)
	}
}

// A helper installed before the rename keeps its registration: the old settings folder is moved to the new name.
func TestConfigFolderMovesFromTheOldName(t *testing.T) {
	base := t.TempDir()
	t.Setenv("APPDATA", base)
	t.Setenv("XDG_CONFIG_HOME", base)
	t.Setenv("HOME", base)
	root, err := os.UserConfigDir()
	if err != nil {
		t.Skip("no user config dir here")
	}
	old := filepath.Join(root, "Tellex")
	if err := os.MkdirAll(old, 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(old, "print-helper.json"), []byte(`{"server":"https://x"}`), 0o600); err != nil {
		t.Fatal(err)
	}
	dir := configDir()
	if filepath.Base(dir) != "DineX" {
		t.Fatalf("settings folder is %s", dir)
	}
	if _, err := os.Stat(filepath.Join(dir, "print-helper.json")); err != nil {
		t.Fatalf("the settings did not move: %v", err)
	}
	if _, err := os.Stat(old); err == nil {
		t.Fatal("the old folder is still there")
	}
}
