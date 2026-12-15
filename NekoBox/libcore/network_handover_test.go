package libcore

import "testing"

func TestHandoverIsBoundToBoxAndLifecycle(t *testing.T) {
	const configuration = `{"log":{"disabled":true},"outbounds":[{"type":"direct","tag":"direct"}]}`
	instance, err := NewTestSingBoxInstance(configuration, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer instance.Close()
	first := instance.MarkNetworkChange()
	if first <= 0 || instance.RecoverNetworkChange(first) {
		t.Fatal("mark must be allowed before Start, recovery must wait")
	}
	if err = instance.Start(); err != nil {
		t.Fatal(err)
	}
	if !instance.RecoverNetworkChange(first) {
		t.Fatal("missed handover during startup")
	}
	stale := instance.MarkNetworkChange()
	latest := instance.MarkNetworkChange()
	if instance.RecoverNetworkChange(stale) || !instance.RecoverNetworkChange(latest) ||
		instance.RecoverNetworkChange(latest) {
		t.Fatal("expected only the latest handover to be applied once")
	}
	pending := instance.MarkNetworkChange()
	if err = instance.Close(); err != nil {
		t.Fatal(err)
	}
	if instance.RecoverNetworkChange(pending) {
		t.Fatal("a request for a closed box must not target a replacement")
	}
}
