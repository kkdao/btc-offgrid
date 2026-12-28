package rns

import (
	"bytes"
	"testing"
	"time"
)

// secondLink adds another open link, with keys of its own, to the transport.
func secondLink(tp *Transport) *Link {
	link := &Link{
		ID:           bytes.Repeat([]byte{0xCD}, IdentityHashLen),
		State:        LinkActive,
		Signing:      bytes.Repeat([]byte{0x33}, 32),
		Encryption:   bytes.Repeat([]byte{0x44}, 32),
		CreatedAt:    time.Now(),
		LastActivity: time.Now(),
	}
	tp.linkManager.mu.Lock()
	tp.linkManager.links[bytesHexEncode(link.ID)] = link
	tp.linkManager.mu.Unlock()
	return link
}

func answerOn(t *testing.T, tp *Transport, link *Link, requestID []byte, answer string) {
	t.Helper()
	body, err := PackResponse(requestID, answer)
	if err != nil {
		t.Fatal(err)
	}
	p, err := BuildLinkDataPacket(link.ID, link.Signing, link.Encryption, body)
	if err != nil {
		t.Fatal(err)
	}
	p.Context = ContextResponse
	raw, err := p.Pack()
	if err != nil {
		t.Fatal(err)
	}
	tp.dispatch(raw)
}

// The id of a request can be worked out by anyone who heard it, so the peer of another open
// link can name it in an answer. That answer must not count, and must not use the request up.
func TestAnswerCountsOnlyOnTheLinkItsRequestWentOutOn(t *testing.T) {
	asked, tp, _ := makeActiveTestLink(t)
	other := secondLink(tp)
	receipt, err := tp.SendRequest(asked.ID, "/x", nil)
	if err != nil {
		t.Fatal(err)
	}

	answerOn(t, tp, other, receipt.ID, "made up")
	if got, err := receipt.Response(50 * time.Millisecond); err == nil {
		t.Fatalf("an answer on another link was taken: %v", got)
	}

	answerOn(t, tp, asked, receipt.ID, "real")
	got, err := receipt.Response(time.Second)
	if err != nil || got != "real" {
		t.Fatalf("the answer on the request's own link: got %v, %v", got, err)
	}
}
