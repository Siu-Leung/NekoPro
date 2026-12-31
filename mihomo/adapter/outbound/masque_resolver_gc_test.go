package outbound

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"encoding/base64"
	"runtime"
	"testing"
	"weak"
)

func TestMasqueRemoteDNSResolverCollectableAfterClose(t *testing.T) {
	priv, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	privDER, err := x509.MarshalECPrivateKey(priv)
	if err != nil {
		t.Fatal(err)
	}
	pubDER, err := x509.MarshalPKIXPublicKey(&priv.PublicKey)
	if err != nil {
		t.Fatal(err)
	}

	makeWeakMasque := func() weak.Pointer[Masque] {
		m, err := NewMasque(MasqueOption{
			Name:             "masque-gc-test",
			Server:           "127.0.0.1",
			Port:             2408,
			PrivateKey:       base64.StdEncoding.EncodeToString(privDER),
			PublicKey:        base64.StdEncoding.EncodeToString(pubDER),
			Ip:               "172.16.0.2",
			RemoteDnsResolve: true,
			Dns:              []string{"https://1.1.1.1/dns-query", "tls://1.1.1.1:853", "quic://dns.adguard-dns.com"},
		})
		if err != nil {
			t.Fatalf("NewMasque: %v", err)
		}
		wp := weak.Make(m)
		if err := m.Close(); err != nil {
			t.Fatalf("Masque.Close: %v", err)
		}
		return wp
	}

	wp := makeWeakMasque()
	for i := 0; i < 10 && wp.Value() != nil; i++ {
		runtime.GC()
		runtime.Gosched()
	}
	if wp.Value() != nil {
		t.Fatal("Masque with RemoteDnsResolve (DoH/DoT/DoQ) was not garbage-collected after Close(); finalizer reference cycle leaked")
	}
}
