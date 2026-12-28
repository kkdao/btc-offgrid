package rnslink

import (
	"encoding/binary"

	"github.com/thatSFguy/reticulum-go/rns"
)

// One message on a link is: kind (1 byte), number (4 bytes, big endian), then with kindSigned
// the sender's public key and its signature over the link id and that key, then the data.
//
// The number goes up with every message a side sends on a link. A repeat of a packet has the
// same number, so each message is taken once.
const (
	kindPlain  = 0x01
	kindSigned = 0x02

	numberEnd = 5
	keyEnd    = numberEnd + rns.PublicKeyLen
	signedEnd = keyEnd + rns.LinkIdentifySigLen

	// MaxMessage is the most bytes one message can hold.
	MaxMessage = rns.LinkMDU - signedEnd
)

type frame struct {
	number    uint32
	key       []byte // nil with kindPlain
	signature []byte
	data      []byte
}

func plainFrame(number uint32, data []byte) []byte {
	out := binary.BigEndian.AppendUint32([]byte{kindPlain}, number)
	return append(out, data...)
}

func signedFrame(number uint32, linkID []byte, id *rns.Identity, data []byte) []byte {
	key := id.PublicKey()
	out := binary.BigEndian.AppendUint32([]byte{kindSigned}, number)
	out = append(out, key...)
	out = append(out, id.Sign(append(append([]byte(nil), linkID...), key...))...)
	return append(out, data...)
}

func parseFrame(b []byte) (frame, bool) {
	if len(b) < numberEnd {
		return frame{}, false
	}
	f := frame{number: binary.BigEndian.Uint32(b[1:numberEnd])}
	switch b[0] {
	case kindPlain:
		f.data = b[numberEnd:]
	case kindSigned:
		if len(b) < signedEnd {
			return frame{}, false
		}
		f.key, f.signature, f.data = b[numberEnd:keyEnd], b[keyEnd:signedEnd], b[signedEnd:]
	default:
		return frame{}, false
	}
	return f, len(f.data) > 0 && len(f.data) <= MaxMessage
}
