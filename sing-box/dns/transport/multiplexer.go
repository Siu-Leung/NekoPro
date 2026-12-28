package transport

import (
	"context"
	"crypto/rand"
	"encoding/binary"
	"errors"
	"net"
	"sync"
	"sync/atomic"
	"time"

	E "github.com/sagernet/sing/common/exceptions"

	mDNS "github.com/miekg/dns"
)

const (
	reuseStateUnknown int32 = iota
	reuseStateProbing
	reuseStateSupported
	reuseStateUnsupported
)

const (
	reuseProbeTimeout       = 5 * time.Second
	reuseProbeRetryInterval = time.Minute
	reuseDemoteFailureLimit = 3

	defaultTCPKeepaliveTimeout = 10 * time.Second

	reuseProbeQueryIdA uint16 = 1
	reuseProbeQueryIdB uint16 = 2
)

var monotonicStart = time.Now()

func monotonicNow() int64 {
	return max(1, int64(time.Since(monotonicStart)))
}

type queryMultiplexerOptions struct {
	dial           func(ctx context.Context) (net.Conn, error)
	write          func(conn net.Conn, message *mDNS.Msg, queryId uint16) error
	readNext       func(conn net.Conn) (*mDNS.Msg, error)
	retryReadError bool
	probeReuse     bool
	tcpKeepalive   bool
	idleTimeout    time.Duration
}

type queryMultiplexer struct {
	options    queryMultiplexerOptions
	connection *ConnPool[*multiplexConn]

	queryAccess sync.Mutex
	queryId     uint16
	queries     map[uint16]*pendingQuery

	reuseState     atomic.Int32
	demoteFailures atomic.Int32
	keepIdle       atomic.Bool

	probeAccess   sync.Mutex
	probeEpoch    uint32
	lastProbeTime time.Time
}

type multiplexConn struct {
	net.Conn
	writeAccess      sync.Mutex
	keepaliveMu      sync.Mutex
	readEpoch        atomic.Uint64
	inFlight         atomic.Int32
	keepaliveTimeout atomic.Int64
	expiresAt        atomic.Int64
}

func (c *multiplexConn) refreshDeadline() {
	c.keepaliveMu.Lock()
	defer c.keepaliveMu.Unlock()
	if c.expiresAt.Load() < 0 {
		return
	}
	timeout := c.keepaliveTimeout.Load()
	if timeout <= 0 {
		return
	}
	c.expiresAt.Store(monotonicNow() + timeout)
}

func (c *multiplexConn) updateKeepalive(timeout time.Duration) {
	c.keepaliveMu.Lock()
	defer c.keepaliveMu.Unlock()
	if timeout <= 0 {
		c.keepaliveTimeout.Store(0)
		c.expiresAt.Store(-1)
		return
	}
	effective := timeout - min(timeout/10, time.Second)
	if effective <= 0 {
		c.keepaliveTimeout.Store(0)
		c.expiresAt.Store(-1)
		return
	}
	c.keepaliveTimeout.Store(int64(effective))
	if c.expiresAt.Load() >= 0 {
		c.expiresAt.Store(monotonicNow() + int64(effective))
	}
}

func (c *multiplexConn) isAlive() bool {
	expiresAt := c.expiresAt.Load()
	if expiresAt < 0 {
		return false
	}
	if expiresAt == 0 || c.inFlight.Load() > 0 {
		return true
	}
	return monotonicNow() < expiresAt
}

// Upstream exposes the underlying net.Conn so common.Cast[*uot.Conn] in
// UDPTransport.readResponse traverses multiplexConn instead of missing *uot.Conn.
func (c *multiplexConn) Upstream() any {
	return c.Conn
}

type queryMultiplexerReadError struct {
	cause error
}

func (e *queryMultiplexerReadError) Error() string {
	return e.cause.Error()
}

func (e *queryMultiplexerReadError) Unwrap() error {
	return e.cause
}

type queryMultiplexerWriteError struct {
	cause error
}

func (e *queryMultiplexerWriteError) Error() string {
	return e.cause.Error()
}

func (e *queryMultiplexerWriteError) Unwrap() error {
	return e.cause
}

type pendingQuery struct {
	conn        *multiplexConn
	message     *mDNS.Msg
	readEpoch   uint64
	callback    func(response *mDNS.Msg, err error)
	stopContext func() bool
	stopConn    func() bool
	ctx         context.Context
	retryRead   bool
	retryOther  bool
}

func newQueryMultiplexer(options queryMultiplexerOptions) *queryMultiplexer {
	multiplexer := &queryMultiplexer{
		options: options,
		queries: make(map[uint16]*pendingQuery),
		connection: NewConnPool(ConnPoolOptions[*multiplexConn]{
			Mode: ConnPoolSingle,
			IsAlive: func(conn *multiplexConn) bool {
				return conn != nil && conn.isAlive()
			},
			Close: func(conn *multiplexConn, cause error) {
				conn.Close()
			},
		}),
	}
	multiplexer.keepIdle.Store(true)
	return multiplexer
}

func (m *queryMultiplexer) SetKeepIdleConnections(keep bool) {
	m.keepIdle.Store(keep)
	m.closeIdleConnection()
}

func (m *queryMultiplexer) CloseIdleConnections() {
	m.connection.CloseIdle()
}

func (m *queryMultiplexer) closeIdleConnection() {
	if !m.keepIdle.Load() {
		m.connection.CloseIdle()
	}
}

func (m *queryMultiplexer) Close() error {
	return m.connection.Close()
}

func (m *queryMultiplexer) Reset() {
	if m.options.probeReuse {
		m.probeAccess.Lock()
		m.probeEpoch++
		m.reuseState.Store(reuseStateUnknown)
		m.lastProbeTime = time.Time{}
		m.probeAccess.Unlock()
		m.demoteFailures.Store(0)
	}
	m.connection.Reset()
}

func (m *queryMultiplexer) Exchange(ctx context.Context, message *mDNS.Msg) (*mDNS.Msg, error) {
	done := make(chan struct{})
	var (
		response *mDNS.Msg
		err      error
	)
	m.ExchangeAsync(ctx, message, func(callbackResponse *mDNS.Msg, callbackErr error) {
		response = callbackResponse
		err = callbackErr
		close(done)
	})
	<-done
	return response, err
}

func (m *queryMultiplexer) ExchangeAsync(ctx context.Context, message *mDNS.Msg, callback func(response *mDNS.Msg, err error)) {
	m.dispatch(ctx, message, callback, true)
}

func (m *queryMultiplexer) dispatch(ctx context.Context, message *mDNS.Msg, callback func(response *mDNS.Msg, err error), retryReadError bool) {
	if m.options.probeReuse && m.reuseState.Load() != reuseStateSupported {
		m.maybeStartProbe(ctx, message)
		go m.exchangeSingle(ctx, message, callback)
		return
	}
	go m.exchangeAsync(ctx, message, callback, retryReadError)
}

func (m *queryMultiplexer) writeSingle(conn net.Conn, message *mDNS.Msg, queryId uint16) error {
	if m.options.write != nil {
		return m.options.write(conn, message, queryId)
	}
	return WriteMessage(conn, queryId, message)
}

func (m *queryMultiplexer) readSingle(conn net.Conn) (*mDNS.Msg, error) {
	if m.options.readNext != nil {
		message, err := m.options.readNext(conn)
		if err == nil && m.options.tcpKeepalive && message != nil && message.Response {
			stripEDNS0TCPKeepalive(message)
		}
		return message, err
	}
	return ReadMessage(conn)
}

func (m *queryMultiplexer) writePooled(conn net.Conn, message *mDNS.Msg, queryId uint16) error {
	if m.options.tcpKeepalive {
		if m.options.write == nil {
			return writeMessage(conn, queryId, message, true)
		}
		exMessage := message.Copy()
		if !exMessage.Response {
			setEDNS0TCPKeepalive(exMessage)
		}
		return m.options.write(conn, exMessage, queryId)
	}
	return m.options.write(conn, message, queryId)
}

func (m *queryMultiplexer) exchangeSingle(ctx context.Context, message *mDNS.Msg, callback func(response *mDNS.Msg, err error)) {
	conn, err := m.options.dial(ctx)
	if err != nil {
		callback(nil, err)
		return
	}
	defer conn.Close()
	stop := context.AfterFunc(ctx, func() {
		conn.Close()
	})
	defer stop()
	err = m.writeSingle(conn, message, message.Id)
	if err != nil {
		ctxErr := ctx.Err()
		if ctxErr != nil {
			callback(nil, ctxErr)
			return
		}
		callback(nil, E.Cause(err, "write request"))
		return
	}
	for {
		var response *mDNS.Msg
		response, err = m.readSingle(conn)
		if err != nil {
			ctxErr := ctx.Err()
			if ctxErr != nil {
				callback(nil, ctxErr)
				return
			}
			callback(nil, E.Cause(err, "read response"))
			return
		}
		if response == nil {
			continue
		}
		response.Id = message.Id
		callback(response, nil)
		return
	}
}

func (m *queryMultiplexer) maybeStartProbe(ctx context.Context, message *mDNS.Msg) {
	if len(message.Question) == 0 {
		return
	}
	m.probeAccess.Lock()
	if m.reuseState.Load() == reuseStateProbing {
		m.probeAccess.Unlock()
		return
	}
	if !m.lastProbeTime.IsZero() && time.Since(m.lastProbeTime) < reuseProbeRetryInterval {
		m.probeAccess.Unlock()
		return
	}
	m.reuseState.Store(reuseStateProbing)
	m.lastProbeTime = time.Now()
	epoch := m.probeEpoch
	m.probeAccess.Unlock()
	go m.runReuseProbe(context.WithoutCancel(ctx), message.Question[0].Name, epoch)
}

func (m *queryMultiplexer) runReuseProbe(ctx context.Context, questionName string, epoch uint32) {
	supported, dialFailed := m.executeReuseProbe(ctx, questionName)
	m.probeAccess.Lock()
	defer m.probeAccess.Unlock()
	if m.probeEpoch != epoch {
		return
	}
	switch {
	case supported:
		m.reuseState.Store(reuseStateSupported)
		m.demoteFailures.Store(0)
	case dialFailed:
		m.reuseState.Store(reuseStateUnknown)
	default:
		m.reuseState.Store(reuseStateUnsupported)
	}
}

func (m *queryMultiplexer) executeReuseProbe(ctx context.Context, questionName string) (supported bool, dialFailed bool) {
	probeCtx, cancel := context.WithTimeout(ctx, reuseProbeTimeout)
	defer cancel()
	conn, err := m.options.dial(probeCtx)
	if err != nil {
		return false, true
	}
	defer conn.Close()
	stop := context.AfterFunc(probeCtx, func() {
		conn.Close()
	})
	defer stop()
	queryA := new(mDNS.Msg)
	queryA.SetQuestion(questionName, mDNS.TypeA)
	queryAAAA := new(mDNS.Msg)
	queryAAAA.SetQuestion(questionName, mDNS.TypeAAAA)
	err = m.writeSingle(conn, queryA, reuseProbeQueryIdA)
	if err == nil {
		err = m.writeSingle(conn, queryAAAA, reuseProbeQueryIdB)
	}
	if err != nil {
		return false, false
	}
	var seenA, seenAAAA bool
	for !seenA || !seenAAAA {
		var response *mDNS.Msg
		response, err = m.readSingle(conn)
		if err != nil {
			return false, false
		}
		if response == nil {
			continue
		}
		switch response.Id {
		case reuseProbeQueryIdA:
			seenA = true
		case reuseProbeQueryIdB:
			seenAAAA = true
		}
	}
	return true, false
}

func (m *queryMultiplexer) recordConnDeath(conn *multiplexConn) {
	if !m.options.probeReuse || m.reuseState.Load() != reuseStateSupported {
		return
	}
	if conn.readEpoch.Load() == 0 {
		return
	}
	m.queryAccess.Lock()
	var pendingOnConn int
	for _, pending := range m.queries {
		if pending.conn == conn {
			pendingOnConn++
		}
	}
	m.queryAccess.Unlock()
	if pendingOnConn == 0 {
		m.demoteFailures.Store(0)
		return
	}
	if m.demoteFailures.Add(1) < reuseDemoteFailureLimit {
		return
	}
	m.probeAccess.Lock()
	if m.reuseState.Load() == reuseStateSupported {
		m.reuseState.Store(reuseStateUnsupported)
		m.lastProbeTime = time.Now()
	}
	m.probeAccess.Unlock()
	m.demoteFailures.Store(0)
}

func (m *queryMultiplexer) exchangeAsync(ctx context.Context, message *mDNS.Msg, callback func(response *mDNS.Msg, err error), retryReadError bool) {
	for firstAttempt := true; ; firstAttempt = false {
		conn, connCtx, created, err := m.connection.AcquireShared(ctx, m.dialConn)
		if err != nil {
			callback(nil, err)
			return
		}
		if created {
			go m.recvLoop(conn)
		}
		queryId, err := m.register(ctx, connCtx, conn, message, callback, retryReadError && m.options.retryReadError && !created, retryReadError)
		if err != nil {
			m.connection.Release(conn, true)
			m.closeIdleConnection()
			callback(nil, err)
			return
		}
		conn.writeAccess.Lock()
		if ctxErr := ctx.Err(); ctxErr != nil {
			conn.writeAccess.Unlock()
			pending := m.take(queryId)
			if pending != nil {
				m.connection.Release(conn, true)
				m.closeIdleConnection()
				callback(nil, ctxErr)
			}
			return
		}
		deadline, _ := ctx.Deadline()
		conn.SetWriteDeadline(deadline)
		var (
			writeCancelAccess sync.Mutex
			writeDone         bool
		)
		stopWrite := context.AfterFunc(ctx, func() {
			writeCancelAccess.Lock()
			if !writeDone {
				conn.SetWriteDeadline(time.Unix(1, 0))
			}
			writeCancelAccess.Unlock()
		})
		writeErr := m.writePooled(conn, message, queryId)
		if !stopWrite() {
			writeCancelAccess.Lock()
			writeDone = true
			writeCancelAccess.Unlock()
		}
		conn.SetWriteDeadline(time.Time{})
		conn.writeAccess.Unlock()
		if writeErr == nil {
			conn.refreshDeadline()
			return
		}
		pending := m.take(queryId)
		m.connection.Invalidate(conn, &queryMultiplexerWriteError{cause: writeErr})
		if pending == nil {
			return
		}
		if ctxErr := ctx.Err(); ctxErr != nil {
			callback(nil, ctxErr)
			return
		}
		if !created && firstAttempt {
			continue
		}
		callback(nil, E.Cause(writeErr, "write request"))
		return
	}
}

func (m *queryMultiplexer) dialConn(ctx context.Context) (*multiplexConn, error) {
	conn, err := m.options.dial(ctx)
	if err != nil {
		return nil, err
	}
	mConn := &multiplexConn{Conn: conn}
	if m.options.tcpKeepalive {
		mConn.keepaliveTimeout.Store(int64(defaultTCPKeepaliveTimeout))
		mConn.expiresAt.Store(monotonicNow() + int64(defaultTCPKeepaliveTimeout))
	} else if m.options.idleTimeout > 0 {
		mConn.keepaliveTimeout.Store(int64(m.options.idleTimeout))
		mConn.expiresAt.Store(monotonicNow() + int64(m.options.idleTimeout))
	}
	return mConn, nil
}

func randomQueryID() (uint16, bool) {
	var b [2]byte
	if _, err := rand.Read(b[:]); err == nil {
		return binary.BigEndian.Uint16(b[:]), true
	}
	return 0, false
}

func dnsResponseMatchesQuery(query *mDNS.Msg, response *mDNS.Msg) bool {
	if response == nil || !response.Response {
		return false
	}
	if query == nil || len(query.Question) == 0 {
		return true
	}
	if len(response.Question) == 0 {
		// Some resolvers omit the Question section on parser/server error responses
		// (e.g. FORMERR/NOTIMP/SERVFAIL/REFUSED). Never accept RcodeSuccess or
		// RcodeNameError (NXDOMAIN) without a matching Question, and never accept
		// empty-Question packets carrying Answer or Authority (SOA) records.
		if len(response.Answer) != 0 || len(response.Ns) != 0 {
			return false
		}
		switch response.Rcode {
		case mDNS.RcodeFormatError, mDNS.RcodeNotImplemented, mDNS.RcodeServerFailure, mDNS.RcodeRefused:
			return true
		default:
			return false
		}
	}
	if len(response.Question) != len(query.Question) {
		return false
	}
	for i := range query.Question {
		q := query.Question[i]
		rq := response.Question[i]
		if q.Qtype != rq.Qtype || q.Qclass != rq.Qclass || mDNS.CanonicalName(q.Name) != mDNS.CanonicalName(rq.Name) {
			return false
		}
	}
	return true
}

func (m *queryMultiplexer) register(ctx context.Context, connCtx context.Context, conn *multiplexConn, message *mDNS.Msg, callback func(response *mDNS.Msg, err error), retryRead bool, retryOther bool) (uint16, error) {
	m.queryAccess.Lock()
	defer m.queryAccess.Unlock()
	start, ok := randomQueryID()
	if !ok {
		m.queryId++
		start = m.queryId
	}
	queryId := start
	for {
		if _, exists := m.queries[queryId]; !exists {
			break
		}
		queryId++
		if queryId == start {
			return 0, E.New("no available query ID")
		}
	}
	m.queryId = queryId
	pending := &pendingQuery{
		conn:       conn,
		message:    message,
		readEpoch:  conn.readEpoch.Load(),
		callback:   callback,
		ctx:        ctx,
		retryRead:  retryRead,
		retryOther: retryOther,
	}
	conn.inFlight.Add(1)
	m.queries[queryId] = pending
	pending.stopContext = context.AfterFunc(ctx, func() {
		m.completeContextDone(queryId, ctx)
	})
	pending.stopConn = context.AfterFunc(connCtx, func() {
		m.completeConnDone(queryId, connCtx)
	})
	return queryId, nil
}

func (m *queryMultiplexer) completeConnDone(queryId uint16, connCtx context.Context) {
	pending := m.take(queryId)
	if pending == nil {
		return
	}
	if ctxErr := pending.ctx.Err(); ctxErr != nil {
		pending.callback(nil, ctxErr)
		return
	}
	connErr := context.Cause(connCtx)
	var retry bool
	switch connErr.(type) {
	case *queryMultiplexerReadError:
		retry = pending.retryRead
	case *queryMultiplexerWriteError:
		retry = pending.retryOther
	default:
		if errors.Is(connErr, context.DeadlineExceeded) {
			retry = pending.retryOther
		}
	}
	if retry {
		m.dispatch(pending.ctx, pending.message, pending.callback, false)
		return
	}
	pending.callback(nil, connErr)
}

func (m *queryMultiplexer) take(queryId uint16) *pendingQuery {
	m.queryAccess.Lock()
	pending, loaded := m.queries[queryId]
	if !loaded {
		m.queryAccess.Unlock()
		return nil
	}
	delete(m.queries, queryId)
	pending.conn.inFlight.Add(-1)
	m.queryAccess.Unlock()
	pending.stopContext()
	pending.stopConn()
	return pending
}

func (m *queryMultiplexer) takeMatchedResponse(conn *multiplexConn, response *mDNS.Msg) *pendingQuery {
	if response == nil {
		return nil
	}
	m.queryAccess.Lock()
	pending, loaded := m.queries[response.Id]
	if !loaded || pending.conn != conn || !dnsResponseMatchesQuery(pending.message, response) {
		m.queryAccess.Unlock()
		return nil
	}
	delete(m.queries, response.Id)
	pending.conn.inFlight.Add(-1)
	m.queryAccess.Unlock()
	pending.stopContext()
	pending.stopConn()
	return pending
}

func (m *queryMultiplexer) complete(conn *multiplexConn, response *mDNS.Msg, err error, releaseConn bool) bool {
	pending := m.takeMatchedResponse(conn, response)
	if pending == nil {
		return false
	}
	conn.readEpoch.Add(1)
	if releaseConn {
		m.connection.Release(pending.conn, true)
	}
	if response != nil {
		response.Id = pending.message.Id
	}
	pending.callback(response, err)
	m.closeIdleConnection()
	return true
}

func (m *queryMultiplexer) completeContextDone(queryId uint16, ctx context.Context) {
	pending := m.take(queryId)
	if pending == nil {
		return
	}
	err := ctx.Err()
	if errors.Is(err, context.DeadlineExceeded) && pending.conn.readEpoch.Load() == pending.readEpoch {
		// Retire the connection from new queries without tearing down other
		// in-flight queries on it; ConnPool closes it immediately when no
		// other users remain or once the last in-flight user finishes.
		m.connection.Release(pending.conn, false)
	} else {
		m.connection.Release(pending.conn, true)
	}
	pending.callback(nil, err)
	m.closeIdleConnection()
}

func (m *queryMultiplexer) recvLoop(conn *multiplexConn) {
	for {
		var (
			message      *mDNS.Msg
			keepalive    time.Duration
			hasKeepalive bool
			err          error
		)
		if m.options.tcpKeepalive && m.options.readNext == nil {
			message, keepalive, hasKeepalive, err = readMessage(conn)
		} else {
			message, err = m.readSingle(conn)
		}
		if err != nil {
			m.recordConnDeath(conn)
			m.connection.Invalidate(conn, &queryMultiplexerReadError{cause: err})
			return
		}
		if message == nil {
			continue
		}
		if m.complete(conn, message, nil, true) && m.options.tcpKeepalive {
			if hasKeepalive {
				conn.updateKeepalive(keepalive)
			} else {
				conn.refreshDeadline()
			}
		}
	}
}
