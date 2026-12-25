package libcore

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"errors"
	"math/big"
	"os"
	"path/filepath"
	"testing"
	"time"

	mDNS "github.com/miekg/dns"
	"github.com/sagernet/sing-box/option"
)

type stubWIFIPlatform struct {
	BoxPlatformInterface
	wifi string
}

func (s stubWIFIPlatform) WIFIState() string { return s.wifi }

func TestReadWIFIStatePreservesCommasInSSID(t *testing.T) {
	prev := intfBox
	intfBox = stubWIFIPlatform{wifi: "Office, Guest 5G,aa:bb:cc:dd:ee:ff"}
	t.Cleanup(func() { intfBox = prev })

	w := &boxPlatformInterfaceWrapper{}
	got := w.ReadWIFIState(context.Background())
	if got.SSID != "Office, Guest 5G" || got.BSSID != "aa:bb:cc:dd:ee:ff" {
		t.Fatalf("ReadWIFIState() = %+v, want SSID=%q BSSID=%q", got, "Office, Guest 5G", "aa:bb:cc:dd:ee:ff")
	}
}

func TestBoxInstanceStartRejectsPreCancelledContext(t *testing.T) {
	b, err := NewTestSingBoxInstance(`{"log":{"disabled":true},"outbounds":[{"type":"direct","tag":"direct"}]}`, nil)
	if err != nil {
		t.Fatalf("NewTestSingBoxInstance: %v", err)
	}
	defer b.Close()

	b.CancelPendingOperations()
	if err := b.Start(); !errors.Is(err, context.Canceled) {
		t.Fatalf("Start() after CancelPendingOperations = %v, want context.Canceled", err)
	}
}

type rawExchangeLocalDNS struct {
	called bool
}

func (r *rawExchangeLocalDNS) Raw() bool            { return true }
func (r *rawExchangeLocalDNS) NetworkHandle() int64 { return 0 }
func (r *rawExchangeLocalDNS) Lookup(*ExchangeContext, string, string) error {
	return errors.New("Lookup must not be called when Raw() is true")
}
func (r *rawExchangeLocalDNS) Exchange(ctx *ExchangeContext, message []byte) error {
	r.called = true
	req := new(mDNS.Msg)
	if err := req.Unpack(message); err != nil {
		return err
	}
	resp := new(mDNS.Msg)
	resp.SetReply(req)
	packed, err := resp.Pack()
	if err != nil {
		return err
	}
	ctx.RawSuccess(packed)
	return nil
}

func TestPlatformLocalDNSTransportUsesExchangeFallbackWhenRawQueryFuncNil(t *testing.T) {
	prev := rawQueryFunc
	rawQueryFunc = nil
	t.Cleanup(func() { rawQueryFunc = prev })

	stub := &rawExchangeLocalDNS{}
	tr := newPlatformTransport(stub, "dns-local", option.LocalDNSServerOptions{})
	q := new(mDNS.Msg).SetQuestion("example.com.", mDNS.TypeHTTPS)
	resp, err := tr.Exchange(context.Background(), q)
	if err != nil || resp == nil {
		t.Fatalf("Exchange() = (%v, %v), want non-nil response and nil err", resp, err)
	}
	if !stub.called {
		t.Fatal("expected LocalDNSTransport.Exchange fallback to be invoked")
	}
}

func TestSyncRootCACertsPreservesPoolOnTransientReadError(t *testing.T) {
	tmp := t.TempDir()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	tmpl := &x509.Certificate{
		SerialNumber:          big.NewInt(1),
		Subject:               pkix.Name{CommonName: "Test Custom Root"},
		NotBefore:             time.Now().Add(-time.Hour),
		NotAfter:              time.Now().Add(time.Hour),
		KeyUsage:              x509.KeyUsageCertSign,
		BasicConstraintsValid: true,
		IsCA:                  true,
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	certPEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})

	prevInternal := internalAssetsPath
	internalAssetsPath = tmp
	t.Cleanup(func() {
		internalAssetsPath = prevInternal
		UpdateRootCACerts(nil)
	})

	caPath := filepath.Join(tmp, "ca.pem")
	if err := os.WriteFile(caPath, certPEM, 0o600); err != nil {
		t.Fatal(err)
	}
	syncRootCACertsFromDisk()
	if currentCustomCAPEM() == "" {
		t.Fatal("expected ca.pem to load into custom CA pool")
	}

	// Replace ca.pem with a directory to trigger a non-NotExist read error (EISDIR).
	if err := os.Remove(caPath); err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(caPath, 0o700); err != nil {
		t.Fatal(err)
	}
	syncRootCACertsFromDisk()
	if currentCustomCAPEM() != string(certPEM) {
		t.Fatal("transient read error must not purge previously loaded custom CA pool")
	}
}
