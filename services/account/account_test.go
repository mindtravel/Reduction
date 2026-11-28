package main

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

const fixtureOrigin = "https://account.example.test"
const fixturePassword = "Coral winds draw 9 quiet maps!"
const secondPassword = "Morning moss fills 2 windows!"

type testAccount struct {
	t       *testing.T
	db      *store
	handler http.Handler
	now     time.Time
}

func newTestAccount(t *testing.T) *testAccount {
	t.Helper()
	db, err := openStore(filepath.Join(t.TempDir(), "account.db"))
	if err != nil {
		t.Fatal(err)
	}
	f := &testAccount{t: t, db: db, now: time.Now().UTC()}
	service, err := newAccountService(db, fixtureOrigin, false, passwordCost{8192, 1, 1}, func() time.Time { return f.now })
	if err != nil {
		t.Fatal(err)
	}
	f.handler = service.handler()
	return f
}

func (f *testAccount) ask(method, route, origin, token string, cookie *http.Cookie, input any) *httptest.ResponseRecorder {
	f.t.Helper()
	raw, err := json.Marshal(input)
	if err != nil {
		f.t.Fatal(err)
	}
	req := httptest.NewRequest(method, fixtureOrigin+prefix+route, bytes.NewReader(raw))
	if input != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if origin != "" {
		req.Header.Set("Origin", origin)
	}
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	if cookie != nil {
		req.AddCookie(cookie)
	}
	w := httptest.NewRecorder()
	f.handler.ServeHTTP(w, req)
	return w
}

func requireStatus(t *testing.T, r *httptest.ResponseRecorder, status int, pattern string) {
	t.Helper()
	if r.Code != status || (pattern != "" && !strings.Contains(r.Body.String(), pattern)) {
		t.Fatalf("status %d, body %q; want %d %s", r.Code, r.Body.String(), status, pattern)
	}
}

func parse[T any](t *testing.T, r *httptest.ResponseRecorder) T {
	t.Helper()
	var value T
	if err := json.Unmarshal(r.Body.Bytes(), &value); err != nil {
		t.Fatal(err)
	}
	return value
}

func (f *testAccount) enroll(username string) string {
	f.t.Helper()
	ticket, err := secret(32)
	if err != nil {
		f.t.Fatal(err)
	}
	if err = f.db.issueEnrollment(username, ticket, f.now.Add(time.Minute).Unix()); err != nil {
		f.t.Fatal(err)
	}
	return ticket
}

func (f *testAccount) activate(ticket, password, confirm string) *httptest.ResponseRecorder {
	return f.ask("POST", "/api/activate", fixtureOrigin, "", nil, map[string]string{
		"ticket": ticket, "password": password, "confirm": confirm,
	})
}

func (f *testAccount) login(username string, old *http.Cookie) (*http.Cookie, accountPublic) {
	f.t.Helper()
	r := f.ask("POST", "/api/login", fixtureOrigin, "", old, map[string]string{"username": username, "password": fixturePassword})
	requireStatus(f.t, r, 200, "")
	cookies := r.Result().Cookies()
	if len(cookies) != 1 {
		f.t.Fatal("missing login cookie")
	}
	c := cookies[0]
	if c.Name != cookieName || !c.Secure || !c.HttpOnly || c.SameSite != http.SameSiteStrictMode ||
		c.Path != prefix+"/" || c.Domain != "" || c.MaxAge != int(webLifetime.Seconds()) ||
		!validToken(c.Value) || strings.Contains(r.Body.String(), c.Value) {
		f.t.Fatal("unsafe cookie or leaked web token")
	}
	return c, parse[accountReply](f.t, r).Account
}

func TestEnrollmentAndPrivatePages(t *testing.T) {
	f := newTestAccount(t)
	requireStatus(t, f.ask("POST", "/api/register", fixtureOrigin, "", nil, map[string]string{}), 404, "")
	old := f.enroll("fixture.user")
	ticket := f.enroll("fixture.user")
	requireStatus(t, f.activate(old, fixturePassword, fixturePassword), 400, "invalid_enrollment")
	requireStatus(t, f.ask("POST", "/api/activate", "https://foreign.example", "", nil, nil), 403, "invalid_origin")
	requireStatus(t, f.activate(ticket, fixturePassword, secondPassword), 400, "password_mismatch")
	requireStatus(t, f.activate(ticket, "password12345678", "password12345678"), 400, "weak_password")
	requireStatus(t, f.activate(ticket, "fixture.user!2026", "fixture.user!2026"), 400, "weak_password")
	r := f.activate(ticket, fixturePassword, fixturePassword)
	requireStatus(t, r, 201, "")
	got := parse[accountReply](t, r).Account
	if got.Username != "fixture.user" || !strings.HasPrefix(got.ID, "acc_") {
		t.Fatal(got)
	}
	requireStatus(t, f.activate(ticket, secondPassword, secondPassword), 400, "invalid_enrollment")
	_, account := f.login(" FIXTURE.USER ", nil)
	if got != account {
		t.Fatal("account identity changed")
	}
	for _, path := range []string{"/", "/activate", "/device"} {
		r := f.ask("GET", path, "", "", nil, nil)
		requireStatus(t, r, 200, "account.js")
		if r.Header().Get("Cache-Control") != "no-store" || r.Header().Get("Referrer-Policy") != "no-referrer" ||
			!strings.Contains(r.Header().Get("Content-Security-Policy"), "frame-ancestors 'none'") {
			t.Fatal("missing browser safeguards")
		}
	}
	ticket = f.enroll("unused")
	f.now = f.now.Add(time.Minute)
	requireStatus(t, f.activate(ticket, fixturePassword, fixturePassword), 400, "invalid_enrollment")
}

func TestOnlineEnrollmentCLIAndConcurrentConsume(t *testing.T) {
	f := newTestAccount(t)
	var out bytes.Buffer
	if err := issue([]string{"--db", f.db.file, "--origin", fixtureOrigin, "--username", "online", "--ttl", "1h"}, &out); err != nil {
		t.Fatal(err)
	}
	link := strings.TrimSpace(out.String())
	before := fixtureOrigin + prefix + "/activate#"
	ticket, ok := strings.CutPrefix(link, before)
	if !ok || !validToken(ticket) || strings.Contains(link, "?") {
		t.Fatal("ticket URL must use a fragment")
	}
	codes := make(chan int, 2)
	var wg sync.WaitGroup
	for range 2 {
		wg.Go(func() { codes <- f.activate(ticket, fixturePassword, fixturePassword).Code })
	}
	wg.Wait()
	close(codes)
	count := map[int]int{}
	for status := range codes {
		count[status]++
	}
	if count[201] != 1 || count[400] != 1 {
		t.Fatal(count)
	}
	cookie, account := f.login("online", nil)
	reopened, err := openStore(f.db.file)
	if err != nil {
		t.Fatal(err)
	}
	record, ok, err := reopened.account("online")
	if err != nil || !ok || record.Account != account || !record.Password.matches(fixturePassword) {
		t.Fatal("account did not survive database reopen")
	}
	raw, err := os.ReadFile(f.db.file)
	if err != nil {
		t.Fatal(err)
	}
	for _, sensitive := range []string{ticket, fixturePassword, cookie.Value} {
		if bytes.Contains(raw, []byte(sensitive)) {
			t.Fatal("raw secret persisted")
		}
	}
}

type grantReply struct {
	DeviceCode string `json:"device_code"`
	UserCode   string `json:"user_code"`
	URI        string `json:"verification_uri"`
	Complete   string `json:"verification_uri_complete"`
	Expires    int    `json:"expires_in"`
	Interval   int    `json:"interval"`
}

type tokenReply struct {
	Token   string        `json:"access_token"`
	Type    string        `json:"token_type"`
	Expires int           `json:"expires_in"`
	Account accountPublic `json:"account"`
}

func (f *testAccount) start(client string) grantReply {
	f.t.Helper()
	r := f.ask("POST", "/api/device/start", "", "", nil, map[string]string{"client": client})
	requireStatus(f.t, r, 200, "")
	grant := parse[grantReply](f.t, r)
	if grant.URI != fixtureOrigin+prefix+"/device" || grant.Complete != grant.URI+"#"+grant.UserCode ||
		strings.Contains(grant.Complete, grant.DeviceCode) || !validToken(grant.DeviceCode) ||
		grant.Expires != 300 || grant.Interval != 3 {
		f.t.Fatal("invalid device flow start")
	}
	return grant
}

func (f *testAccount) poll(grant grantReply) *httptest.ResponseRecorder {
	return f.ask("POST", "/api/device/token", "", "", nil, map[string]string{"device_code": grant.DeviceCode})
}

func (f *testAccount) approve(grant grantReply, cookie *http.Cookie, origin string) *httptest.ResponseRecorder {
	return f.ask("POST", "/api/device/approve", origin, "", cookie, map[string]string{"user_code": grant.UserCode})
}

func TestDeviceFlowAndSessionIsolation(t *testing.T) {
	f := newTestAccount(t)
	requireStatus(t, f.activate(f.enroll("fixture"), fixturePassword, fixturePassword), 201, "")
	web, account := f.login("fixture", nil)
	otherWeb, _ := f.login("fixture", nil)
	replacement, _ := f.login("fixture", otherWeb)
	requireStatus(t, f.ask("GET", "/api/session", "", "", otherWeb, nil), 401, "")
	requireStatus(t, f.ask("GET", "/api/session", "", "", replacement, nil), 200, account.ID)
	requireStatus(t, f.ask("POST", "/api/logout", "", "", web, nil), 403, "invalid_origin")
	cross := f.ask("GET", "/api/session", "https://foreign.example", "", web, nil)
	requireStatus(t, cross, 403, "invalid_origin")
	if cross.Header().Get("Access-Control-Allow-Origin") != "" {
		t.Fatal("cross-origin response exposed")
	}

	firstGrant := f.start("android")
	requireStatus(t, f.poll(firstGrant), 202, "authorization_pending")
	throttle := f.poll(firstGrant)
	requireStatus(t, throttle, 429, "slow_down")
	if throttle.Header().Get("Retry-After") != "3" {
		t.Fatal("missing poll interval")
	}
	requireStatus(t, f.approve(firstGrant, nil, fixtureOrigin), 401, "not_authenticated")
	requireStatus(t, f.approve(firstGrant, web, "https://foreign.example"), 403, "invalid_origin")
	requireStatus(t, f.approve(firstGrant, web, fixtureOrigin), 204, "")
	f.now = f.now.Add(3 * time.Second)
	first := f.poll(firstGrant)
	requireStatus(t, first, 200, "")
	mobile := parse[tokenReply](t, first)
	if !validToken(mobile.Token) || mobile.Type != "Bearer" || mobile.Expires != int(deviceLifetime.Seconds()) || mobile.Account != account {
		t.Fatal("incorrect device token")
	}
	requireStatus(t, f.poll(firstGrant), 400, "invalid_grant")
	requireStatus(t, f.ask("GET", "/api/session", "", web.Value, nil, nil), 401, "")

	secondGrant := f.start("desktop")
	requireStatus(t, f.approve(secondGrant, web, fixtureOrigin), 204, "")
	second := f.poll(secondGrant)
	requireStatus(t, second, 200, "")
	desktop := parse[tokenReply](t, second)
	if desktop.Account != account || desktop.Token == mobile.Token {
		t.Fatal("unstable account or reused token")
	}
	requireStatus(t, f.ask("POST", "/api/logout", "", mobile.Token, nil, nil), 204, "")
	requireStatus(t, f.ask("GET", "/api/session", "", mobile.Token, nil, nil), 401, "")
	requireStatus(t, f.ask("GET", "/api/session", "", desktop.Token, nil, nil), 200, account.ID)
	requireStatus(t, f.ask("POST", "/api/logout", fixtureOrigin, "", web, nil), 204, "")
	requireStatus(t, f.ask("GET", "/api/session", "", "", web, nil), 401, "")
	requireStatus(t, f.ask("GET", "/api/session", "", desktop.Token, nil, nil), 200, account.ID)
	expired := f.start("android")
	f.now = f.now.Add(grantLifetime)
	requireStatus(t, f.poll(expired), 400, "invalid_grant")
	f.now = f.now.Add(deviceLifetime)
	requireStatus(t, f.ask("GET", "/api/session", "", desktop.Token, nil, nil), 401, "")
}

func TestProductionPasswordParametersAndLoginLimits(t *testing.T) {
	a, err := productionPasswordCost.hashPassword(fixturePassword)
	if err != nil {
		t.Fatal(err)
	}
	b, err := productionPasswordCost.hashPassword(fixturePassword)
	if err != nil {
		t.Fatal(err)
	}
	if a.KDF != "argon2id" || a.Memory != 65536 || a.Passes != 3 || bytes.Equal(a.Salt, b.Salt) || bytes.Equal(a.Hash, b.Hash) ||
		!a.matches(fixturePassword) || a.matches(secondPassword) {
		t.Fatal("incorrect KDF settings")
	}
	f := newTestAccount(t)
	hit := func(name string) *httptest.ResponseRecorder {
		return f.ask("POST", "/api/login", fixtureOrigin, "", nil, map[string]string{"username": name, "password": fixturePassword})
	}
	for range 8 {
		requireStatus(t, hit(" Sample "), 401, "invalid_credentials")
	}
	limited := hit("sample")
	requireStatus(t, limited, 429, "try_later")
	if limited.Header().Get("Retry-After") == "" {
		t.Fatal("retry interval missing")
	}
	f.now = f.now.Add(10 * time.Minute)
	requireStatus(t, hit("sample"), 401, "invalid_credentials")
	if localAddress("[::]:18794") || localAddress("0.0.0.0:18794") || !localAddress("127.0.0.1:18794") {
		t.Fatal("loopback bind check failed")
	}
}
