// Package rnslink sends small private messages between two phones over Reticulum. It is what
// the app sees of the Reticulum library, with only types gomobile can hand to Kotlin.
//
// A Sender opens a link to one exit at a time and takes none from others. An Exit takes links
// and answers on them. Neither opens a network connection: whole packets go out through Port
// and come in through Receive, and the app carries them to and from the radio.
package rnslink

import (
	"context"
	"encoding/hex"
	"errors"
	"fmt"
	"sync/atomic"
	"time"

	"github.com/thatSFguy/reticulum-go/rns"
)

// How a send ended. With every NotSent result no part of the message went out.
const (
	Delivered = 0
	// NotSentNoLink means the other side did not answer the request for a link.
	NotSentNoLink = 1
	// NotSentUnknown means the other side's key is not known.
	NotSentUnknown  = 2
	NotSentTooLarge = 3
	// NotConfirmed means the message may have left and may have arrived.
	NotConfirmed = 4
)

const (
	// exitName is what the address of an exit is worked out from, with its key.
	exitName = "btcoffgrid.exit"

	// LinkCost is the work in bits an exit asks of whoever opens a link to it.
	LinkCost = 15.0

	inboxSize        = 64
	defaultResend    = 8 * time.Second
	linkSweepSeconds = 5
)

// Port is the way to the radio.
type Port interface {
	// Send hands one whole packet to the radio.
	Send(packet []byte) error
}

// Listener hears what comes in. Its methods are called one after the other from the thread
// that handles packets, so they must return at once and must not call back.
type Listener interface {
	// OnExit reports an exit that announced itself. info is whatever its owner put there.
	OnExit(exit string, key string, info []byte, linkCost float64, hops int)
	// OnMessage reports one message. key is the sender's public key, which it proved to hold.
	OnMessage(from string, key string, data []byte)
	OnLog(line string)
}

// NewIdentity makes the private key a Sender or an Exit is known by.
func NewIdentity() ([]byte, error) {
	if !rns.StampTabOK() {
		return nil, errStampTab
	}
	id, err := rns.NewIdentity()
	if err != nil {
		return nil, err
	}
	return id.PrivateKey(), nil
}

var errStampTab = errors.New("the table of stamp costs came out wrong on this phone")

// node is what a Sender and an Exit share.
type node struct {
	id       *rns.Identity
	tp       *rns.Transport
	wire     *wire
	listener Listener
	ctx      context.Context
	cancel   context.CancelFunc
	resend   atomic.Int64
}

func newNode(privateKey []byte, port Port, listener Listener) (*node, error) {
	if !rns.StampTabOK() {
		return nil, errStampTab
	}
	if port == nil || listener == nil {
		return nil, errors.New("no port or no listener")
	}
	id, err := rns.IdentityFromPrivateKey(append([]byte(nil), privateKey...))
	if err != nil {
		return nil, err
	}
	ctx, cancel := context.WithCancel(context.Background())
	n := &node{id: id, listener: listener, ctx: ctx, cancel: cancel}
	n.resend.Store(int64(defaultResend))
	n.wire = &wire{port: port, inbox: make(chan []byte, inboxSize), done: ctx.Done()}
	n.tp = rns.NewTransport(logger{listener})
	n.tp.UseForRadio()
	n.tp.AddInterface(n.wire)
	n.tp.SetLinkLifetime(0, 0, linkSweepSeconds*time.Second)
	return n, nil
}

func (n *node) start() {
	go n.tp.Run(n.ctx)
	go n.tp.RunLinkSweeper(n.ctx)
}

// receive takes one whole packet from the radio. False means it was dropped, since too many
// were waiting.
func (n *node) receive(packet []byte) bool {
	select {
	case n.wire.inbox <- append([]byte(nil), packet...):
		return true
	default:
		return false
	}
}

func (n *node) resendEvery() time.Duration { return time.Duration(n.resend.Load()) }

func (n *node) setResend(ms int) {
	if ms > 0 {
		n.resend.Store(int64(time.Duration(ms) * time.Millisecond))
	}
}

// result turns an error of SendOnLink into what the app is told.
func result(err error) int {
	switch {
	case err == nil:
		return Delivered
	case errors.Is(err, rns.ErrLinkNotOpen):
		return NotSentNoLink
	case errors.Is(err, rns.ErrMessageTooLarge):
		return NotSentTooLarge
	default:
		return NotConfirmed
	}
}

func timeout(ms int) time.Duration { return time.Duration(ms) * time.Millisecond }

func exitAddress(key []byte) []byte {
	return rns.DestinationHash(rns.NameHash(exitName), rns.IdentityHashFromPublicKey(key))
}

func parseHex(text string, size int) ([]byte, error) {
	b, err := hex.DecodeString(text)
	if err != nil || len(b) != size {
		return nil, fmt.Errorf("want %d bytes as hex", size)
	}
	return b, nil
}

// wire is the port as the library sees it.
type wire struct {
	port  Port
	inbox chan []byte
	done  <-chan struct{}
}

func (w *wire) Send(packet []byte) error { return w.port.Send(append([]byte(nil), packet...)) }
func (w *wire) Inbox() <-chan []byte     { return w.inbox }
func (w *wire) Done() <-chan struct{}    { return w.done }

// logger passes on warnings and errors only: lower lines come with every packet.
type logger struct{ listener Listener }

func (l logger) Printf(format string, args ...any) { l.listener.OnLog(fmt.Sprintf(format, args...)) }

func (l logger) Logf(level rns.LogLevel, format string, args ...any) {
	if level >= rns.LogWarn {
		l.Printf(format, args...)
	}
}
