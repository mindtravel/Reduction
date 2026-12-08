package main

import (
	"encoding/hex"
	"strings"
	"sync"
	"time"

	bolt "go.etcd.io/bbolt"
)

const (
	pairingCodeLifetime  = 5 * time.Minute
	pairingTokenLifetime = 30 * 24 * time.Hour
)

type pairingCode struct {
	expires int64
	token   string
}

// Pairing is deliberately not an account grant. The desktop displays a short-lived invitation
// code; redeeming it once yields a relay token bound to that desktop library. No browser or
// account session participates.
type pairingRegistry struct {
	library string
	db      *store
	mu      sync.Mutex
	codes   map[string]*pairingCode
}

func newPairingRegistry(db *store, library string) *pairingRegistry {
	return &pairingRegistry{library: library, db: db, codes: make(map[string]*pairingCode)}
}

func validPairingCode(code string) bool {
	if len(code) != 32 || strings.ToLower(code) != code {
		return false
	}
	_, err := hex.DecodeString(code)
	return err == nil
}

func (p *pairingRegistry) redeem(code string, now time.Time) (string, error) {
	if !validPairingCode(code) {
		return "", errInvalidGrant
	}
	key := digest(code)
	p.mu.Lock()
	defer p.mu.Unlock()
	entry := p.codes[key]
	if entry == nil {
		entry = &pairingCode{expires: now.Add(pairingCodeLifetime).Unix()}
		p.codes[key] = entry
	}
	if entry.expires <= now.Unix() {
		delete(p.codes, key)
		return "", errInvalidGrant
	}
	if entry.token != "" {
		return entry.token, nil
	}
	token, err := secret(32)
	if err != nil {
		return "", err
	}
	if err := p.db.issuePairing(token, p.library, now.Add(pairingTokenLifetime).Unix()); err != nil {
		return "", err
	}
	entry.token = token
	return token, nil
}

func (p *pairingRegistry) valid(token string, now time.Time) bool {
	return p.db.pairing(token, p.library, now.Unix()) == nil
}

type pairingRecord struct {
	Library string
	Expires int64
}

func (s *store) issuePairing(token, library string, expires int64) error {
	return s.write(func(tx *bolt.Tx) error {
		return put(tx, bucketPairingTokens, digest(token), pairingRecord{Library: library, Expires: expires})
	})
}

func (s *store) pairing(token, library string, now int64) error {
	var row pairingRecord
	err := s.read(func(tx *bolt.Tx) error {
		var exists bool
		var err error
		row, exists, err = get[pairingRecord](tx, bucketPairingTokens, digest(token))
		if err != nil {
			return err
		}
		if !exists || row.Expires <= now || row.Library != library {
			return errUnauthenticated
		}
		return nil
	})
	return err
}
