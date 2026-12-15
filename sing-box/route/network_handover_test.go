package route

import (
	"net"
	"sync"
	"sync/atomic"
	"testing"
)

type handoverTCP struct {
	net.Conn
	closed atomic.Bool
}

func (c *handoverTCP) Close() error {
	c.closed.Store(true)
	return nil
}

type handoverUDP struct {
	net.PacketConn
	closed atomic.Bool
}

func (c *handoverUDP) Close() error {
	c.closed.Store(true)
	return nil
}

func TestHandoverClosesOnlyOldRegistrations(t *testing.T) {
	m := new(ConnectionManager)
	oldTCP, oldUDP := new(handoverTCP), new(handoverUDP)
	m.TrackConn(oldTCP)
	m.TrackPacketConn(oldUDP)
	epoch := m.BeginHandover()
	newTCP, newUDP := new(handoverTCP), new(handoverUDP)
	m.TrackConn(newTCP)
	m.TrackPacketConn(newUDP)
	if !m.CloseBeforeHandover(epoch) || m.Count() != 2 ||
		!oldTCP.closed.Load() || !oldUDP.closed.Load() || newTCP.closed.Load() || newUDP.closed.Load() {
		t.Fatal("handover did not drain just the old TCP/UDP registrations")
	}
	if m.CloseBeforeHandover(epoch) || m.CloseBeforeHandover(0) {
		t.Fatal("stale/absent epoch accepted")
	}
	m.CloseAll()
	if m.Count() != 0 || !newTCP.closed.Load() || !newUDP.closed.Load() {
		t.Fatal("manual reset no longer closes all sockets")
	}
}

func TestHandoverLatestBoundaryWins(t *testing.T) {
	m := new(ConnectionManager)
	first := m.BeginHandover()
	middle := new(handoverTCP)
	m.TrackConn(middle)
	latest := m.BeginHandover()
	fresh := new(handoverTCP)
	m.TrackConn(fresh)
	if m.CloseBeforeHandover(first) || m.Count() != 2 {
		t.Fatal("older recovery must not consume latest reset")
	}
	if !m.CloseBeforeHandover(latest) || !middle.closed.Load() || fresh.closed.Load() || m.Count() != 1 {
		t.Fatal("latest handover lost its boundary")
	}
	m.CloseAll()
}

func TestHandoverConcurrentRegistrationAndRecovery(t *testing.T) {
	m := new(ConnectionManager)
	old := new(handoverTCP)
	m.TrackConn(old)
	epoch := m.BeginHandover()
	fresh := make([]handoverTCP, 32)
	var wg sync.WaitGroup
	for i := range fresh {
		wg.Add(1)
		go func() {
			defer wg.Done()
			m.TrackConn(&fresh[i])
		}()
	}
	if !m.CloseBeforeHandover(epoch) {
		t.Fatal("handover failed")
	}
	wg.Wait()
	if m.Count() != len(fresh) || !old.closed.Load() {
		t.Fatal("fresh registrations lost")
	}
	for i := range fresh {
		if fresh[i].closed.Load() {
			t.Fatal("closed socket registered after handover")
		}
	}
	m.CloseAll()
}
