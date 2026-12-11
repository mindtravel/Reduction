package main

import (
	"context"
	"sync"
	"time"
)

// A JOIN reply is cached only so a phone may retry the same redeem request after
// a lost response. It holds sealed bytes, never the pairing key or credential.
const joinReplyLifetime = 5 * time.Minute

type joinEntry struct {
	expires int64
	reply   []byte
}

type pairingRegistry struct {
	library string
	mu      sync.Mutex
	joins   map[string]joinEntry
}

func newPairingRegistry(library string) *pairingRegistry {
	return &pairingRegistry{library: library, joins: make(map[string]joinEntry)}
}

func (p *pairingRegistry) redeem(ctx context.Context, packet []byte, desktop *desktopRelay, now time.Time) ([]byte, int) {
	key := digestHex(packet)
	p.mu.Lock()
	defer p.mu.Unlock()
	p.prune(now)
	if entry, ok := p.joins[key]; ok && entry.expires > now.Unix() {
		return entry.reply, 200
	}
	reply, status := desktop.join(ctx, packet)
	if status != 200 {
		return nil, status
	}
	p.joins[key] = joinEntry{expires: now.Add(joinReplyLifetime).Unix(), reply: reply}
	return reply, 200
}

func (p *pairingRegistry) prune(now time.Time) {
	for key, entry := range p.joins {
		if entry.expires <= now.Unix() {
			delete(p.joins, key)
		}
	}
}
