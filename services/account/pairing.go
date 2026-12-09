package main

import (
	"context"
	"encoding/json"
	"errors"
	"sync"
	"time"

	bolt "go.etcd.io/bbolt"
)

const (
	pairingCodeLifetime  = 5 * time.Minute
	pairingTokenLifetime = 30 * 24 * time.Hour
)

var errPairingUnavailable = errors.New("pairing unavailable")

type pairingJoin struct {
	expires int64
	token   string
	reply   json.RawMessage
}

// Pairing is deliberately not an account grant. The desktop displays a short-lived invitation
// code; the sealed JOIN packet is relayed to that desktop, and only its success yields a relay
// token bound to the desktop library. No browser or account session participates.
type pairingRegistry struct {
	library string
	db      *store
	mu      sync.Mutex
	joins   map[string]pairingJoin
}

func newPairingRegistry(db *store, library string) *pairingRegistry {
	return &pairingRegistry{library: library, db: db, joins: make(map[string]pairingJoin)}
}

// redeem forwards an opaque sealed JOIN packet to the configured desktop. The desktop alone
// validates the invitation code. A lost response is retryable with the same packet.
func (p *pairingRegistry) redeem(ctx context.Context, packet []byte, now time.Time, forward desktopJoin) (string, json.RawMessage, error) {
	if len(packet) == 0 || len(packet) > 4096 || !syncEnvelope(packet, "personal-invitation-v1") {
		return "", nil, errInvalidGrant
	}
	if forward == nil {
		return "", nil, errPairingUnavailable
	}
	key := digest(string(packet))
	p.mu.Lock()
	defer p.mu.Unlock()
	p.prune(now)
	if entry, ok := p.joins[key]; ok && entry.expires > now.Unix() {
		return entry.token, entry.reply, nil
	}
	reply, status := forward(ctx, packet)
	if status != 200 {
		if status == 400 || status == 401 || status == 403 {
			return "", nil, errInvalidGrant
		}
		return "", nil, errPairingUnavailable
	}
	if len(reply) > 4096 || !syncEnvelope(reply, "personal-invitation-v1") {
		return "", nil, errInvalidGrant
	}
	token, err := secret(32)
	if err != nil {
		return "", nil, err
	}
	if err := p.db.issuePairing(token, p.library, now.Add(pairingTokenLifetime).Unix()); err != nil {
		return "", nil, err
	}
	p.joins[key] = pairingJoin{expires: now.Add(pairingCodeLifetime).Unix(), token: token, reply: append(json.RawMessage(nil), reply...)}
	return token, reply, nil
}

func (p *pairingRegistry) prune(now time.Time) {
	for key, entry := range p.joins {
		if entry.expires <= now.Unix() {
			delete(p.joins, key)
		}
	}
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
