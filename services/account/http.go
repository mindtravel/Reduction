package main

import (
	"encoding/json"
	"errors"
	"io"
	"mime"
	"net"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"

	bolt "go.etcd.io/bbolt"
)

const (
	prefix         = "/Reduction/account"
	cookieName     = "__Secure-reduction_account"
	webLifetime    = 12 * time.Hour
	deviceLifetime = 30 * 24 * time.Hour
	grantLifetime  = 5 * time.Minute
	pollInterval   = 3
)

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

type accountService struct {
	db          *store
	origin      string
	trustProxy  bool
	cost        passwordCost
	now         func() time.Time
	dummy       passwordRecord
	kdf         chan struct{}
	rates       rateLimiter
	sync        http.Handler
	pairing     *pairingRegistry
	joinDesktop desktopJoin
}

func newAccountService(db *store, origin string, trustProxy bool, cost passwordCost, now func() time.Time) (*accountService, error) {
	dummy, err := cost.hashPassword("dummy account verification")
	if err != nil {
		return nil, err
	}
	return &accountService{
		db: db, origin: origin, trustProxy: trustProxy, cost: cost, now: now, dummy: dummy, kdf: make(chan struct{}, 2),
	}, nil
}

func (s *accountService) handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET "+prefix+"/{$}", s.webPage("index.html"))
	mux.HandleFunc("GET "+prefix+"/activate", s.webPage("activate.html"))
	mux.HandleFunc("GET "+prefix+"/device", s.webPage("device.html"))
	mux.HandleFunc("GET "+prefix+"/account.js", s.webAsset("account.js", "text/javascript; charset=utf-8"))
	mux.HandleFunc("GET "+prefix+"/account.css", s.webAsset("account.css", "text/css; charset=utf-8"))
	mux.HandleFunc("GET "+prefix+"/healthz", func(w http.ResponseWriter, _ *http.Request) {
		if err := s.db.read(func(tx *bolt.Tx) error {
			if bucket(tx, bucketAccounts) == nil {
				return errors.New("account database unavailable")
			}
			return nil
		}); err != nil {
			problem(w, http.StatusServiceUnavailable, "service_busy")
			return
		}
		sendJSON(w, http.StatusOK, map[string]string{"status": "ok"})
	})
	mux.HandleFunc("POST "+prefix+"/api/login", s.login)
	mux.HandleFunc("POST "+prefix+"/api/activate", s.activate)
	mux.HandleFunc("GET "+prefix+"/api/session", s.currentSession)
	mux.HandleFunc("POST "+prefix+"/api/logout", s.logout)
	mux.HandleFunc("POST "+prefix+"/api/device/start", s.deviceStart)
	mux.HandleFunc("POST "+prefix+"/api/device/token", s.deviceToken)
	mux.HandleFunc("POST "+prefix+"/api/device/approve", s.deviceApprove)
	mux.HandleFunc("GET "+prefix+"/api/pair/info", s.pairInfo)
	mux.HandleFunc("POST "+prefix+"/api/pair/redeem", s.pairRedeem)
	s.registerSync(mux)

	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if !strings.HasPrefix(r.URL.Path, prefix+"/api/sync/") {
			deadlines := http.NewResponseController(w)
			_ = deadlines.SetReadDeadline(time.Now().Add(10 * time.Second))
			_ = deadlines.SetWriteDeadline(time.Now().Add(15 * time.Second))
		}
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("Referrer-Policy", "no-referrer")
		w.Header().Set("X-Content-Type-Options", "nosniff")
		w.Header().Set("X-Frame-Options", "DENY")
		w.Header().Set("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; form-action 'self'; base-uri 'none'; frame-ancestors 'none'")
		if r.URL.Path == prefix {
			w.Header().Set("Location", prefix+"/")
			w.WriteHeader(http.StatusPermanentRedirect)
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

func (s *accountService) browserOrigin(w http.ResponseWriter, r *http.Request) bool {
	if r.Header.Get("Origin") != s.origin {
		problem(w, http.StatusForbidden, "invalid_origin")
		return false
	}
	return true
}

func (s *accountService) clientOrigin(w http.ResponseWriter, r *http.Request) bool {
	return r.Header.Get("Origin") == "" || s.browserOrigin(w, r)
}

func (s *accountService) ipKey(r *http.Request) string {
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

func (s *accountService) ipRule(r *http.Request, operation string, limit int, period time.Duration) rateRule {
	return rateRule{operation + ":ip:" + s.ipKey(r), limit, period}
}

func limited(w http.ResponseWriter, delay int, code string) {
	w.Header().Set("Retry-After", strconv.Itoa(delay))
	problem(w, http.StatusTooManyRequests, code)
}

func (s *accountService) acquireKDF(w http.ResponseWriter) bool {
	select {
	case s.kdf <- struct{}{}:
		return true
	default:
		limited(w, 2, "try_later")
		return false
	}
}

func webCookie(token string, expires time.Time, age int) *http.Cookie {
	return &http.Cookie{Name: cookieName, Value: token, Path: prefix + "/", MaxAge: age, Expires: expires.UTC(),
		HttpOnly: true, Secure: true, SameSite: http.SameSiteStrictMode}
}

func (s *accountService) pairInfo(w http.ResponseWriter, r *http.Request) {
	if !s.clientOrigin(w, r) {
		return
	}
	if s.pairing == nil {
		problem(w, http.StatusServiceUnavailable, "pairing_unavailable")
		return
	}
	now := s.now()
	if !s.rates.allow(now, s.ipRule(r, "pair-info", 60, 10*time.Minute), rateRule{"pair-info:all", 600, time.Minute}) {
		limited(w, 60, "try_later")
		return
	}
	sendJSON(w, http.StatusOK, map[string]string{"library": s.pairing.library})
}

func (s *accountService) pairRedeem(w http.ResponseWriter, r *http.Request) {
	if !s.clientOrigin(w, r) {
		return
	}
	if s.pairing == nil {
		problem(w, http.StatusServiceUnavailable, "pairing_unavailable")
		return
	}
	var input struct {
		Packet json.RawMessage `json:"packet"`
	}
	if !parseJSON(w, r, &input) {
		return
	}
	if len(input.Packet) == 0 || len(input.Packet) > 4096 {
		problem(w, http.StatusBadRequest, "invalid_pairing_packet")
		return
	}
	now := s.now()
	if !s.rates.allow(now, s.ipRule(r, "pair-redeem", 20, 10*time.Minute), rateRule{"pair-redeem:all", 200, time.Minute}) {
		limited(w, 60, "try_later")
		return
	}
	token, reply, err := s.pairing.redeem(r.Context(), input.Packet, now, s.joinDesktop)
	if err != nil {
		if errors.Is(err, errPairingUnavailable) {
			problem(w, http.StatusServiceUnavailable, "desktop_unavailable")
		} else {
			problem(w, http.StatusBadRequest, "invalid_pairing_code")
		}
		return
	}
	sendJSON(w, http.StatusOK, map[string]any{
		"token": token, "token_type": "Bearer", "expires_in": int(pairingTokenLifetime.Seconds()),
		"library": s.pairing.library, "reply": reply,
	})
}

func authToken(r *http.Request) (token, kind string) {
	if header := r.Header.Get("Authorization"); header != "" {
		scheme, value, found := strings.Cut(header, " ")
		if found && strings.EqualFold(scheme, "Bearer") && validToken(value) {
			return value, "device"
		}
		return "", "device"
	}
	if cookie, err := r.Cookie(cookieName); err == nil && validToken(cookie.Value) {
		return cookie.Value, "web"
	}
	return "", "web"
}

type accountReply struct {
	Account accountPublic `json:"account"`
}

func (s *accountService) login(w http.ResponseWriter, r *http.Request) {
	if !s.browserOrigin(w, r) {
		return
	}
	var input struct {
		Username string `json:"username"`
		Password string `json:"password"`
	}
	if !parseJSON(w, r, &input) {
		return
	}
	now := s.now()
	ip := s.ipRule(r, "login", 30, 10*time.Minute)
	if !s.rates.allow(now, ip) {
		limited(w, 600, "try_later")
		return
	}
	username, ok := normalizeUsername(input.Username)
	if !ok || !passwordInputOK(input.Password) {
		problem(w, http.StatusUnauthorized, "invalid_credentials")
		return
	}
	if !s.rates.allow(now, rateRule{"login:user:" + digest(username), 8, 10 * time.Minute}) {
		limited(w, 600, "try_later")
		return
	}
	record, exists, err := s.db.account(username)
	if err != nil {
		problem(w, http.StatusServiceUnavailable, "service_busy")
		return
	}
	verifier := s.dummy
	if exists {
		verifier = record.Password
	}
	if !s.acquireKDF(w) {
		return
	}
	match := verifier.matches(input.Password)
	<-s.kdf
	if !match || !exists {
		problem(w, http.StatusUnauthorized, "invalid_credentials")
		return
	}

	token, err := secret(32)
	if err != nil {
		problem(w, http.StatusServiceUnavailable, "service_busy")
		return
	}
	expires := now.Add(webLifetime)
	previous := ""
	if cookie, err := r.Cookie(cookieName); err == nil && validToken(cookie.Value) {
		previous = cookie.Value
	}
	if err := s.db.issueSession(token, session{Account: record.Account, Kind: "web", Expires: expires.Unix()}, previous); err != nil {
		problem(w, http.StatusServiceUnavailable, "service_busy")
		return
	}
	http.SetCookie(w, webCookie(token, expires, int(webLifetime.Seconds())))
	sendJSON(w, http.StatusOK, accountReply{record.Account})
}

func (s *accountService) activate(w http.ResponseWriter, r *http.Request) {
	if !s.browserOrigin(w, r) {
		return
	}
	var input struct {
		Ticket   string `json:"ticket"`
		Password string `json:"password"`
		Confirm  string `json:"confirm"`
	}
	if !parseJSON(w, r, &input) {
		return
	}
	now := s.now()
	if !s.rates.allow(now, s.ipRule(r, "activate", 15, 15*time.Minute)) {
		limited(w, 900, "try_later")
		return
	}
	if !validToken(input.Ticket) {
		problem(w, http.StatusBadRequest, "invalid_enrollment")
		return
	}
	deal, err := s.db.pendingEnrollment(input.Ticket, now.Unix())
	if errors.Is(err, errInvalidGrant) {
		problem(w, http.StatusBadRequest, "invalid_enrollment")
		return
	}
	if err != nil {
		problem(w, http.StatusServiceUnavailable, "service_busy")
		return
	}
	if input.Password != input.Confirm {
		problem(w, http.StatusBadRequest, "password_mismatch")
		return
	}
	if checkPassword(deal.Username, input.Password) != nil {
		problem(w, http.StatusBadRequest, "weak_password")
		return
	}
	if !s.acquireKDF(w) {
		return
	}
	password, err := s.cost.hashPassword(input.Password)
	<-s.kdf
	if err != nil {
		problem(w, http.StatusServiceUnavailable, "service_busy")
		return
	}
	id, err := secret(16)
	if err != nil {
		problem(w, http.StatusServiceUnavailable, "service_busy")
		return
	}
	account := accountPublic{ID: "acc_" + id, Username: deal.Username}
	err = s.db.activate(input.Ticket, accountRecord{Account: account, Password: password}, s.now().Unix())
	if errors.Is(err, errInvalidGrant) {
		problem(w, http.StatusBadRequest, "invalid_enrollment")
		return
	}
	if err != nil {
		problem(w, http.StatusServiceUnavailable, "service_busy")
		return
	}
	sendJSON(w, http.StatusCreated, accountReply{account})
}

func (s *accountService) currentSession(w http.ResponseWriter, r *http.Request) {
	if !s.clientOrigin(w, r) {
		return
	}
	token, kind := authToken(r)
	if token == "" {
		problem(w, http.StatusUnauthorized, "not_authenticated")
		return
	}
	session, err := s.db.session(token, kind, s.now().Unix())
	if errors.Is(err, errUnauthenticated) {
		problem(w, http.StatusUnauthorized, "not_authenticated")
		return
	}
	if err != nil {
		problem(w, http.StatusServiceUnavailable, "service_busy")
		return
	}
	sendJSON(w, http.StatusOK, accountReply{session.Account})
}

func (s *accountService) logout(w http.ResponseWriter, r *http.Request) {
	token, kind := authToken(r)
	if (kind == "web" && !s.browserOrigin(w, r)) || (kind == "device" && !s.clientOrigin(w, r)) {
		return
	}
	if token == "" {
		if kind == "device" {
			problem(w, http.StatusUnauthorized, "not_authenticated")
			return
		}
	} else if err := s.db.revokeSession(token, kind); err != nil {
		problem(w, http.StatusServiceUnavailable, "service_busy")
		return
	}
	if kind == "web" {
		http.SetCookie(w, webCookie("", time.Unix(1, 0), -1))
	}
	w.WriteHeader(http.StatusNoContent)
}

func (s *accountService) deviceStart(w http.ResponseWriter, r *http.Request) {
	if !s.clientOrigin(w, r) {
		return
	}
	var input struct {
		Client string `json:"client"`
	}
	if !parseJSON(w, r, &input) {
		return
	}
	if input.Client != "android" && input.Client != "desktop" {
		problem(w, http.StatusBadRequest, "invalid_request")
		return
	}
	now := s.now()
	if !s.rates.allow(now, s.ipRule(r, "device-start", 20, 10*time.Minute), rateRule{"device-start:all", 100, time.Minute}) {
		limited(w, 60, "try_later")
		return
	}
	token, err := secret(32)
	if err != nil {
		problem(w, http.StatusServiceUnavailable, "service_busy")
		return
	}
	code, err := newUserCode()
	if err != nil {
		problem(w, http.StatusServiceUnavailable, "service_busy")
		return
	}
	grant := deviceGrant{CodeHash: digest(code), Client: input.Client, Expires: now.Add(grantLifetime).Unix()}
	if err := s.db.startGrant(token, code, grant); err != nil {
		if errors.Is(err, errCapacity) {
			limited(w, 60, "try_later")
		} else {
			problem(w, http.StatusServiceUnavailable, "service_busy")
		}
		return
	}
	url := s.origin + prefix + "/device"
	sendJSON(w, http.StatusOK, map[string]any{
		"device_code": token, "user_code": code, "verification_uri": url, "verification_uri_complete": url + "#" + code,
		"expires_in": int(grantLifetime.Seconds()), "interval": pollInterval,
	})
}

func (s *accountService) deviceApprove(w http.ResponseWriter, r *http.Request) {
	if !s.browserOrigin(w, r) {
		return
	}
	var input struct {
		UserCode string `json:"user_code"`
	}
	if !parseJSON(w, r, &input) {
		return
	}
	token, kind := authToken(r)
	if token == "" || kind != "web" {
		problem(w, http.StatusUnauthorized, "not_authenticated")
		return
	}
	now := s.now()
	if !s.rates.allow(now, s.ipRule(r, "device-approve", 25, 10*time.Minute)) {
		limited(w, 600, "try_later")
		return
	}
	code, ok := normalizeUserCode(input.UserCode)
	if !ok {
		problem(w, http.StatusBadRequest, "invalid_grant")
		return
	}
	if err := s.db.approveGrant(code, token, now.Unix()); err != nil {
		switch {
		case errors.Is(err, errInvalidGrant):
			problem(w, http.StatusBadRequest, "invalid_grant")
		case errors.Is(err, errUnauthenticated):
			problem(w, http.StatusUnauthorized, "not_authenticated")
		default:
			problem(w, http.StatusServiceUnavailable, "service_busy")
		}
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func (s *accountService) deviceToken(w http.ResponseWriter, r *http.Request) {
	if !s.clientOrigin(w, r) {
		return
	}
	var input struct {
		DeviceCode string `json:"device_code"`
	}
	if !parseJSON(w, r, &input) {
		return
	}
	now := s.now()
	if !s.rates.allow(now, s.ipRule(r, "device-token", 180, time.Minute)) {
		limited(w, pollInterval, "slow_down")
		return
	}
	if !validToken(input.DeviceCode) {
		problem(w, http.StatusBadRequest, "invalid_grant")
		return
	}
	reply, err := s.db.pollGrant(input.DeviceCode, now.Unix(), pollInterval, now.Add(deviceLifetime).Unix())
	switch {
	case errors.Is(err, errInvalidGrant):
		problem(w, http.StatusBadRequest, "invalid_grant")
	case err != nil:
		problem(w, http.StatusServiceUnavailable, "service_busy")
	case reply.Wait > 0:
		limited(w, reply.Wait, "slow_down")
	case reply.Pending:
		problem(w, http.StatusAccepted, "authorization_pending")
	default:
		sendJSON(w, http.StatusOK, map[string]any{
			"access_token": reply.Token, "token_type": "Bearer", "expires_in": int(deviceLifetime.Seconds()), "account": reply.Account,
		})
	}
}
