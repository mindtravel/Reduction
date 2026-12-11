package main

import (
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"regexp"
)

const (
	protocolHeader  = "X-Reduction-Relay"
	protocolVersion = "reduction-relay-v2"
)

var lowercaseHex64 = regexp.MustCompile(`^[0-9a-f]{64}$`)

func digestHex(raw []byte) string {
	sum := sha256.Sum256(raw)
	return hex.EncodeToString(sum[:])
}

// credentialDigest reads the 32-byte credential carried as lowercase hex and
// returns SHA-256(credential). The credential itself is never stored.
func credentialDigest(credentialHex string) (string, bool) {
	if !lowercaseHex64.MatchString(credentialHex) {
		return "", false
	}
	raw, err := hex.DecodeString(credentialHex)
	if err != nil || len(raw) != 32 {
		return "", false
	}
	return digestHex(raw), true
}

func constantStringEqual(a, b string) bool {
	return subtle.ConstantTimeCompare([]byte(a), []byte(b)) == 1
}
