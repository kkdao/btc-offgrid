package rns

import "testing"

func TestComputedStampTabIsTheOneOtherNodesUse(t *testing.T) {
	if !StampTabOK() {
		t.Fatal("the computed stamp table does not match its digest")
	}
	for f := range stampTab {
		off := stampTab
		off[f]++
		if stampTabMatches(off) {
			t.Fatalf("entry %d one off still matches the digest", f)
		}
	}
}
