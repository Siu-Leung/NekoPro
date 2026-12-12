package clashapi

import (
	"context"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/sagernet/sing-box/log"
)

func TestUpgradeExternalUIRefusesOverwriteWhenDownloadURLUnset(t *testing.T) {
	panelDir := filepath.Join(t.TempDir(), "metacubexd")
	if err := os.MkdirAll(panelDir, 0o755); err != nil {
		t.Fatal(err)
	}
	sentinelPath := filepath.Join(panelDir, "index.html")
	const sentinelHTML = "<!DOCTYPE html><title>MetaCubeXD Bundled</title>"
	if err := os.WriteFile(sentinelPath, []byte(sentinelHTML), 0o644); err != nil {
		t.Fatal(err)
	}

	srv := &Server{
		ctx:        context.Background(),
		logger:     log.NewNOPFactory().Logger(),
		externalUI: panelDir,
		// externalUIDownloadURL intentionally left empty (default bundled offline configuration)
	}

	rec := httptest.NewRecorder()
	req := httptest.NewRequest(http.MethodPost, "/ui", nil)
	upgradeRouter(srv).ServeHTTP(rec, req)

	if rec.Code == http.StatusOK {
		t.Fatalf("expected POST /upgrade/ui to fail when external_ui_download_url is unset, got 200")
	}
	got, err := os.ReadFile(sentinelPath)
	if err != nil || string(got) != sentinelHTML {
		t.Fatalf("bundled metacubexd sentinel altered: (%q, %v)", string(got), err)
	}
}

func TestValidateExternalUIDownloadURLEnforcesHTTPSAndPublicEndpoints(t *testing.T) {
	if err := validateExternalUIDownloadURL("https://github.com/MetaCubeX/metacubexd/releases/latest/download/compressed-dist.zip"); err != nil {
		t.Fatalf("expected valid public HTTPS URL to pass, got %v", err)
	}
	if err := validateExternalUIDownloadURL("https://[2606:4700:4700::1111]/ui.zip"); err != nil {
		t.Fatalf("expected global unicast IPv6 HTTPS URL to pass, got %v", err)
	}

	rejected := []string{
		"",
		"http://github.com/MetaCubeX/metacubexd/archive/gh-pages.zip",
		"ftp://example.com/ui.zip",
		"https://user:pass@example.com/ui.zip",
		"https://localhost/ui.zip",
		"https://sub.localhost:8443/ui.zip",
		"https://127.0.0.1:8443/ui.zip",
		"https://10.0.0.1/ui.zip",
		"https://172.16.0.1/ui.zip",
		"https://192.168.1.1/ui.zip",
		"https://169.254.169.254/latest/meta-data/",
		"https://100.64.0.1/ui.zip",
		"https://198.18.0.1/ui.zip",
		"https://[::1]/ui.zip",
		"https://[fd00::1]/ui.zip",
		"https://[fe80::1]/ui.zip",
	}
	for _, raw := range rejected {
		if err := validateExternalUIDownloadURL(raw); err == nil {
			t.Fatalf("expected validateExternalUIDownloadURL(%q) to fail", raw)
		} else if strings.TrimSpace(err.Error()) == "" {
			t.Fatalf("expected descriptive error for %q", raw)
		}
	}
}
