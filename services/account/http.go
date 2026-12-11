package main

import (
	"encoding/json"
	"errors"
	"io"
	"mime"
	"net"
	"net/http"
	"strconv"
	"sync"
	"time"

	bolt "go.etcd.io/bbolt"
)

const prefix = "/Reduction/account"

type rateCounter struct {
	count int
	until time.Time
}

type rateLimiter struct {
	mu      sync.Mutex
	entries map[string]rateCounter
	sweep   time.Time
}

type rateRule struct {
	key    string
	limit  int
	period time.Duration
}

func (l *rateLimiter) allow(now time.Time, rules ...rateRule) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	if l.entries == nil {
		l.entries = make(map[string]rateCounter)
	}
	if now.After(l.sweep) {
		for key, value := range l.entries {
			if !value.until.After(now) {
				delete(l.entries, key)
			}
		}
		l.sweep = now.Add(time.Minute)
	}
	missing := 0
	for _, rule := range rules {
		entry, exists := l.entries[rule.key]
		if entry.until.After(now) && entry.count >= rule.limit {
			return false
		}
		if !exists {
			missing++
		}
	}
	if len(l.entries)+missing > 8192 {
		return false
	}
	for _, rule := range rules {
		entry := l.entries[rule.key]
		if !entry.until.After(now) {
			entry = rateCounter{until: now.Add(rule.period)}
		}
		entry.count++
		l.entries[rule.key] = entry
	}
	return true
}

type relayService struct {
	db         *store
	trustProxy bool
	now        func() time.Time
	rates      rateLimiter
	desktop    *desktopRelay
	pairing    *pairingRegistry
}

func newRelayService(db *store, trustProxy bool, now func() time.Time) *relayService {
	return &relayService{db: db, trustProxy: trustProxy, now: now}
}

func (s *relayService) handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET "+prefix+"/healthz", s.healthz)
	mux.HandleFunc("GET "+prefix+"/api/pair/info", s.pairInfo)
	mux.HandleFunc("POST "+prefix+"/api/pair/redeem", s.pairRedeem)
	mux.HandleFunc("POST "+prefix+"/api/relay/allow", s.allow)
	mux.HandleFunc("POST "+prefix+"/api/relay/revoke", s.revoke)
	mux.HandleFunc("GET "+prefix+"/api/sync/health", s.sync)
	mux.HandleFunc("POST "+prefix+"/api/sync/exchange", s.sync)
	mux.HandleFunc("POST "+prefix+"/api/sync/parts", s.sync)
	mux.HandleFunc("POST "+prefix+"/api/sync/control", s.sync)
	mux.HandleFunc("GET "+prefix+"/api/update/manifest", s.manifest)
	mux.HandleFunc("GET "+prefix+"/api/update/file", s.updateFile)

	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("X-Content-Type-Options", "nosniff")
		if r.Header.Get(protocolHeader) != protocolVersion {
			problem(w, http.StatusUpgradeRequired, "upgrade_required")
			return
		}
		mux.ServeHTTP(w, r)
	})
}

func sendJSON(w http.ResponseWriter, status int, data any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(data)
}

func problem(w http.ResponseWriter, status int, code string) {
	sendJSON(w, status, map[string]string{"error": code})
}

func parseJSON(w http.ResponseWriter, r *http.Request, output any) bool {
	media, _, err := mime.ParseMediaType(r.Header.Get("Content-Type"))
	if err != nil || media != "application/json" {
		problem(w, http.StatusUnsupportedMediaType, "invalid_content_type")
		return false
	}
	decoder := json.NewDecoder(http.MaxBytesReader(w, r.Body, 8192))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(output); err != nil {
		problem(w, http.StatusBadRequest, "invalid_request")
		return false
	}
	var extra any
	if decoder.Decode(&extra) != io.EOF {
		problem(w, http.StatusBadRequest, "invalid_request")
		return false
	}
	return true
}

func (s *relayService) ipKey(r *http.Request) string {
	if s.trustProxy {
		if proxyIP := net.ParseIP(r.Header.Get("X-Real-IP")); proxyIP != nil {
			return proxyIP.String()
		}
	}
	host, _, _ := net.SplitHostPort(r.RemoteAddr)
	if ip := net.ParseIP(host); ip != nil {
		return ip.String()
	}
	return "local"
}

func (s *relayService) ipRule(r *http.Request, operation string, limit int, period time.Duration) rateRule {
	return rateRule{operation + ":ip:" + s.ipKey(r), limit, period}
}

func limited(w http.ResponseWriter, delay int, code string) {
	w.Header().Set("Retry-After", strconv.Itoa(delay))
	problem(w, http.StatusTooManyRequests, code)
}

func (s *relayService) healthz(w http.ResponseWriter, r *http.Request) {
	if err := s.db.read(func(tx *bolt.Tx) error {
		if tx.Bucket([]byte(bucketPhones)) == nil {
			return errors.New("relay database unavailable")
		}
		return nil
	}); err != nil {
		problem(w, http.StatusServiceUnavailable, "service_busy")
		return
	}
	sendJSON(w, http.StatusOK, map[string]string{"status": "ok"})
}

func (s *relayService) pairInfo(w http.ResponseWriter, r *http.Request) {
	if s.desktop == nil {
		problem(w, http.StatusServiceUnavailable, "computer_offline")
		return
	}
	now := s.now()
	if !s.rates.allow(now, s.ipRule(r, "pair-info", 60, 10*time.Minute), rateRule{"pair-info:all", 600, time.Minute}) {
		limited(w, 60, "try_later")
		return
	}
	sendJSON(w, http.StatusOK, map[string]any{"library": s.desktop.library, "online": s.desktop.online()})
}

func (s *relayService) pairRedeem(w http.ResponseWriter, r *http.Request) {
	if s.desktop == nil {
		problem(w, http.StatusServiceUnavailable, "computer_offline")
		return
	}
	var input struct {
		Join string `json:"join"`
	}
	if !parseJSON(w, r, &input) {
		return
	}
	now := s.now()
	if !s.rates.allow(now, s.ipRule(r, "pair-redeem", 20, 10*time.Minute), rateRule{"pair-redeem:all", 200, time.Minute}) {
		limited(w, 60, "try_later")
		return
	}
	packet, ok := decodeJoin(input.Join)
	if !ok {
		problem(w, http.StatusBadRequest, "invalid_pairing_code")
		return
	}
	reply, status := s.pairing.redeem(r.Context(), packet, s.desktop, now)
	if status != http.StatusOK {
		if status == http.StatusServiceUnavailable || status == http.StatusBadGateway {
			problem(w, http.StatusServiceUnavailable, "computer_offline")
		} else {
			problem(w, status, "invalid_pairing_code")
		}
		return
	}
	if !json.Valid(reply) {
		problem(w, http.StatusBadGateway, "invalid_pairing_reply")
		return
	}
	sendJSON(w, http.StatusOK, map[string]json.RawMessage{"reply": reply})
}
