package mihomo_adapter

import (
	"context"
	"errors"
	"io"
	"net"
	"sync"
	"sync/atomic"
	"time"

	C "github.com/metacubex/mihomo/constant"
)

// ProxyPool holds one multiplexing client per network generation. A reset
// detaches the old client before shutdown, so slow cleanup can't block new dials.
type ProxyPool struct {
	mu              sync.Mutex
	current         *generation
	create          func() (C.ProxyAdapter, error)
	retiring        sync.WaitGroup
	draining        map[*generation]struct{}
	closed          bool
	release         func()
	disableKeepIdle atomic.Bool
}

type generation struct {
	proxy     C.ProxyAdapter
	ctx       context.Context
	cancel    context.CancelFunc
	used      bool
	failures  int
	streams   int
	inFlight  int
	retired   bool
	closeOnce sync.Once
}

func newGeneration(proxy C.ProxyAdapter) *generation {
	ctx, cancel := context.WithCancel(context.Background())
	return &generation{proxy: proxy, ctx: ctx, cancel: cancel}
}

func NewProxyPool(proxy C.ProxyAdapter, create func() (C.ProxyAdapter, error)) *ProxyPool {
	return &ProxyPool{current: newGeneration(proxy), create: create}
}

func (p *ProxyPool) Start(ctx context.Context) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if !p.closed && p.release == nil {
		p.release = InstallProtectHook(ctx)
	}
}

func (p *ProxyPool) Reset() {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.flushDrainingLocked()
	if p.current != nil && p.current.used {
		p.retireLocked(false)
	}
}

func (p *ProxyPool) SetKeepIdleConnections(keep bool) {
	p.disableKeepIdle.Store(!keep)
	if !keep {
		p.CloseIdle()
	}
}

// CloseIdle retires the current used generation gracefully so unreferenced
// multiplexing outbounds do not hold background sessions or dead sockets while
// still letting any in-flight tracked streams and active dials finish cleanly.
func (p *ProxyPool) CloseIdle() {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.current != nil && p.current.used && !p.current.retired {
		p.retireLocked(true)
	}
}

func (p *ProxyPool) retireLocked(graceful bool) {
	old := p.current
	if old == nil {
		return
	}
	if old.retired {
		return
	}
	old.retired = true
	p.current = nil
	if graceful && (old.streams > 0 || old.inFlight > 0) {
		if p.draining == nil {
			p.draining = make(map[*generation]struct{})
		}
		p.draining[old] = struct{}{}
		// Keep old.ctx alive until in-flight dials and tracked streams finish.
		return
	}
	old.cancel()
	p.closeAsyncLocked(old)
}

func (p *ProxyPool) flushDrainingLocked() {
	for old := range p.draining {
		old.cancel()
		p.closeAsyncLocked(old)
	}
}

func (p *ProxyPool) closeAsyncLocked(old *generation) {
	delete(p.draining, old)
	old.closeOnce.Do(func() {
		p.retiring.Add(1)
		go func() { defer p.retiring.Done(); _ = old.proxy.Close() }()
	})
}

func (p *ProxyPool) checkDrainCompleteLocked(g *generation) {
	if _, ok := p.draining[g]; ok && g.streams == 0 && g.inFlight == 0 {
		g.cancel()
		p.closeAsyncLocked(g)
	}
}

func (p *ProxyPool) Close(timeout time.Duration) error {
	p.mu.Lock()
	if p.closed {
		p.mu.Unlock()
		return nil
	}
	p.closed = true
	p.flushDrainingLocked()
	old, release := p.current, p.release
	p.current = nil
	p.release = nil
	if old != nil {
		old.cancel()
	}
	p.mu.Unlock()
	var releaseOnce func()
	if release != nil {
		releaseOnce = sync.OnceFunc(release)
	}
	done := make(chan error, 1)
	go func() {
		var err error
		if old != nil {
			err = old.proxy.Close()
		}
		p.retiring.Wait()
		if releaseOnce != nil {
			releaseOnce()
		}
		done <- err
	}()
	timer := time.NewTimer(timeout)
	defer timer.Stop()
	select {
	case err := <-done:
		return err
	case <-timer.C:
		if releaseOnce != nil {
			releaseOnce()
		}
		return nil
	}
}

type Lease struct {
	deferredHandshake bool
	*generation
	pool       *ProxyPool
	Context    context.Context
	cancel     context.CancelFunc
	stop       func() bool
	finishOnce sync.Once
}

func (p *ProxyPool) Acquire(ctx context.Context) (*Lease, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.closed {
		return nil, net.ErrClosed
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if p.current == nil {
		if p.create == nil {
			return nil, net.ErrClosed
		}
		proxy, err := p.create()
		if err != nil {
			return nil, err
		}
		p.current = newGeneration(proxy)
	}
	g := p.current
	g.used = true
	g.inFlight++
	dialCtx, cancel := context.WithCancel(ctx)
	return &Lease{generation: g, pool: p, Context: dialCtx, cancel: cancel, stop: context.AfterFunc(g.ctx, cancel)}, nil
}

func (l *Lease) Proxy() C.ProxyAdapter { return l.proxy }

func (l *Lease) endLease() {
	l.finishOnce.Do(func() {
		p, g := l.pool, l.generation
		p.mu.Lock()
		defer p.mu.Unlock()
		if g.inFlight > 0 {
			g.inFlight--
		}
		p.checkDrainCompleteLocked(g)
		if p.current == g && g.streams == 0 && g.inFlight == 0 && p.disableKeepIdle.Load() {
			p.retireLocked(true)
		}
	})
}

func (l *Lease) Release() {
	l.endLease()
	l.stop()
	l.cancel()
}

// Finish discards a late result, including successful dials from a stale network.
// Only consecutive transport failures in the same generation trigger retirement.
func (l *Lease) Finish(conn io.Closer, err error, transportFailure bool) error {
	return l.finish(conn, err, transportFailure, false)
}

// On a handshake failure rotation, existing sessions may still be healthy.
// A real network change or shutdown always overrides graceful draining.
func (l *Lease) FinishStream(conn io.Closer, err error, transportFailure bool) (func(), error) {
	if err = l.finish(conn, err, transportFailure, true); err != nil {
		return nil, err
	}
	p, g := l.pool, l.generation
	return sync.OnceFunc(func() {
		p.mu.Lock()
		defer p.mu.Unlock()
		if g.streams > 0 {
			g.streams--
		}
		p.checkDrainCompleteLocked(g)
		if p.current == g && g.streams == 0 && p.disableKeepIdle.Load() {
			// Detach now, but let any dials already using this proxy finish.
			p.retireLocked(true)
		}
	}), nil
}

// DeferHandshake accounts for lazy transports whose dial returns before the
// server replies. Do not retain the request context for the life of the stream.
func (l *Lease) DeferHandshake() func(bool) {
	l.deferredHandshake = true
	p, g := l.pool, l.generation
	return func(failed bool) {
		p.mu.Lock()
		defer p.mu.Unlock()
		if p.current == g && !g.retired {
			p.recordHandshakeLocked(failed)
		}
	}
}

func (p *ProxyPool) recordHandshakeLocked(failed bool) {
	if p.current == nil || p.current.retired {
		return
	}
	if !failed {
		p.current.failures = 0
		return
	}
	p.current.failures++
	if p.current.failures >= 2 {
		p.retireLocked(true)
	}
}

func (l *Lease) finish(conn io.Closer, err error, transportFailure, track bool) error {
	p := l.pool
	p.mu.Lock()
	// Membership is cleared by hard retirement under the same lock, before
	// the lease's asynchronous context cancellation can reach the dial.
	_, draining := p.draining[l.generation]
	if p.current != l.generation && !draining {
		// Hard retirement (network Reset / pool Close): isolate old generation strictly.
		err = net.ErrClosed
	} else if ctxErr := l.Context.Err(); ctxErr != nil {
		// If generation was gracefully retired (not cancelled by CloseIdle), ctxErr
		// only occurs for a genuine caller-side timeout/cancellation.
		if transportFailure && errors.Is(ctxErr, context.DeadlineExceeded) && p.current == l.generation {
			p.recordHandshakeLocked(true)
		}
		err = ctxErr
	} else if err != nil {
		if transportFailure && p.current == l.generation {
			p.recordHandshakeLocked(true)
		}
		// Preserve caller's original error when non-nil (only replace nil if needed).
		if err == nil {
			err = net.ErrClosed
		}
	} else if transportFailure {
		p.recordHandshakeLocked(true)
	} else {
		if !l.deferredHandshake && p.current == l.generation {
			p.recordHandshakeLocked(false)
		}
	}
	if err == nil && track {
		l.streams++
	}
	p.mu.Unlock()
	l.endLease()
	if err != nil && conn != nil {
		_ = conn.Close()
	}
	return err
}
