package rnslink

import (
	"bytes"
	"context"
	"encoding/hex"
	"sync"
	"time"

	"github.com/thatSFguy/reticulum-go/rns"
)

// freshFor is how long after the exit was last heard its link is still used. After that the exit
// may have restarted and forgotten the link, and a message sent on it would be lost.
const freshFor = 2 * time.Minute

// Sender sends to one exit at a time and hears that exit's answers.
type Sender struct {
	node *node

	// sending lets one Send run at a time.
	sending sync.Mutex

	mu         sync.Mutex
	link       *rns.Link
	exit       []byte
	isKnown    bool // the exit has confirmed a message that says who this sender is
	sent       uint32
	heard      uint32
	lastHeard  time.Time
	cancelSend context.CancelFunc
}

// NewSender starts a sender known by privateKey, one that NewIdentity made.
func NewSender(privateKey []byte, port Port, listener Listener) (*Sender, error) {
	n, err := newNode(privateKey, port, listener)
	if err != nil {
		return nil, err
	}
	s := &Sender{node: n}
	n.tp.RegisterAnnounceHandler(exitAnnounces{listener})
	n.tp.LinkManager().SetDefaultInboundDataHandler(s.onLinkData)
	n.start()
	return s, nil
}

// ID is what an exit sees as the sender of this phone's messages.
func (s *Sender) ID() string { return s.node.id.HexHash() }

// Receive takes one whole packet from the radio. False means it was dropped.
func (s *Sender) Receive(packet []byte) bool { return s.node.receive(packet) }

// SetResendMs sets how long to wait for an answer over the air before a packet goes out again.
func (s *Sender) SetResendMs(ms int) { s.node.setResend(ms) }

// Remember makes an exit known by its public key and its link cost, as OnExit reported them
// before, so that it need not be heard again first. It returns the exit's id.
func (s *Sender) Remember(key string, linkCost float64) (string, error) {
	k, err := parseHex(key, rns.PublicKeyLen)
	if err != nil {
		return "", err
	}
	exit := exitAddress(k)
	if s.node.tp.Recall(exit) == nil {
		now := time.Now()
		s.node.tp.Restore(&rns.KnownIdentity{
			DestHash:      exit,
			PublicKey:     k,
			NameHash:      rns.NameHash(exitName),
			LinkCost:      &linkCost,
			LastSeen:      now,
			PathLearnedAt: now,
		})
	}
	return hex.EncodeToString(exit), nil
}

// RequestExit asks over the radio for the exit to announce itself now.
func (s *Sender) RequestExit(exit string) error {
	e, err := parseHex(exit, rns.IdentityHashLen)
	if err != nil {
		return err
	}
	return s.node.tp.RequestPathAfter(e, s.node.resendEvery())
}

// Send sends one message to an exit and waits for that exit's signed confirmation, for at most
// timeoutMs in all. It opens a link first when none to that exit is in use.
func (s *Sender) Send(exit string, data []byte, timeoutMs int) int {
	s.sending.Lock()
	defer s.sending.Unlock()
	if len(data) == 0 || len(data) > MaxMessage {
		return NotSentTooLarge
	}
	e, err := parseHex(exit, rns.IdentityHashLen)
	if err != nil || s.node.tp.Recall(e) == nil {
		return NotSentUnknown
	}
	ctx, cancel := context.WithTimeout(s.node.ctx, timeout(timeoutMs))
	defer cancel()
	s.mu.Lock()
	s.cancelSend = cancel
	s.mu.Unlock()

	link := s.usableLink(e)
	if link == nil {
		s.Close()
		link, err = s.node.tp.OpenLink(ctx, e, s.node.resendEvery())
		if err != nil {
			return NotSentNoLink
		}
	}
	s.mu.Lock()
	if s.link != link {
		s.link, s.exit, s.isKnown, s.sent, s.heard = link, e, false, 0, 0
		s.lastHeard = time.Now()
	}
	s.sent++
	message := plainFrame(s.sent, data)
	if !s.isKnown {
		message = signedFrame(s.sent, link.ID, s.node.id, data)
	}
	s.mu.Unlock()

	err = s.node.tp.SendOnLink(ctx, link, message, s.node.resendEvery())
	s.mu.Lock()
	if err == nil {
		s.isKnown = true
		s.lastHeard = time.Now()
	} else {
		// The next message gets a link of its own. This one stays open until then, since the
		// message may have arrived and its answer still be on the way.
		s.lastHeard = time.Time{}
	}
	s.mu.Unlock()
	return result(err)
}

// usableLink is the open link to that exit, nil when there is none it was heard on lately.
func (s *Sender) usableLink(exit []byte) *rns.Link {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.link == nil || !bytes.Equal(s.exit, exit) || !s.link.IsActive() || time.Since(s.lastHeard) > freshFor {
		return nil
	}
	return s.link
}

// CancelSend ends the Send that is waiting, if any.
func (s *Sender) CancelSend() {
	s.mu.Lock()
	cancel := s.cancelSend
	s.mu.Unlock()
	if cancel != nil {
		cancel()
	}
}

// Close closes the link in use, if any, and tells the exit so.
func (s *Sender) Close() {
	s.mu.Lock()
	link := s.link
	s.link = nil
	s.mu.Unlock()
	if link != nil {
		s.node.tp.TeardownLink(link.ID)
	}
}

// Stop ends the sender for good.
func (s *Sender) Stop() {
	s.Close()
	s.node.cancel()
}

func (s *Sender) onLinkData(linkID, plaintext []byte) {
	f, ok := parseFrame(plaintext)
	if !ok || f.key != nil {
		return
	}
	s.mu.Lock()
	if s.link == nil || !bytes.Equal(s.link.ID, linkID) || f.number <= s.heard {
		s.mu.Unlock()
		return
	}
	s.heard = f.number
	s.lastHeard = time.Now()
	exit := s.exit
	s.mu.Unlock()
	known := s.node.tp.Recall(exit)
	if known == nil {
		return
	}
	s.node.listener.OnMessage(hex.EncodeToString(exit), hex.EncodeToString(known.PublicKey), f.data)
}

// exitAnnounces passes on the announces of exits.
type exitAnnounces struct{ listener Listener }

func (exitAnnounces) AspectMatch(nameHash []byte) bool {
	return bytes.Equal(nameHash, rns.NameHash(exitName))
}

func (h exitAnnounces) OnAnnounce(a *rns.Announce) {
	cost := rns.LRCost
	if a.LinkCost != nil {
		cost = *a.LinkCost
	}
	h.listener.OnExit(hex.EncodeToString(a.DestHash), hex.EncodeToString(a.PublicKey), a.AppData, cost, int(a.Hops))
}
