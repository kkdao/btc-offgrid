package rns

import (
	"testing"
	"time"
)

func radioTransport(t *testing.T) (*Transport, *captureIface, *Identity, []byte) {
	t.Helper()
	id, err := NewIdentity()
	if err != nil {
		t.Fatal(err)
	}
	iface := newCaptureIface()
	tp := NewTransport(noopLogger{})
	tp.AddInterface(iface)
	dest := id.DestinationHashFor("test.radio")
	if err := tp.RegisterLocal(&LocalDestination{DestHash: dest, Identity: id, OnPacket: func(*Packet) {}}); err != nil {
		t.Fatal(err)
	}
	return tp, iface, id, dest
}

func plainPacketTo(t *testing.T, dest []byte) []byte {
	t.Helper()
	raw, err := (&Packet{DestinationType: DestinationSingle, PacketType: PacketData, DestHash: dest, Data: []byte("anything")}).Pack()
	if err != nil {
		t.Fatal(err)
	}
	return raw
}

// A stranger's plain packet is answered with a signed proof by default, whatever is in it.
func TestRadioGivesAPlainPacketNoAnswer(t *testing.T) {
	tp, iface, _, dest := radioTransport(t)
	tp.dispatch(plainPacketTo(t, dest))
	if n := len(iface.Snapshot()); n != 1 {
		t.Fatalf("the library as it is sent %d packets, want its one proof", n)
	}
	tp.UseForRadio()
	tp.dispatch(plainPacketTo(t, dest))
	if n := len(iface.Snapshot()); n != 1 {
		t.Fatalf("a radio transport answered a plain packet, %d packets in all", n)
	}
}

// Every kind of link packet the app does not use is dropped, the ones it uses are not.
func TestRadioLooksOnlyAtWhatTheAppUses(t *testing.T) {
	used := map[byte]bool{ContextNone: true, ContextKeepalive: true, ContextLRRTT: true, ContextLinkClose: true}
	for context := 0; context < 256; context++ {
		p := &Packet{DestinationType: DestinationLink, PacketType: PacketData, Context: byte(context)}
		if radioWants(p) != used[byte(context)] {
			t.Errorf("link data with context 0x%02x: wanted %v", context, radioWants(p))
		}
	}
	proofs := map[byte]bool{ContextNone: true, ContextLRProof: true}
	for context := 0; context < 256; context++ {
		p := &Packet{DestinationType: DestinationLink, PacketType: PacketProof, Context: byte(context)}
		if radioWants(p) != proofs[byte(context)] {
			t.Errorf("link proof with context 0x%02x: wanted %v", context, radioWants(p))
		}
	}
	if radioWants(&Packet{DestinationType: DestinationSingle, PacketType: PacketProof}) {
		t.Error("a proof of a plain packet was wanted")
	}
}

// An answer goes out once on a radio, and three times without it.
func TestRadioRepeatsNoAnswer(t *testing.T) {
	for _, forRadio := range []bool{false, true} {
		tp, iface, id, dest := radioTransport(t)
		if forRadio {
			tp.UseForRadio()
		}
		_, request, err := NewLinkManager().StartLinkAsInitiator(dest, nil)
		if err != nil {
			t.Fatal(err)
		}
		raw, err := request.Pack()
		if err != nil {
			t.Fatal(err)
		}
		tp.dispatch(raw)
		time.Sleep(1300 * time.Millisecond)
		want := 3
		if forRadio {
			want = 1
		}
		if n := len(iface.Snapshot()); n != want {
			t.Errorf("for radio %v: the link proof went out %d times, want %d (identity %s)", forRadio, n, want, id.HexHash()[:8])
		}
	}
}
