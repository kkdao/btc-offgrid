package rns

import (
	"testing"
	"time"
)

// The same for an answer too long for one packet, which arrives another way.
func TestLongAnswerCountsOnlyOnTheLinkItsRequestWentOutOn(t *testing.T) {
	asked, tp, _ := makeActiveTestLink(t)
	other := secondLink(tp)
	receipt, err := tp.SendRequest(asked.ID, "/x", nil)
	if err != nil {
		t.Fatal(err)
	}
	made, err := PackResponse(receipt.ID, "made up")
	if err != nil {
		t.Fatal(err)
	}
	real, err := PackResponse(receipt.ID, "real")
	if err != nil {
		t.Fatal(err)
	}

	tp.deliverResourceResponse(other.ID, receipt.ID, made)
	if got, err := receipt.Response(50 * time.Millisecond); err == nil {
		t.Fatalf("a long answer on another link was taken: %v", got)
	}
	tp.deliverResourceResponse(asked.ID, receipt.ID, real)
	if got, err := receipt.Response(time.Second); err != nil || got != "real" {
		t.Fatalf("the long answer on the request's own link: got %v, %v", got, err)
	}
}
