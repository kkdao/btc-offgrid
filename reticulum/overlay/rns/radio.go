package rns

import (
	"context"
	"encoding/hex"
	"errors"
	"fmt"
	"time"
)

// What this app adds to the library: a way to open a link and to send on one that suits a slow
// radio, where a packet is repeated until its answer comes and never without need.

var (
	// ErrLinkNotOpen means the link was already closed or the time was up, and nothing was sent.
	ErrLinkNotOpen = errors.New("link send: the link is not open")
	// ErrMessageTooLarge means the message does not fit one packet, and nothing was sent.
	ErrMessageTooLarge = errors.New("link send: the message does not fit one packet")
)

// UseForRadio makes the transport look only at what this app uses: announces, path requests, the
// opening and closing of links, and single messages on them with their proofs. Every other
// packet is dropped before any work is done for it or an answer is sent. An answer goes out
// once, not three times: whoever misses it asks again. Call it before Run.
func (t *Transport) UseForRadio() {
	t.mu.Lock()
	t.forRadio = true
	t.mu.Unlock()
}

func (t *Transport) isForRadio() bool {
	t.mu.RLock()
	defer t.mu.RUnlock()
	return t.forRadio
}

// radioWants says whether a transport set up with UseForRadio looks at p.
func radioWants(p *Packet) bool {
	switch p.PacketType {
	case PacketAnnounce, PacketLinkRequest:
		return true
	case PacketData:
		if p.DestinationType == DestinationLink {
			switch p.Context {
			case ContextNone, ContextKeepalive, ContextLRRTT, ContextLinkClose:
				return true
			}
			return false
		}
		return p.DestinationType == DestinationPlain && isPathRequestDestHash(p.DestHash)
	case PacketProof:
		return p.DestinationType == DestinationLink && (p.Context == ContextLRProof || p.Context == ContextNone)
	}
	return false
}

// OpenLink opens a new link to a destination that announced itself, whatever links are open
// already. The request goes out again every `again` until its proof comes or ctx ends; a repeat
// is the same packet, so the other side answers it for the same link. A link that did not open
// is forgotten.
func (t *Transport) OpenLink(ctx context.Context, destHash []byte, again time.Duration) (*Link, error) {
	known := t.Recall(destHash)
	if known == nil {
		return nil, ErrLinkPeerUnknown
	}
	cost := defaultLinkCost()
	if known.LinkCost != nil {
		cost = *known.LinkCost
	}
	link, request, err := t.linkManager.StartLinkAsInitiatorStamped(ctx, destHash, nil, cost)
	if err != nil {
		return nil, err
	}
	t.UsePath(destHash)
	applyMultihopRouting(request, known.TransportID)
	link.mu.Lock()
	link.requestSentAt = time.Now()
	opened := link.activatedCh
	link.mu.Unlock()

	tick := time.NewTicker(again)
	defer tick.Stop()
	for {
		if err := t.Broadcast(request); err != nil {
			t.linkManager.CloseLink(link.ID)
			return nil, fmt.Errorf("%w: %v", ErrLinkSendFailed, err)
		}
		select {
		case <-opened:
			return link, nil
		case <-ctx.Done():
			t.linkManager.CloseLink(link.ID)
			return nil, ErrLinkHandshakeTimeout
		case <-tick.C:
		}
	}
}

// SendOnLink sends one message on an open link, from either side of it, and waits for the other
// side's signed proof of that very packet. The packet goes out again every `again` until the
// proof comes, ctx ends or the link closes. The other side gets each copy, so messages need a
// number of their own to tell copies apart.
//
// With ErrLinkNotOpen and ErrMessageTooLarge nothing was sent. After any other error the message
// may have left, and may have arrived.
func (t *Transport) SendOnLink(ctx context.Context, link *Link, message []byte, again time.Duration) error {
	if len(message) > LinkMDU {
		return ErrMessageTooLarge
	}
	link.mu.Lock()
	open := link.State == LinkActive
	signing := append([]byte(nil), link.Signing...)
	encryption := append([]byte(nil), link.Encryption...)
	linkID := append([]byte(nil), link.ID...)
	link.mu.Unlock()
	if !open || t.linkManager.Get(linkID) != link || ctx.Err() != nil {
		return ErrLinkNotOpen
	}
	packet, err := BuildLinkDataPacket(linkID, signing, encryption, message)
	if err != nil {
		return fmt.Errorf("%w: %v", ErrLinkSendFailed, err)
	}
	hashable, err := packet.HashablePart()
	if err != nil {
		return fmt.Errorf("%w: %v", ErrLinkSendFailed, err)
	}
	digest := sha256SumLen32(hashable)
	key := hex.EncodeToString(digest[:])
	proven := link.registerProofWaiter(key)
	defer link.clearProofWaiter(key)

	tick := time.NewTicker(again)
	defer tick.Stop()
	for {
		if err := t.Broadcast(packet); err != nil {
			return fmt.Errorf("%w: %v", ErrLinkSendFailed, err)
		}
		select {
		case err := <-proven:
			return err
		case <-ctx.Done():
			return ErrLinkProofTimeout
		case <-tick.C:
			if t.linkManager.Get(linkID) != link {
				return ErrLinkProofTimeout
			}
		}
	}
}
