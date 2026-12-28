package rnslink

import (
	"bytes"
	"context"
	"encoding/hex"
	"errors"
	"sync"

	"github.com/thatSFguy/reticulum-go/rns"
)

// maxInfo is the most bytes an exit can say about itself in an announce.
const maxInfo = 100

// linkCost is LinkCost, except in the tests, which would take minutes at that cost.
var linkCost = LinkCost

// Exit takes links from senders and answers on them.
type Exit struct {
	node    *node
	address []byte

	mu    sync.Mutex
	info  []byte
	peers map[string]*peer // by link id, only for links whose sender proved its key
	links map[string]string
}

// peer is the sender on one link.
type peer struct {
	// sending lets one Answer to this sender run at a time. Each waits for its confirmation, and
	// one sender that gives none must not hold up the others.
	sending sync.Mutex

	link  *rns.Link
	from  string
	key   []byte
	heard uint32
	sent  uint32
}

// NewExit starts an exit known by privateKey, one that NewIdentity made. stamp is what Stamp
// returned for that key before, or empty.
func NewExit(privateKey []byte, stamp []byte, port Port, listener Listener) (*Exit, error) {
	n, err := newNode(privateKey, port, listener)
	if err != nil {
		return nil, err
	}
	e := &Exit{
		node:    n,
		address: n.id.DestinationHashFor(exitName),
		peers:   map[string]*peer{},
		links:   map[string]string{},
	}
	stamps.put(e.address, stamp)
	rns.SetDestinationStampStore(stamps)
	cost := linkCost
	err = n.tp.RegisterLocal(&rns.LocalDestination{
		DestHash:      e.address,
		Identity:      n.id,
		OnPacket:      func(*rns.Packet) {},
		BuildAnnounce: e.announceNow,
		LinkCost:      &cost,
	})
	if err != nil {
		n.cancel()
		return nil, err
	}
	n.tp.LinkManager().SetDefaultInboundDataHandler(e.onLinkData)
	n.tp.LinkManager().SetLinkClosedHandler(func(linkID []byte, _ byte) { e.forget(hex.EncodeToString(linkID)) })
	n.start()
	return e, nil
}

// ID is the exit's address, which its announces carry.
func (e *Exit) ID() string { return hex.EncodeToString(e.address) }

// Key is the exit's public key, which the address is worked out from.
func (e *Exit) Key() string { return hex.EncodeToString(e.node.id.PublicKey()) }

// Receive takes one whole packet from the radio. False means it was dropped.
func (e *Exit) Receive(packet []byte) bool { return e.node.receive(packet) }

// SetResendMs sets how long to wait for an answer over the air before a packet goes out again.
func (e *Exit) SetResendMs(ms int) { e.node.setResend(ms) }

// Stamp returns the proof of work this exit's announces carry, for the app to keep. The first
// time it has to be found, which takes long and uses every core. It fails after timeoutMs, and
// the search goes on: a later call finds its result.
func (e *Exit) Stamp(timeoutMs int) ([]byte, error) {
	// The library starts the search even when nobody can wait for it any more.
	if err := e.node.ctx.Err(); err != nil {
		return nil, err
	}
	ctx, cancel := context.WithTimeout(e.node.ctx, timeout(timeoutMs))
	defer cancel()
	return rns.DestinationStamp(ctx, e.node.id, exitName)
}

// SetInfo sets what the exit says about itself in its announces.
func (e *Exit) SetInfo(info []byte) error {
	if len(info) > maxInfo {
		return errors.New("too long for an announce")
	}
	e.mu.Lock()
	e.info = append([]byte(nil), info...)
	e.mu.Unlock()
	return nil
}

// Announce tells every radio in reach that this exit is here. It fails until Stamp has found
// the proof of work.
func (e *Exit) Announce() error {
	packet, err := e.announceNow(rns.ContextNone)
	if err != nil {
		return err
	}
	return e.node.tp.Broadcast(packet)
}

// announceNow never waits for the stamp: it also runs on the thread that handles packets.
func (e *Exit) announceNow(kind byte) (*rns.Packet, error) {
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if _, err := rns.DestinationStamp(ctx, e.node.id, exitName); err != nil {
		return nil, err
	}
	e.mu.Lock()
	info := e.info
	e.mu.Unlock()
	cost := linkCost
	return rns.BuildAnnounceWithOptions(e.node.id, exitName, info, nil, kind, rns.AnnounceOptions{LinkCost: &cost})
}

// Answer sends one message to a sender that wrote to this exit, on the link it last wrote on,
// and waits for its signed confirmation for at most timeoutMs.
func (e *Exit) Answer(to string, data []byte, timeoutMs int) int {
	if len(data) == 0 || len(data) > MaxMessage {
		return NotSentTooLarge
	}
	p := e.lockPeer(to)
	if p == nil {
		return NotSentNoLink
	}
	defer p.sending.Unlock()
	e.mu.Lock()
	p.sent++
	message := plainFrame(p.sent, data)
	e.mu.Unlock()
	ctx, cancel := context.WithTimeout(e.node.ctx, timeout(timeoutMs))
	defer cancel()
	return result(e.node.tp.SendOnLink(ctx, p.link, message, e.node.resendEvery()))
}

// lockPeer waits for its turn to send to that sender, on the link it last wrote on by then. It
// returns nil when there is none.
func (e *Exit) lockPeer(to string) *peer {
	for {
		p := e.peerOf(to)
		if p == nil {
			return nil
		}
		p.sending.Lock()
		if e.peerOf(to) == p {
			return p
		}
		p.sending.Unlock()
	}
}

func (e *Exit) peerOf(to string) *peer {
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.peers[e.links[to]]
}

// Stop ends the exit for good.
func (e *Exit) Stop() {
	e.node.cancel()
	rns.AbortDestinationStamps()
}

func (e *Exit) onLinkData(linkID, plaintext []byte) {
	f, ok := parseFrame(plaintext)
	if !ok {
		return
	}
	id := hex.EncodeToString(linkID)
	e.mu.Lock()
	p := e.peers[id]
	switch {
	case p == nil:
		// A link says who is on it with its first message, and nothing is taken before that.
		link := e.node.tp.LinkManager().Get(linkID)
		if link == nil || f.key == nil || !rns.VerifyLinkIdentify(linkID, f.key, f.signature) {
			e.mu.Unlock()
			return
		}
		e.forgetGone()
		key := append([]byte(nil), f.key...)
		p = &peer{link: link, key: key, from: hex.EncodeToString(rns.IdentityHashFromPublicKey(key))}
		e.peers[id] = p
	case f.key != nil && !bytes.Equal(f.key, p.key):
		e.mu.Unlock()
		return
	}
	if f.number <= p.heard {
		e.mu.Unlock()
		return
	}
	p.heard = f.number
	e.links[p.from] = id
	from, key := p.from, hex.EncodeToString(p.key)
	e.mu.Unlock()
	e.node.listener.OnMessage(from, key, f.data)
}

// forgetGone drops the notes on links the library let go of without saying so, which it does
// when its table is full.
func (e *Exit) forgetGone() {
	for id, p := range e.peers {
		if e.node.tp.LinkManager().Get(p.link.ID) != p.link {
			e.drop(id)
		}
	}
}

func (e *Exit) forget(id string) {
	e.mu.Lock()
	defer e.mu.Unlock()
	e.drop(id)
}

func (e *Exit) drop(id string) {
	if p := e.peers[id]; p != nil {
		delete(e.peers, id)
		if e.links[p.from] == id {
			delete(e.links, p.from)
		}
	}
}

// stampStore keeps the announce stamps of this run. The app keeps them between runs.
type stampStore struct {
	mu     sync.Mutex
	stamps map[string][]byte
}

var stamps = &stampStore{stamps: map[string][]byte{}}

func (s *stampStore) put(address, stamp []byte) {
	if len(stamp) == 0 {
		return
	}
	s.mu.Lock()
	s.stamps[string(address)] = append([]byte(nil), stamp...)
	s.mu.Unlock()
}

func (s *stampStore) LoadDestinationStamp(address []byte) ([]byte, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	stamp, ok := s.stamps[string(address)]
	return stamp, ok
}

func (s *stampStore) StoreDestinationStamp(address, stamp []byte) error {
	s.put(address, stamp)
	return nil
}
