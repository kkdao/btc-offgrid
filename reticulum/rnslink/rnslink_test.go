package rnslink

import (
	"bytes"
	"context"
	"encoding/hex"
	"errors"
	"fmt"
	"os"
	"sync"
	"testing"
	"time"

	"github.com/thatSFguy/reticulum-go/rns"
)

const (
	testTimeoutMs = 10_000
	testResendMs  = 100
	testLinkCost  = 6.0
)

// The tests that make a stamp are not parallel: stopping any exit ends every search for one.
func TestMain(m *testing.M) {
	if linkCost != LinkCost {
		fmt.Println("the app would ask for another link cost than LinkCost")
		os.Exit(1)
	}
	linkCost = testLinkCost
	restore := rns.SetAnnounceStampDifficultyForTesting(8, 8)
	code := m.Run()
	restore()
	os.Exit(code)
}

// air is a radio channel every node on it hears, except the one that sent. drop decides which
// packets are lost, and seen keeps every packet put on it.
type air struct {
	mu    sync.Mutex
	nodes map[string]func([]byte) bool
	drop  func(from string, p *rns.Packet) bool
	seen  [][]byte
}

func newAir() *air { return &air{nodes: map[string]func([]byte) bool{}} }

func (a *air) loseWhen(drop func(from string, p *rns.Packet) bool) {
	a.mu.Lock()
	a.drop = drop
	a.mu.Unlock()
}

func (a *air) put(from string, packet []byte) {
	a.mu.Lock()
	a.seen = append(a.seen, append([]byte(nil), packet...))
	if p, err := rns.ParsePacket(packet); err == nil && a.drop != nil && a.drop(from, p) {
		a.mu.Unlock()
		return
	}
	var to []func([]byte) bool
	for name, receive := range a.nodes {
		if name != from {
			to = append(to, receive)
		}
	}
	a.mu.Unlock()
	for _, receive := range to {
		receive(packet)
	}
}

func (a *air) count(want func(p *rns.Packet) bool) int {
	a.mu.Lock()
	defer a.mu.Unlock()
	n := 0
	for _, raw := range a.seen {
		if p, err := rns.ParsePacket(raw); err == nil && want(p) {
			n++
		}
	}
	return n
}

type airPort struct {
	air  *air
	name string
}

func (p airPort) Send(packet []byte) error { p.air.put(p.name, packet); return nil }

type message struct{ from, key, data string }

type heard struct {
	exits    chan string
	messages chan message
}

func newHeard() *heard { return &heard{make(chan string, 100), make(chan message, 100)} }

func (h *heard) OnExit(exit, key string, info []byte, linkCost float64, hops int) {
	h.exits <- fmt.Sprintf("%s %s %s %v %d", exit, key, info, linkCost, hops)
}
func (h *heard) OnMessage(from, key string, data []byte) {
	h.messages <- message{from, key, string(data)}
}
func (h *heard) OnLog(string) {}

func (h *heard) want(t *testing.T, want message) {
	t.Helper()
	select {
	case got := <-h.messages:
		if got != want {
			t.Fatalf("got %+v, want %+v", got, want)
		}
	case <-time.After(5 * time.Second):
		t.Fatalf("nothing came, want %+v", want)
	}
}

func (h *heard) wantNone(t *testing.T) {
	t.Helper()
	select {
	case got := <-h.messages:
		t.Fatalf("got %+v, want nothing", got)
	case <-time.After(300 * time.Millisecond):
	}
}

func startExit(t *testing.T, a *air, name string) (*Exit, *heard) {
	t.Helper()
	key, err := NewIdentity()
	if err != nil {
		t.Fatal(err)
	}
	h := newHeard()
	e, err := NewExit(key, nil, airPort{a, name}, h)
	if err != nil {
		t.Fatal(err)
	}
	e.SetResendMs(testResendMs)
	a.mu.Lock()
	a.nodes[name] = e.Receive
	a.mu.Unlock()
	t.Cleanup(e.Stop)
	return e, h
}

func startSender(t *testing.T, a *air, name string) (*Sender, *heard) {
	t.Helper()
	key, err := NewIdentity()
	if err != nil {
		t.Fatal(err)
	}
	h := newHeard()
	s, err := NewSender(key, airPort{a, name}, h)
	if err != nil {
		t.Fatal(err)
	}
	s.SetResendMs(testResendMs)
	a.mu.Lock()
	a.nodes[name] = s.Receive
	a.mu.Unlock()
	t.Cleanup(s.Stop)
	return s, h
}

func remember(t *testing.T, s *Sender, e *Exit) {
	t.Helper()
	id, err := s.Remember(e.Key(), testLinkCost)
	if err != nil || id != e.ID() {
		t.Fatalf("remember gave %q, %v, want %q", id, err, e.ID())
	}
}

func wantResult(t *testing.T, got, want int) {
	t.Helper()
	if got != want {
		t.Fatalf("result %d, want %d", got, want)
	}
}

func isLinkMessage(p *rns.Packet) bool {
	return p.DestinationType == rns.DestinationLink && p.PacketType == rns.PacketData && p.Context == rns.ContextNone
}

func isMessageProof(p *rns.Packet) bool {
	return p.PacketType == rns.PacketProof && p.Context == rns.ContextNone
}

func isLinkRequest(p *rns.Packet) bool { return p.PacketType == rns.PacketLinkRequest }

func TestMessagesGoBothWays(t *testing.T) {
	a := newAir()
	exit, atExit := startExit(t, a, "exit")
	sender, atSender := startSender(t, a, "sender")

	if err := exit.SetInfo([]byte("roof")); err != nil {
		t.Fatal(err)
	}
	if err := exit.Announce(); err == nil {
		t.Fatal("announced with no proof of work")
	}
	if _, err := exit.Stamp(testTimeoutMs); err != nil {
		t.Fatal(err)
	}
	if err := exit.Announce(); err != nil {
		t.Fatal(err)
	}
	select {
	case got := <-atSender.exits:
		if want := fmt.Sprintf("%s %s roof 6 0", exit.ID(), exit.Key()); got != want {
			t.Fatalf("heard %q, want %q", got, want)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("the exit was not heard")
	}

	senderKey := hex.EncodeToString(sender.node.id.PublicKey())
	longest := string(bytes.Repeat([]byte("x"), MaxMessage))
	for _, text := range []string{"one", "two", longest} {
		wantResult(t, sender.Send(exit.ID(), []byte(text), testTimeoutMs), Delivered)
		atExit.want(t, message{sender.ID(), senderKey, text})
		wantResult(t, exit.Answer(sender.ID(), []byte("re "+text[:3]), testTimeoutMs), Delivered)
		atSender.want(t, message{exit.ID(), exit.Key(), "re " + text[:3]})
	}
	atExit.wantNone(t)
	atSender.wantNone(t)
	if n := a.count(isLinkRequest); n != 1 {
		t.Errorf("%d link requests for one conversation, want 1", n)
	}
}

func TestASenderAsksAnExitToAnnounceItself(t *testing.T) {
	a := newAir()
	exit, _ := startExit(t, a, "exit")
	sender, atSender := startSender(t, a, "sender")
	if _, err := exit.Stamp(testTimeoutMs); err != nil {
		t.Fatal(err)
	}
	if err := sender.RequestExit(exit.ID()); err != nil {
		t.Fatal(err)
	}
	select {
	case <-atSender.exits:
	case <-time.After(5 * time.Second):
		t.Fatal("the exit did not announce itself")
	}
}

// Whatever kind of packet is lost once, each message arrives once and is confirmed.
func TestALostPacketIsMadeUpFor(t *testing.T) {
	t.Parallel()
	kinds := map[string]func(p *rns.Packet) bool{
		"link request": isLinkRequest,
		"link proof":   func(p *rns.Packet) bool { return p.Context == rns.ContextLRProof },
		"link timing":  func(p *rns.Packet) bool { return p.Context == rns.ContextLRRTT },
		"message":      isLinkMessage,
		"confirmation": isMessageProof,
	}
	for name, isKind := range kinds {
		t.Run(name, func(t *testing.T) {
			t.Parallel()
			a := newAir()
			exit, atExit := startExit(t, a, "exit")
			sender, atSender := startSender(t, a, "sender")
			remember(t, sender, exit)
			lost := map[string]bool{}
			a.loseWhen(func(from string, p *rns.Packet) bool {
				if !isKind(p) || lost[from] {
					return false
				}
				lost[from] = true
				return true
			})
			wantResult(t, sender.Send(exit.ID(), []byte("ask"), testTimeoutMs), Delivered)
			wantResult(t, exit.Answer(sender.ID(), []byte("answer"), testTimeoutMs), Delivered)
			atExit.want(t, message{sender.ID(), hex.EncodeToString(sender.node.id.PublicKey()), "ask"})
			atSender.want(t, message{exit.ID(), exit.Key(), "answer"})
			atExit.wantNone(t)
			atSender.wantNone(t)
			a.mu.Lock()
			defer a.mu.Unlock()
			if len(lost) == 0 {
				t.Fatal("no packet of this kind was lost")
			}
		})
	}
}

func TestNoAnswerForTheLinkMeansNothingWasSent(t *testing.T) {
	t.Parallel()
	a := newAir()
	exit, _ := startExit(t, a, "exit")
	sender, _ := startSender(t, a, "sender")
	remember(t, sender, exit)
	a.loseWhen(func(from string, _ *rns.Packet) bool { return from == "exit" })
	wantResult(t, sender.Send(exit.ID(), []byte("ask"), 1000), NotSentNoLink)
	if n := a.count(isLinkMessage); n != 0 {
		t.Fatalf("%d messages went out", n)
	}
	if n := a.count(isLinkRequest); n < 2 {
		t.Fatalf("the link was asked for %d times, want more than once", n)
	}
}

// A message that arrived but was never confirmed may have left, and its answer still comes.
func TestNoConfirmationMeansItMayHaveArrived(t *testing.T) {
	t.Parallel()
	a := newAir()
	exit, atExit := startExit(t, a, "exit")
	sender, atSender := startSender(t, a, "sender")
	remember(t, sender, exit)
	a.loseWhen(func(from string, p *rns.Packet) bool { return from == "exit" && isMessageProof(p) })
	wantResult(t, sender.Send(exit.ID(), []byte("ask"), 1500), NotConfirmed)
	atExit.want(t, message{sender.ID(), hex.EncodeToString(sender.node.id.PublicKey()), "ask"})
	atExit.wantNone(t)
	a.loseWhen(nil)
	wantResult(t, exit.Answer(sender.ID(), []byte("late"), testTimeoutMs), Delivered)
	atSender.want(t, message{exit.ID(), exit.Key(), "late"})
}

func TestWhatCannotBeSentIsNotSent(t *testing.T) {
	t.Parallel()
	a := newAir()
	exit, _ := startExit(t, a, "exit")
	sender, _ := startSender(t, a, "sender")
	wantResult(t, sender.Send(exit.ID(), []byte("ask"), testTimeoutMs), NotSentUnknown)
	remember(t, sender, exit)
	wantResult(t, sender.Send(exit.ID(), make([]byte, MaxMessage+1), testTimeoutMs), NotSentTooLarge)
	wantResult(t, sender.Send(exit.ID(), nil, testTimeoutMs), NotSentTooLarge)
	wantResult(t, exit.Answer(sender.ID(), []byte("answer"), testTimeoutMs), NotSentNoLink)
	a.mu.Lock()
	defer a.mu.Unlock()
	if len(a.seen) != 0 {
		t.Fatalf("%d packets went out", len(a.seen))
	}
}

func TestCancelSendEndsTheWait(t *testing.T) {
	t.Parallel()
	a := newAir()
	exit, _ := startExit(t, a, "exit")
	sender, _ := startSender(t, a, "sender")
	remember(t, sender, exit)
	a.loseWhen(func(string, *rns.Packet) bool { return true })
	time.AfterFunc(300*time.Millisecond, sender.CancelSend)
	started := time.Now()
	wantResult(t, sender.Send(exit.ID(), []byte("ask"), testTimeoutMs), NotSentNoLink)
	if waited := time.Since(started); waited > 5*time.Second {
		t.Fatalf("waited %v after the cancel", waited)
	}
}

// An exit that restarted knows nothing of the link. The message on it is lost, the next one
// goes over a new link.
func TestTheNextMessageAfterALostOneGetsANewLink(t *testing.T) {
	t.Parallel()
	a := newAir()
	exit, atExit := startExit(t, a, "exit")
	sender, _ := startSender(t, a, "sender")
	remember(t, sender, exit)
	wantResult(t, sender.Send(exit.ID(), []byte("one"), testTimeoutMs), Delivered)
	for _, p := range exit.peers {
		exit.node.tp.LinkManager().CloseLink(p.link.ID)
	}
	wantResult(t, sender.Send(exit.ID(), []byte("two"), 1000), NotConfirmed)
	wantResult(t, sender.Send(exit.ID(), []byte("three"), testTimeoutMs), Delivered)
	key := hex.EncodeToString(sender.node.id.PublicKey())
	atExit.want(t, message{sender.ID(), key, "one"})
	atExit.want(t, message{sender.ID(), key, "three"})
	if n := sender.node.tp.LinkManager().ActiveCount(); n != 1 {
		t.Fatalf("the sender holds %d links, want 1", n)
	}
}

func TestASenderHoldsOneLinkAtATime(t *testing.T) {
	t.Parallel()
	a := newAir()
	first, atFirst := startExit(t, a, "first")
	second, atSecond := startExit(t, a, "second")
	sender, atSender := startSender(t, a, "sender")
	remember(t, sender, first)
	remember(t, sender, second)
	key := hex.EncodeToString(sender.node.id.PublicKey())
	wantResult(t, sender.Send(first.ID(), []byte("one"), testTimeoutMs), Delivered)
	atFirst.want(t, message{sender.ID(), key, "one"})
	wantResult(t, sender.Send(second.ID(), []byte("two"), testTimeoutMs), Delivered)
	atSecond.want(t, message{sender.ID(), key, "two"})
	atFirst.wantNone(t)
	if n := sender.node.tp.LinkManager().ActiveCount(); n != 1 {
		t.Fatalf("the sender holds %d links, want 1", n)
	}
	wantResult(t, first.Answer(sender.ID(), []byte("late"), 1000), NotSentNoLink)
	atSender.wantNone(t)
}

// A sender gives a link to nobody, also not to one who did the work for it.
func TestASenderTakesNoLinks(t *testing.T) {
	t.Parallel()
	a := newAir()
	sender, atSender := startSender(t, a, "sender")
	other, _ := startSender(t, a, "other")
	id, err := other.Remember(hex.EncodeToString(sender.node.id.PublicKey()), testLinkCost)
	if err != nil {
		t.Fatal(err)
	}
	wantResult(t, other.Send(id, []byte("hello"), 1000), NotSentNoLink)
	atSender.wantNone(t)
	if n := a.count(func(p *rns.Packet) bool { return !isLinkRequest(p) }); n != 0 {
		t.Fatalf("the sender answered with %d packets", n)
	}
}

// Everything heard so far, put on the air again, gives the app nothing it had before.
func TestARecordingPlayedAgainGivesNoMessage(t *testing.T) {
	t.Parallel()
	a := newAir()
	exit, atExit := startExit(t, a, "exit")
	sender, atSender := startSender(t, a, "sender")
	remember(t, sender, exit)
	key := hex.EncodeToString(sender.node.id.PublicKey())
	wantResult(t, sender.Send(exit.ID(), []byte("ask"), testTimeoutMs), Delivered)
	wantResult(t, exit.Answer(sender.ID(), []byte("answer"), testTimeoutMs), Delivered)
	atExit.want(t, message{sender.ID(), key, "ask"})
	atSender.want(t, message{exit.ID(), exit.Key(), "answer"})
	a.mu.Lock()
	recording := append([][]byte(nil), a.seen...)
	a.mu.Unlock()
	for _, packet := range recording {
		a.put("recorder", packet)
	}
	atExit.wantNone(t)
	atSender.wantNone(t)
}

// linkTo opens a link to the exit without the wrapper, to put anything on it.
func linkTo(t *testing.T, a *air, exit *Exit) (*Sender, *rns.Link) {
	t.Helper()
	s, _ := startSender(t, a, "stranger")
	remember(t, s, exit)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	link, err := s.node.tp.OpenLink(ctx, exit.address, testResendMs*time.Millisecond)
	if err != nil {
		t.Fatal(err)
	}
	return s, link
}

func TestAnExitTakesOnlyMessagesThatProveWhoSentThem(t *testing.T) {
	t.Parallel()
	a := newAir()
	exit, atExit := startExit(t, a, "exit")
	stranger, link := linkTo(t, a, exit)
	raw, err := NewIdentity()
	if err != nil {
		t.Fatal(err)
	}
	victim, err := rns.IdentityFromPrivateKey(raw)
	if err != nil {
		t.Fatal(err)
	}
	put := func(b []byte) {
		t.Helper()
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		if err := stranger.node.tp.SendOnLink(ctx, link, b, testResendMs*time.Millisecond); err != nil {
			t.Fatal(err)
		}
	}
	otherLink := append([]byte(nil), link.ID...)
	otherLink[0] ^= 1
	claimed := signedFrame(1, link.ID, stranger.node.id, []byte("claimed"))
	copy(claimed[numberEnd:keyEnd], victim.PublicKey())

	put(plainFrame(1, []byte("no name")))
	put(signedFrame(1, otherLink, victim, []byte("signed for another link")))
	put(claimed)
	put([]byte{kindSigned, 0, 0})
	put([]byte{9, 0, 0, 0, 1, 'x'})
	atExit.wantNone(t)

	put(signedFrame(1, link.ID, stranger.node.id, []byte("mine")))
	atExit.want(t, message{stranger.ID(), hex.EncodeToString(stranger.node.id.PublicKey()), "mine"})

	put(signedFrame(2, link.ID, victim, []byte("another name on the same link")))
	put(plainFrame(1, []byte("an old number")))
	atExit.wantNone(t)
	wantResult(t, exit.Answer(victim.HexHash(), []byte("answer"), 1000), NotSentNoLink)
}

// A message whose time is up before it goes out does not go out, and is known not to have.
func TestAMessageThatIsTooLateIsNotSent(t *testing.T) {
	t.Parallel()
	a := newAir()
	exit, _ := startExit(t, a, "exit")
	stranger, link := linkTo(t, a, exit)
	before := a.count(isLinkMessage)
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	err := stranger.node.tp.SendOnLink(ctx, link, []byte("late"), testResendMs*time.Millisecond)
	if !errors.Is(err, rns.ErrLinkNotOpen) {
		t.Fatalf("got %v", err)
	}
	if n := a.count(isLinkMessage); n != before {
		t.Fatalf("%d messages went out", n-before)
	}
}

// An exit that ended does not go on searching for its proof of work on every core.
func TestAnExitThatEndedStartsNoSearch(t *testing.T) {
	t.Parallel()
	exit, _ := startExit(t, newAir(), "exit")
	exit.Stop()
	if _, err := exit.Stamp(testTimeoutMs); err == nil {
		t.Fatal("an exit that ended gave a stamp")
	}
	time.Sleep(500 * time.Millisecond)
	if _, found := stamps.LoadDestinationStamp(exit.address); found {
		t.Fatal("it searched on")
	}
}

// An answer nobody confirms holds up neither the answers to others nor, for longer than its own
// time, the next one to the same sender.
func TestASilentSenderHoldsUpNobodyElse(t *testing.T) {
	t.Parallel()
	a := newAir()
	exit, _ := startExit(t, a, "exit")
	silent, _ := startSender(t, a, "silent")
	other, atOther := startSender(t, a, "other")
	remember(t, silent, exit)
	remember(t, other, exit)
	wantResult(t, silent.Send(exit.ID(), []byte("ask"), testTimeoutMs), Delivered)
	wantResult(t, other.Send(exit.ID(), []byte("ask"), testTimeoutMs), Delivered)
	a.loseWhen(func(from string, p *rns.Packet) bool { return from == "silent" })

	const wait = 3000
	started := time.Now()
	results := make(chan int, 2)
	for range 2 {
		go func() { results <- exit.Answer(silent.ID(), []byte("answer"), wait) }()
	}
	time.Sleep(100 * time.Millisecond)
	wantResult(t, exit.Answer(other.ID(), []byte("answer"), testTimeoutMs), Delivered)
	if took := time.Since(started); took > wait*time.Millisecond/2 {
		t.Fatalf("the answer to the other sender waited %v", took)
	}
	atOther.want(t, message{exit.ID(), exit.Key(), "answer"})
	for range 2 {
		wantResult(t, <-results, NotConfirmed)
	}
}

// The notes on a link go away with it, also when the library drops it without a word.
func TestAnExitForgetsLinksThatAreGone(t *testing.T) {
	t.Parallel()
	a := newAir()
	exit, atExit := startExit(t, a, "exit")
	key := func(s *Sender) string { return hex.EncodeToString(s.node.id.PublicKey()) }
	first, _ := startSender(t, a, "first")
	remember(t, first, exit)
	wantResult(t, first.Send(exit.ID(), []byte("one"), testTimeoutMs), Delivered)
	atExit.want(t, message{first.ID(), key(first), "one"})
	exit.node.tp.LinkManager().SetLinkClosedHandler(nil)
	exit.mu.Lock()
	gone := exit.peers[exit.links[first.ID()]].link.ID
	exit.mu.Unlock()
	exit.node.tp.LinkManager().CloseLink(gone)

	second, _ := startSender(t, a, "second")
	remember(t, second, exit)
	wantResult(t, second.Send(exit.ID(), []byte("two"), testTimeoutMs), Delivered)
	atExit.want(t, message{second.ID(), key(second), "two"})
	exit.mu.Lock()
	defer exit.mu.Unlock()
	if len(exit.peers) != 1 || len(exit.links) != 1 {
		t.Fatalf("%d links and %d senders noted, want 1 and 1", len(exit.peers), len(exit.links))
	}
}

// An exit keeps its proof of work over a restart when the app hands it back.
func TestAStampHandedBackIsUsed(t *testing.T) {
	key, err := NewIdentity()
	if err != nil {
		t.Fatal(err)
	}
	a := newAir()
	first, err := NewExit(key, nil, airPort{a, "exit"}, newHeard())
	if err != nil {
		t.Fatal(err)
	}
	stamp, err := first.Stamp(testTimeoutMs)
	first.Stop()
	if err != nil || len(stamp) == 0 {
		t.Fatalf("stamp %x, %v", stamp, err)
	}
	stamps.mu.Lock()
	delete(stamps.stamps, string(first.address))
	stamps.mu.Unlock()
	second, err := NewExit(key, stamp, airPort{a, "exit"}, newHeard())
	if err != nil {
		t.Fatal(err)
	}
	defer second.Stop()
	if got, ok := stamps.LoadDestinationStamp(second.address); !ok || !bytes.Equal(got, stamp) {
		t.Fatalf("the stamp handed back is not the one used: %x", got)
	}
}
