package transport

import (
	"context"
	"testing"
	"time"

	mDNS "github.com/miekg/dns"
)

func TestQueryMultiplexerRejectsMismatchedConnQRAndQuestion(t *testing.T) {
	m := &queryMultiplexer{
		queries: make(map[uint16]*pendingQuery),
	}
	connA := &multiplexConn{}
	connB := &multiplexConn{}
	query := new(mDNS.Msg)
	query.SetQuestion("example.com.", mDNS.TypeA)

	var gotResp *mDNS.Msg
	qid, err := m.register(context.Background(), context.Background(), connA, query, func(resp *mDNS.Msg, err error) {
		gotResp = resp
	}, false, false)
	if err != nil {
		t.Fatalf("register failed: %v", err)
	}

	// 1. Response arriving on a different conn must be ignored without consuming pending query.
	wrongConnResp := new(mDNS.Msg)
	wrongConnResp.SetReply(query)
	wrongConnResp.Id = qid
	if p := m.takeMatchedResponse(connB, wrongConnResp); p != nil {
		t.Fatal("accepted response from wrong multiplexConn")
	}

	// 2. Non-response packet (QR=false) must be ignored.
	notAResponse := new(mDNS.Msg)
	notAResponse.SetQuestion("example.com.", mDNS.TypeA)
	notAResponse.Id = qid
	if p := m.takeMatchedResponse(connA, notAResponse); p != nil {
		t.Fatal("accepted DNS packet with QR=false")
	}

	// 3. Response for a different Question must be ignored.
	wrongQuestion := new(mDNS.Msg)
	wrongQuestion.SetReply(query)
	wrongQuestion.Id = qid
	wrongQuestion.Question[0].Name = "spoofed.example."
	if p := m.takeMatchedResponse(connA, wrongQuestion); p != nil {
		t.Fatal("accepted DNS response with mismatched Question")
	}

	// 4. Legitimate matching response on connA must still complete the pending query.
	goodResp := new(mDNS.Msg)
	goodResp.SetReply(query)
	goodResp.Id = qid
	p := m.takeMatchedResponse(connA, goodResp)
	if p == nil {
		t.Fatal("expected legitimate matching response to succeed")
	}
	p.callback(goodResp, nil)
	if gotResp != goodResp {
		t.Fatal("callback did not receive matching response")
	}
}

func TestQueryMultiplexerUsesRandomQueryIDs(t *testing.T) {
	m := &queryMultiplexer{
		queries: make(map[uint16]*pendingQuery),
	}
	conn := &multiplexConn{}
	msg := new(mDNS.Msg)
	msg.SetQuestion("random.example.", mDNS.TypeA)

	sequential := 0
	var prev uint16
	for i := 0; i < 16; i++ {
		ctx, cancel := context.WithTimeout(context.Background(), time.Second)
		id, err := m.register(ctx, ctx, conn, msg, func(*mDNS.Msg, error) {}, false, false)
		if err != nil {
			cancel()
			t.Fatalf("register %d failed: %v", i, err)
		}
		if i > 0 && id == prev+1 {
			sequential++
		}
		prev = id
		_ = m.take(id)
		cancel()
	}
	if sequential >= 12 {
		t.Fatalf("query IDs appear sequential (%d/15 consecutive increments)", sequential)
	}
}

func TestQueryMultiplexerBlocksEmptyQuestionNXDOMAINAndSpoofedReadEpoch(t *testing.T) {
	m := &queryMultiplexer{
		queries: make(map[uint16]*pendingQuery),
	}
	m.keepIdle.Store(true)
	conn := &multiplexConn{}
	// Query without trailing dot (non-FQDN) should still match wire FQDN reply.
	query := new(mDNS.Msg)
	query.SetQuestion("MixedCase.Example.Com", mDNS.TypeA)
	query.Question[0].Name = "MixedCase.Example.Com"

	qid, err := m.register(context.Background(), context.Background(), conn, query, func(*mDNS.Msg, error) {}, false, false)
	if err != nil {
		t.Fatalf("register failed: %v", err)
	}
	initialEpoch := conn.readEpoch.Load()

	// 1. Forged empty-Question NXDOMAIN (with or without SOA) must be rejected and must not advance readEpoch.
	forgedNX := &mDNS.Msg{
		MsgHdr: mDNS.MsgHdr{
			Id:       qid,
			Response: true,
			Rcode:    mDNS.RcodeNameError,
		},
	}
	if m.complete(conn, forgedNX, nil, false) {
		t.Fatal("accepted empty-Question NXDOMAIN response")
	}
	if conn.readEpoch.Load() != initialEpoch {
		t.Fatal("unmatched packet advanced conn.readEpoch")
	}

	// 2. Empty-Question FORMERR carrying an Authority/Answer record must be rejected.
	forgedFormErr := &mDNS.Msg{
		MsgHdr: mDNS.MsgHdr{
			Id:       qid,
			Response: true,
			Rcode:    mDNS.RcodeFormatError,
		},
		Ns: []mDNS.RR{
			&mDNS.SOA{Hdr: mDNS.RR_Header{Name: "example.com.", Rrtype: mDNS.TypeSOA, Class: mDNS.ClassINET, Ttl: 3600}},
		},
	}
	if m.complete(conn, forgedFormErr, nil, false) {
		t.Fatal("accepted empty-Question FORMERR with Ns records")
	}

	// 3. Matching FQDN response with different ASCII case must succeed and advance readEpoch.
	goodResp := new(mDNS.Msg)
	goodResp.SetReply(query)
	goodResp.Id = qid
	goodResp.Question[0].Name = "mixedcase.example.com."
	if !m.complete(conn, goodResp, nil, false) {
		t.Fatal("failed to match canonical FQDN response for non-FQDN query")
	}
	if conn.readEpoch.Load() != initialEpoch+1 {
		t.Fatalf("expected readEpoch=%d after matched response, got %d", initialEpoch+1, conn.readEpoch.Load())
	}
}

