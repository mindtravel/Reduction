package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	bolt "go.etcd.io/bbolt"
)

const (
	fixtureLibrary = "2bc35c29-e3c1-4356-816f-f350c9cf6729"
	relayToken     = "a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1"
	joinPacket     = `{"protocol":"personal-invitation-v1","nonce":"AAAAAAAAAAAAAAAA","body":"AAAAAAAAAAAAAAAAAAAAAA=="}`
)

var (
	credentialA = strings.Repeat("11", 32)
	credentialB = strings.Repeat("22", 32)
	digestA     = digestOf(credentialA)
	digestB     = digestOf(credentialB)
)

func digestOf(credential string) string {
	raw, err := hex.DecodeString(credential)
	if err != nil {
		panic(err)
	}
	sum := sha256.Sum256(raw)
	return hex.EncodeToString(sum[:])
}

type fakeCall struct {
	method string
	path   string
	rangeH string
	authH  string
	body   []byte
}

type fakeDesktop struct {
	t          *testing.T
	server     *httptest.Server
	mu         sync.Mutex
	calls      []fakeCall
	joinStatus int
	joinReply  []byte
	health     []byte
	manifest   []byte
	file       []byte
	fileStream func(http.ResponseWriter, *http.Request)
}

func newFakeDesktop(t *testing.T) *fakeDesktop {
	t.Helper()
	d := &fakeDesktop{
		t:          t,
		joinStatus: http.StatusOK,
		joinReply:  []byte(`{"protocol":"personal-invitation-v1","nonce":"BBBBBBBBBBBBBBBB","body":"AAAAAAAAAAAAAAAAAAAAAA=="}`),
		health:     []byte(`{"protocol":"personal-library-v3","library":"` + fixtureLibrary + `"}`),
		manifest:   []byte(`{"manifest":{"version":7},"signature":"00"}`),
	}
	d.server = httptest.NewServer(http.HandlerFunc(d.handle))
	t.Cleanup(d.server.Close)
	return d
}

func (d *fakeDesktop) handle(w http.ResponseWriter, r *http.Request) {
	if r.Header.Get("X-Reduction") != "1" {
		w.WriteHeader(http.StatusForbidden)
		return
	}
	if r.URL.Path != "/personal/join" {
		auth := r.Header.Get("Authorization")
		if auth != "Bearer "+credentialA && auth != "Bearer "+credentialB {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
	}
	body, _ := io.ReadAll(r.Body)
	d.mu.Lock()
	d.calls = append(d.calls, fakeCall{method: r.Method, path: r.URL.Path, rangeH: r.Header.Get("Range"),
		authH: r.Header.Get("Authorization"), body: body})
	d.mu.Unlock()
	switch r.URL.Path {
	case "/personal/join":
		if d.joinStatus != http.StatusOK {
			w.WriteHeader(d.joinStatus)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write(d.joinReply)
	case "/personal/health":
		_, _ = w.Write(d.health)
	case "/personal/exchange", "/personal/parts", "/control/exchange":
		_, _ = w.Write(body)
	case "/update/manifest":
		_, _ = w.Write(d.manifest)
	case "/update/file":
		if d.fileStream != nil {
			d.fileStream(w, r)
			return
		}
		d.serveRangedFile(w, r)
	default:
		w.WriteHeader(http.StatusNotFound)
	}
}

func (d *fakeDesktop) serveRangedFile(w http.ResponseWriter, r *http.Request) {
	total := int64(len(d.file))
	start, end := int64(0), total-1
	if value := r.Header.Get("Range"); value != "" {
		rest, ok := strings.CutPrefix(value, "bytes=")
		if !ok {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		first, last, ok := strings.Cut(rest, "-")
		if !ok {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		var err error
		start, err = strconv.ParseInt(first, 10, 64)
		if err != nil {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		if last != "" {
			end, err = strconv.ParseInt(last, 10, 64)
			if err != nil {
				w.WriteHeader(http.StatusBadRequest)
				return
			}
		}
		if start >= total {
			w.Header().Set("Content-Range", fmt.Sprintf("bytes */%d", total))
			w.WriteHeader(http.StatusRequestedRangeNotSatisfiable)
			return
		}
		if end >= total {
			end = total - 1
		}
	}
	w.Header().Set("Content-Type", "application/octet-stream")
	w.Header().Set("Content-Range", fmt.Sprintf("bytes %d-%d/%d", start, end, total))
	w.Header().Set("Content-Length", strconv.FormatInt(end-start+1, 10))
	w.WriteHeader(http.StatusPartialContent)
	_, _ = w.Write(d.file[start : end+1])
}

func (d *fakeDesktop) snapshot() []fakeCall {
	d.mu.Lock()
	defer d.mu.Unlock()
	return append([]fakeCall(nil), d.calls...)
}

func (d *fakeDesktop) count(path string) int {
	total := 0
	for _, call := range d.snapshot() {
		if call.path == path {
			total++
		}
	}
	return total
}

type testClock struct {
	mu  sync.Mutex
	now time.Time
}

func (c *testClock) Now() time.Time {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.now
}

func (c *testClock) Advance(d time.Duration) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.now = c.now.Add(d)
}

type relayFixture struct {
	t       *testing.T
	desktop *fakeDesktop
	db      *store
	service *relayService
	server  *httptest.Server
	clock   *testClock
	client  *http.Client
	dir     string
}

func newRelayFixture(t *testing.T) *relayFixture {
	t.Helper()
	desktop := newFakeDesktop(t)
	dir := t.TempDir()
	tokenFile := filepath.Join(dir, "relay.token")
	if err := os.WriteFile(tokenFile, []byte(relayToken+"\n"), 0600); err != nil {
		t.Fatal(err)
	}
	_, portText, _ := net.SplitHostPort(desktop.server.Listener.Addr().String())
	port, _ := strconv.Atoi(portText)
	config, _ := json.Marshal(desktopSyncConfig{Library: fixtureLibrary, Port: port, TokenFile: tokenFile})
	configFile := filepath.Join(dir, "sync.json")
	if err := os.WriteFile(configFile, config, 0600); err != nil {
		t.Fatal(err)
	}
	db, err := openStore(filepath.Join(dir, "account.db"))
	if err != nil {
		t.Fatal(err)
	}
	clock := &testClock{now: time.Now().UTC()}
	service := newRelayService(db, false, clock.Now)
	if err := service.configureSync(configFile); err != nil {
		t.Fatal(err)
	}
	server := httptest.NewServer(service.handler())
	t.Cleanup(server.Close)
	return &relayFixture{t: t, desktop: desktop, db: db, service: service, server: server, clock: clock,
		client: &http.Client{Timeout: 15 * time.Second}, dir: dir}
}

func (f *relayFixture) request(method, route string, body io.Reader, mutate func(*http.Request)) *http.Response {
	f.t.Helper()
	req, err := http.NewRequest(method, f.server.URL+prefix+route, body)
	if err != nil {
		f.t.Fatal(err)
	}
	req.Header.Set(protocolHeader, protocolVersion)
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if mutate != nil {
		mutate(req)
	}
	resp, err := f.client.Do(req)
	if err != nil {
		f.t.Fatal(err)
	}
	return resp
}

func jsonBody(value any) io.Reader {
	raw, err := json.Marshal(value)
	if err != nil {
		panic(err)
	}
	return bytes.NewReader(raw)
}

func (f *relayFixture) allow(phone, credential string) *http.Response {
	return f.request("POST", "/api/relay/allow", jsonBody(map[string]string{
		"phone": phone, "credentialDigest": digestOf(credential),
	}), func(r *http.Request) { r.Header.Set("Authorization", "Bearer "+relayToken) })
}

func (f *relayFixture) revoke(phone string) *http.Response {
	return f.request("POST", "/api/relay/revoke", jsonBody(map[string]string{"phone": phone}),
		func(r *http.Request) { r.Header.Set("Authorization", "Bearer "+relayToken) })
}

func (f *relayFixture) api(method, route, credential string, body io.Reader) *http.Response {
	return f.request(method, route, body, func(r *http.Request) {
		if credential != "" {
			r.Header.Set("Authorization", "Bearer "+credential)
		}
	})
}

func readBody(t *testing.T, resp *http.Response) []byte {
	t.Helper()
	defer resp.Body.Close()
	raw, err := io.ReadAll(resp.Body)
	if err != nil {
		t.Fatal(err)
	}
	return raw
}

func expectStatus(t *testing.T, resp *http.Response, status int, contains string) []byte {
	t.Helper()
	raw := readBody(t, resp)
	if resp.StatusCode != status || (contains != "" && !strings.Contains(string(raw), contains)) {
		t.Fatalf("status %d body %q; want %d %q", resp.StatusCode, raw, status, contains)
	}
	return raw
}

func TestProtocolVersionHeaderRequired(t *testing.T) {
	f := newRelayFixture(t)
	cases := []struct {
		method, route string
		body          io.Reader
		mutate        func(*http.Request)
	}{
		{"GET", "/healthz", nil, nil},
		{"GET", "/api/pair/info", nil, nil},
		{"POST", "/api/pair/redeem", jsonBody(map[string]string{"join": "AA=="}), nil},
		{"POST", "/api/relay/allow", jsonBody(map[string]string{"phone": "p", "credentialDigest": digestA}),
			func(r *http.Request) { r.Header.Set("Authorization", "Bearer "+relayToken) }},
		{"GET", "/api/sync/health", nil, func(r *http.Request) { r.Header.Set("Authorization", "Bearer "+credentialA) }},
		{"GET", "/api/update/manifest", nil, func(r *http.Request) { r.Header.Set("Authorization", "Bearer "+credentialA) }},
		{"GET", "/api/update/file?name=app.apk", nil, func(r *http.Request) { r.Header.Set("Authorization", "Bearer "+credentialA) }},
	}
	for _, c := range cases {
		req, _ := http.NewRequest(c.method, f.server.URL+prefix+c.route, c.body)
		if c.body != nil {
			req.Header.Set("Content-Type", "application/json")
		}
		if c.mutate != nil {
			c.mutate(req)
		}
		resp, err := f.client.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		expectStatus(t, resp, http.StatusUpgradeRequired, `"upgrade_required"`)
	}
	if calls := f.desktop.snapshot(); len(calls) != 0 {
		t.Fatalf("requests without the protocol header reached the desktop: %d", len(calls))
	}
}

func TestPR01PairInfoNamesLibraryAndOnlineStateWithoutCode(t *testing.T) {
	f := newRelayFixture(t)
	raw := expectStatus(t, f.api("GET", "/api/pair/info", "", nil), http.StatusOK, "")
	var info struct {
		Library string `json:"library"`
		Online  bool   `json:"online"`
	}
	if err := json.Unmarshal(raw, &info); err != nil || info.Library != fixtureLibrary || !info.Online {
		t.Fatalf("invalid pair info %q: %v", raw, err)
	}
	if bytes.Contains(raw, []byte("code")) || bytes.Contains(raw, []byte("token")) {
		t.Fatalf("pair info leaked an invitation: %q", raw)
	}
	if calls := f.desktop.snapshot(); len(calls) != 0 {
		t.Fatal("pair info contacted the desktop")
	}
	health := expectStatus(t, f.api("GET", "/healthz", "", nil), http.StatusOK, `"ok"`)
	if !bytes.Contains(health, []byte(`"status":"ok"`)) {
		t.Fatalf("health %q", health)
	}
}

func TestPR02PairingStoresOnlyCredentialDigestAndCachesReply(t *testing.T) {
	var logs bytes.Buffer
	original := log.Writer()
	log.SetOutput(&logs)
	defer log.SetOutput(original)

	f := newRelayFixture(t)
	expectStatus(t, f.allow("phone-a", credentialA), http.StatusNoContent, "")

	reply := expectStatus(t, f.api("POST", "/api/pair/redeem", "", jsonBody(map[string]string{
		"join": base64.StdEncoding.EncodeToString([]byte(joinPacket)),
	})), http.StatusOK, "")
	var body struct {
		Reply json.RawMessage `json:"reply"`
	}
	if err := json.Unmarshal(reply, &body); err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(body.Reply, f.desktop.joinReply) {
		t.Fatalf("reply %q", body.Reply)
	}
	if calls := f.desktop.count("/personal/join"); calls != 1 {
		t.Fatalf("join forwarded %d times", calls)
	}
	// A retry of the same sealed JOIN returns the cached reply, not another desktop call.
	expectStatus(t, f.api("POST", "/api/pair/redeem", "", jsonBody(map[string]string{
		"join": base64.StdEncoding.EncodeToString([]byte(joinPacket)),
	})), http.StatusOK, "")
	if calls := f.desktop.count("/personal/join"); calls != 1 {
		t.Fatalf("JOIN retry reached the desktop %d times", calls)
	}

	record, found, err := f.db.phone("phone-a")
	if err != nil || !found || record.CredentialDigest != digestA || record.Library != fixtureLibrary {
		t.Fatalf("unexpected stored phone %+v found=%v err=%v", record, found, err)
	}
	raw, err := os.ReadFile(f.db.file)
	if err != nil {
		t.Fatal(err)
	}
	for _, secret := range []string{credentialA, relayToken, joinPacket, base64.StdEncoding.EncodeToString([]byte(joinPacket))} {
		if bytes.Contains(raw, []byte(secret)) {
			t.Fatalf("database contains secret %q", secret)
		}
	}
	for _, secret := range []string{credentialA, relayToken, joinPacket} {
		if strings.Contains(logs.String(), secret) {
			t.Fatalf("log contains secret %q", secret)
		}
	}
	if !bytes.Contains(raw, []byte(digestA)) {
		t.Fatal("credential digest was not stored")
	}
}

func TestPR03PR04RedeemFailuresDoNotAuthorize(t *testing.T) {
	f := newRelayFixture(t)
	expectStatus(t, f.api("POST", "/api/pair/redeem", "", jsonBody(map[string]string{"join": "not-base64!!"})),
		http.StatusBadRequest, `"invalid_pairing_code"`)
	if calls := f.desktop.snapshot(); len(calls) != 0 {
		t.Fatal("malformed JOIN reached the desktop")
	}
	f.desktop.joinStatus = http.StatusBadRequest
	expectStatus(t, f.api("POST", "/api/pair/redeem", "", jsonBody(map[string]string{
		"join": base64.StdEncoding.EncodeToString([]byte(joinPacket)),
	})), http.StatusBadRequest, `"invalid_pairing_code"`)
	f.desktop.joinStatus = http.StatusInternalServerError
	expectStatus(t, f.api("POST", "/api/pair/redeem", "", jsonBody(map[string]string{
		"join": base64.StdEncoding.EncodeToString([]byte(joinPacket)),
	})), http.StatusServiceUnavailable, `"computer_offline"`)
	// No allow happened, so the credential is not paired even though pairing was attempted.
	before := len(f.desktop.snapshot())
	expectStatus(t, f.api("GET", "/api/sync/health", credentialA, nil), http.StatusUnauthorized, `"not_paired"`)
	if len(f.desktop.snapshot()) != before {
		t.Fatal("unpaired credential reached the desktop")
	}
}

func TestPR05PR06PR07ForwardSealedPacketsAndNeverExpire(t *testing.T) {
	f := newRelayFixture(t)
	expectStatus(t, f.allow("phone-a", credentialA), http.StatusNoContent, "")
	sealed := `{"protocol":"personal-catalog-v1","nonce":"AAAAAAAAAAAAAAAA","body":"AAAAAAAAAAAAAAAAAAAAAA=="}`
	echo := expectStatus(t, f.api("POST", "/api/sync/exchange", credentialA, strings.NewReader(sealed)), http.StatusOK, "")
	if string(echo) != sealed {
		t.Fatalf("exchange changed bytes: %q", echo)
	}
	last := f.desktop.snapshot()
	if last[len(last)-1].path != "/personal/exchange" || string(last[len(last)-1].body) != sealed ||
		last[len(last)-1].authH != "Bearer "+credentialA {
		t.Fatal("desktop did not receive the sealed exchange with the phone credential")
	}
	health := expectStatus(t, f.api("GET", "/api/sync/health", credentialA, nil), http.StatusOK, "")
	if !bytes.Equal(health, f.desktop.health) {
		t.Fatalf("health changed: %q", health)
	}
	for _, route := range []string{"parts", "control"} {
		expectStatus(t, f.api("POST", "/api/sync/"+route, credentialA, strings.NewReader(`{"sealed":true}`)),
			http.StatusOK, "")
	}
	// Replaying the same sealed packet is the desktop's job to drop; the relay only
	// forwards ciphertext unchanged. It must not mutate or publish the packet.
	expectStatus(t, f.api("POST", "/api/sync/exchange", credentialA, strings.NewReader(sealed)), http.StatusOK, "")
	last = f.desktop.snapshot()
	if string(last[len(last)-1].body) != sealed {
		t.Fatal("replayed packet was altered")
	}
	// PR07: no credential lifetime. Advancing the clock far past the old 30 days keeps access.
	f.clock.Advance(31 * 24 * time.Hour)
	expectStatus(t, f.api("GET", "/api/sync/health", credentialA, nil), http.StatusOK, "")
}

func TestPR08PR09RevokeDeletesDigestAndStopsAtServer(t *testing.T) {
	f := newRelayFixture(t)
	expectStatus(t, f.allow("phone-a", credentialA), http.StatusNoContent, "")
	expectStatus(t, f.api("GET", "/api/sync/health", credentialA, nil), http.StatusOK, "")
	before := len(f.desktop.snapshot())

	expectStatus(t, f.revoke("phone-a"), http.StatusNoContent, "")
	if _, found, err := f.db.phone("phone-a"); err != nil || found {
		t.Fatalf("phone still stored: found=%v err=%v", found, err)
	}
	for _, route := range []string{"/api/sync/health", "/api/update/manifest"} {
		expectStatus(t, f.api("GET", route, credentialA, nil), http.StatusUnauthorized, `"not_paired"`)
	}
	req, _ := http.NewRequest("GET", f.server.URL+prefix+"/api/update/file?name=app.apk", nil)
	req.Header.Set(protocolHeader, protocolVersion)
	req.Header.Set("Authorization", "Bearer "+credentialA)
	resp, err := f.client.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	expectStatus(t, resp, http.StatusUnauthorized, `"not_paired"`)
	if len(f.desktop.snapshot()) != before {
		t.Fatalf("revoked credential reached the desktop: %d new calls", len(f.desktop.snapshot())-before)
	}
	// Revoking twice is harmless.
	expectStatus(t, f.revoke("phone-a"), http.StatusNoContent, "")
}

func TestPR10RepairingRotatesTheCredential(t *testing.T) {
	f := newRelayFixture(t)
	expectStatus(t, f.allow("phone-a", credentialA), http.StatusNoContent, "")
	expectStatus(t, f.api("GET", "/api/sync/health", credentialA, nil), http.StatusOK, "")
	before := len(f.desktop.snapshot())
	expectStatus(t, f.allow("phone-a", credentialB), http.StatusNoContent, "")
	if digestA == digestB {
		t.Fatal("test credentials are identical")
	}
	expectStatus(t, f.api("GET", "/api/sync/health", credentialA, nil), http.StatusUnauthorized, `"not_paired"`)
	if len(f.desktop.snapshot()) != before {
		t.Fatal("old credential reached the desktop after re-pairing")
	}
	expectStatus(t, f.api("GET", "/api/sync/health", credentialB, nil), http.StatusOK, "")
}

func TestRelayAllowAndRevokeRequireTheTunnelToken(t *testing.T) {
	f := newRelayFixture(t)
	body := map[string]string{"phone": "phone-a", "credentialDigest": digestA}
	expectStatus(t, f.request("POST", "/api/relay/allow", jsonBody(body), nil), http.StatusUnauthorized, `"not_paired"`)
	expectStatus(t, f.request("POST", "/api/relay/allow", jsonBody(body), func(r *http.Request) {
		r.Header.Set("Authorization", "Bearer "+credentialA)
	}), http.StatusUnauthorized, `"not_paired"`)
	if _, found, _ := f.db.phone("phone-a"); found {
		t.Fatal("unauthorized allow wrote a phone")
	}
	expectStatus(t, f.request("POST", "/api/relay/allow", jsonBody(map[string]string{
		"phone": "phone-a", "credentialDigest": strings.Repeat("zz", 32),
	}), func(r *http.Request) { r.Header.Set("Authorization", "Bearer "+relayToken) }),
		http.StatusBadRequest, `"invalid_request"`)
}

func TestUR02SignedManifestIsForwardedByteForByte(t *testing.T) {
	f := newRelayFixture(t)
	expectStatus(t, f.allow("phone-a", credentialA), http.StatusNoContent, "")
	f.desktop.manifest = []byte(`{"manifest":{"version":7,"files":[{"name":"app.apk","size":10,"sha256":"ab"}]},"signature":"deadbeef"}`)
	raw := expectStatus(t, f.api("GET", "/api/update/manifest", credentialA, nil), http.StatusOK, "")
	if !bytes.Equal(raw, f.desktop.manifest) {
		t.Fatalf("manifest changed: %q", raw)
	}
	if f.desktop.count("/update/manifest") != 1 {
		t.Fatal("manifest was not read from the desktop exactly once")
	}
}

func makeTestFile(size int) []byte {
	data := make([]byte, size)
	for i := range data {
		data[i] = byte(i*31 + 7)
	}
	return data
}

func TestUR03UR04UpdateFileReturnsEightMiBChunks(t *testing.T) {
	const size = 20 << 20
	f := newRelayFixture(t)
	expectStatus(t, f.allow("phone-a", credentialA), http.StatusNoContent, "")
	f.desktop.file = makeTestFile(size)

	want := sha256.Sum256(f.desktop.file)
	got := sha256.New()
	offset := int64(0)
	for offset < size {
		req, _ := http.NewRequest("GET", f.server.URL+prefix+"/api/update/file?name=app.apk", nil)
		req.Header.Set(protocolHeader, protocolVersion)
		req.Header.Set("Authorization", "Bearer "+credentialA)
		if offset > 0 {
			req.Header.Set("Range", fmt.Sprintf("bytes=%d-", offset))
		}
		resp, err := f.client.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		body := readBody(t, resp)
		if resp.StatusCode != http.StatusPartialContent {
			t.Fatalf("offset %d status %d", offset, resp.StatusCode)
		}
		if len(body) > maxRelayChunk || len(body) == 0 {
			t.Fatalf("offset %d returned %d bytes", offset, len(body))
		}
		contentRange := resp.Header.Get("Content-Range")
		wantRange := fmt.Sprintf("bytes %d-%d/%d", offset, offset+int64(len(body))-1, size)
		if contentRange != wantRange {
			t.Fatalf("offset %d Content-Range %q; want %q", offset, contentRange, wantRange)
		}
		got.Write(body)
		offset += int64(len(body))
	}
	if !bytes.Equal(got.Sum(nil), want[:]) {
		t.Fatal("downloaded bytes differ from the fake file")
	}
	calls := f.desktop.snapshot()
	fileCalls := 0
	for _, call := range calls {
		if call.path == "/update/file" {
			fileCalls++
		}
	}
	if fileCalls != 3 {
		t.Fatalf("desktop served %d file ranges; want 3", fileCalls)
	}
	if calls[len(calls)-1].rangeH != "bytes=16777216-25165823" {
		t.Fatalf("last upstream range %q", calls[len(calls)-1].rangeH)
	}

	small, err := func() (*http.Response, error) {
		req, _ := http.NewRequest("GET", f.server.URL+prefix+"/api/update/file?name=app.apk", nil)
		req.Header.Set(protocolHeader, protocolVersion)
		req.Header.Set("Authorization", "Bearer "+credentialA)
		req.Header.Set("Range", "bytes=100-199")
		return f.client.Do(req)
	}()
	if err != nil {
		t.Fatal(err)
	}
	chunk := expectStatus(t, small, http.StatusPartialContent, "")
	if len(chunk) != 100 || small.Header.Get("Content-Range") != fmt.Sprintf("bytes 100-199/%d", size) {
		t.Fatalf("small range returned %d bytes, %q", len(chunk), small.Header.Get("Content-Range"))
	}
}

func TestUR03UpdateFileStreamsBeforeTheDesktopFinishes(t *testing.T) {
	f := newRelayFixture(t)
	expectStatus(t, f.allow("phone-a", credentialA), http.StatusNoContent, "")

	const total = 20 << 20
	const segment = 8 << 20
	const first = 32 << 10
	release := make(chan struct{})
	firstWritten := make(chan struct{})
	f.desktop.fileStream = func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/octet-stream")
		w.Header().Set("Content-Range", fmt.Sprintf("bytes 0-%d/%d", segment-1, total))
		w.Header().Set("Content-Length", strconv.Itoa(segment))
		w.WriteHeader(http.StatusPartialContent)
		_, _ = w.Write(bytes.Repeat([]byte{0x5a}, first))
		w.(http.Flusher).Flush()
		close(firstWritten)
		select {
		case <-release:
		case <-r.Context().Done():
			return
		}
		remaining := segment - first
		for remaining > 0 {
			n := min(remaining, 32<<10)
			if _, err := w.Write(bytes.Repeat([]byte{0x5a}, n)); err != nil {
				return
			}
			remaining -= n
		}
	}

	req, _ := http.NewRequest("GET", f.server.URL+prefix+"/api/update/file?name=app.apk", nil)
	req.Header.Set(protocolHeader, protocolVersion)
	req.Header.Set("Authorization", "Bearer "+credentialA)
	resp, err := f.client.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	select {
	case <-firstWritten:
	case <-time.After(3 * time.Second):
		t.Fatal("desktop never produced the first chunk")
	}
	buffer := make([]byte, first)
	read := make(chan error, 1)
	go func() {
		_, err := io.ReadFull(resp.Body, buffer)
		read <- err
	}()
	select {
	case err := <-read:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(3 * time.Second):
		close(release)
		t.Fatal("relay buffered the whole segment before forwarding the first chunk")
	}
	close(release)
	if _, err := io.Copy(io.Discard, resp.Body); err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
}

func TestOfflineComputerReturns503AndPairInfoOffline(t *testing.T) {
	f := newRelayFixture(t)
	expectStatus(t, f.allow("phone-a", credentialA), http.StatusNoContent, "")
	f.desktop.server.Close()
	raw := expectStatus(t, f.api("GET", "/api/pair/info", "", nil), http.StatusOK, "")
	var info struct {
		Online bool `json:"online"`
	}
	if err := json.Unmarshal(raw, &info); err != nil || info.Online {
		t.Fatalf("pair info %q reported online", raw)
	}
	expectStatus(t, f.api("GET", "/api/sync/health", credentialA, nil), http.StatusServiceUnavailable, `"computer_offline"`)
	req, _ := http.NewRequest("GET", f.server.URL+prefix+"/api/update/file?name=app.apk", nil)
	req.Header.Set(protocolHeader, protocolVersion)
	req.Header.Set("Authorization", "Bearer "+credentialA)
	resp, err := f.client.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	expectStatus(t, resp, http.StatusServiceUnavailable, `"computer_offline"`)
}

func TestOpenStoreDropsLegacyAccountBuckets(t *testing.T) {
	path := filepath.Join(t.TempDir(), "account.db")
	db, err := bolt.Open(path, 0600, nil)
	if err != nil {
		t.Fatal(err)
	}
	if err := db.Update(func(tx *bolt.Tx) error {
		for _, name := range legacyBuckets {
			if _, err := tx.CreateBucketIfNotExists([]byte(name)); err != nil {
				return err
			}
		}
		return nil
	}); err != nil {
		t.Fatal(err)
	}
	db.Close()
	stored, err := openStore(path)
	if err != nil {
		t.Fatal(err)
	}
	if err := stored.read(func(tx *bolt.Tx) error {
		for _, name := range legacyBuckets {
			if tx.Bucket([]byte(name)) != nil {
				t.Fatalf("legacy bucket %q still exists", name)
			}
		}
		if tx.Bucket([]byte(bucketPhones)) == nil {
			t.Fatal("relay bucket missing")
		}
		return nil
	}); err != nil {
		t.Fatal(err)
	}
}

func TestRelayDoesNotBufferLargeFileInProcessHeap(t *testing.T) {
	if testing.Short() {
		t.Skip("streaming memory check")
	}
	f := newRelayFixture(t)
	expectStatus(t, f.allow("phone-a", credentialA), http.StatusNoContent, "")
	const segment = 8 << 20
	f.desktop.fileStream = func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/octet-stream")
		w.Header().Set("Content-Range", fmt.Sprintf("bytes 0-%d/%d", segment-1, 20<<20))
		w.Header().Set("Content-Length", strconv.Itoa(segment))
		w.WriteHeader(http.StatusPartialContent)
		chunk := bytes.Repeat([]byte{0x33}, 32<<10)
		for written := 0; written < segment; written += len(chunk) {
			if _, err := w.Write(chunk); err != nil {
				return
			}
		}
	}
	runtime.GC()
	var before runtime.MemStats
	runtime.ReadMemStats(&before)
	req, _ := http.NewRequest("GET", f.server.URL+prefix+"/api/update/file?name=app.apk", nil)
	req.Header.Set(protocolHeader, protocolVersion)
	req.Header.Set("Authorization", "Bearer "+credentialA)
	resp, err := f.client.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := io.Copy(io.Discard, resp.Body); err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	runtime.GC()
	var after runtime.MemStats
	runtime.ReadMemStats(&after)
	if after.HeapAlloc > before.HeapAlloc+uint64(segment) {
		t.Fatalf("heap grew %d bytes, which suggests whole-segment buffering", after.HeapAlloc-before.HeapAlloc)
	}
}
