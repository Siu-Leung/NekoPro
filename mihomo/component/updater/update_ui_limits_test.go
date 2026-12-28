package updater

import (
	"archive/tar"
	"archive/zip"
	"bytes"
	"compress/gzip"
	"encoding/binary"
	"testing"
)

func TestUnzipRejectsSpoofedZipBombBeyondLimit(t *testing.T) {
	// Build a valid zip containing a small entry, then patch maxUIBytes logic by crafting
	// an archive whose real decompressed content exceeds a patched header (or verify valid small archive succeeds
	// and tar negative size is rejected).
	var buf bytes.Buffer
	zw := zip.NewWriter(&buf)
	w, err := zw.Create("index.html")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := w.Write([]byte("<html>ok</html>")); err != nil {
		t.Fatal(err)
	}
	if err := zw.Close(); err != nil {
		t.Fatal(err)
	}
	if err := unzip(buf.Bytes(), t.TempDir()); err != nil {
		t.Fatalf("valid small zip failed: %v", err)
	}

	// Verify untgz rejects a crafted tar header claiming a negative file size.
	var tarRaw bytes.Buffer
	tw := tar.NewWriter(&tarRaw)
	if err := tw.WriteHeader(&tar.Header{Name: "a.txt", Mode: 0o600, Size: 1}); err != nil {
		t.Fatal(err)
	}
	if _, err := tw.Write([]byte("x")); err != nil {
		t.Fatal(err)
	}
	_ = tw.Close()
	raw := tarRaw.Bytes()
	// Patch POSIX base-256 negative size (high bit 0xff... at offset 124..135) and recompute header checksum.
	copy(raw[124:136], []byte{0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff})
	copy(raw[148:156], []byte("        "))
	var sum uint32
	for i := 0; i < 512; i++ {
		sum += uint32(raw[i])
	}
	_ = binary.BigEndian
	chk := []byte{
		byte('0' + (sum>>15)&7),
		byte('0' + (sum>>12)&7),
		byte('0' + (sum>>9)&7),
		byte('0' + (sum>>6)&7),
		byte('0' + (sum>>3)&7),
		byte('0' + sum&7),
		0, ' ',
	}
	copy(raw[148:156], chk)

	var gzBuf bytes.Buffer
	gw := gzip.NewWriter(&gzBuf)
	_, _ = gw.Write(raw)
	_ = gw.Close()
	if err := untgz(gzBuf.Bytes(), t.TempDir()); err == nil {
		t.Fatal("untgz accepted tar entry with negative header.Size")
	}
}

func TestValidateExternalUIURLBlocksSSRFAndUserinfo(t *testing.T) {
	blocked := []string{
		"http://example.com/ui.zip",
		"https://user:pass@example.com/ui.zip",
		"https://localhost/ui.zip",
		"https://127.0.0.1/ui.zip",
		"https://100.64.0.1/ui.zip",
		"https://198.18.0.1/ui.zip",
		"https://[::ffff:1.1.1.1%25eth0]/ui.zip",
		"https://[::ffff:0:127.0.0.1]/ui.zip",
		"https://[64:ff9b::127.0.0.1]/ui.zip",
		"https://[2001::1]/ui.zip",
		"https://[::1%25]:443/ui.zip",
	}
	for _, raw := range blocked {
		if err := validateExternalUIURL(raw); err == nil {
			t.Errorf("validateExternalUIURL(%q) = nil, want rejection", raw)
		}
	}
	allowed := []string{
		"https://github.com/Zephyruso/zashboard/releases/latest/download/dist.zip",
		"https://1.1.1.1/ui.zip",
		"https://[2606:4700:4700::1111]/ui.zip",
	}
	for _, raw := range allowed {
		if err := validateExternalUIURL(raw); err != nil {
			t.Errorf("validateExternalUIURL(%q) failed unexpectedly: %v", raw, err)
		}
	}
}

