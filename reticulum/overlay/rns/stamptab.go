package rns

import (
	"crypto/sha256"
	"encoding/hex"
	"math/big"
	"strconv"
	"strings"
)

// stampTab holds floor(2^33 * 2^(f/256)) for f = 0..255 (SPEC 5.7.2), worked out here with whole
// numbers. A floating point result can be one off, which would take or refuse stamps other
// nodes judge the other way.
var stampTab = computeStampTab()

// computeStampTab takes the 256th root of 2^(33*256+f) as eight square roots in a row. The floor
// of a root of a floor is the floor of the root, so rounding down at each step loses nothing.
func computeStampTab() (tab [stampCostFP]uint64) {
	for f := range tab {
		x := new(big.Int).Lsh(big.NewInt(1), uint(stampMantissaBits*stampCostFP+f))
		for i := 0; i < stampCostFPBits; i++ {
			x.Sqrt(x)
		}
		tab[f] = x.Uint64()
	}
	return tab
}

// StampTabOK reports whether the computed table is the one every other node uses, by its digest.
func StampTabOK() bool { return stampTabMatches(stampTab) }

func stampTabMatches(tab [stampCostFP]uint64) bool {
	values := make([]string, len(tab))
	for i, v := range tab {
		values[i] = strconv.FormatUint(v, 10)
	}
	digest := sha256.Sum256([]byte(strings.Join(values, ",")))
	return hex.EncodeToString(digest[:]) == stampTabDigest
}
