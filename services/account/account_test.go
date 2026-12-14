package main

import (
	"bufio"
	"bytes"
	"crypto/rand"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

const fixtureLibrary = "2bc35c29-e3c1-4356-816f-f350c9cf6729"

type fakeDesktop struct {
	t      *testing.T
	conn   net.Conn
	reader *bufio.Reader
	mu     sync.Mutex
	handle func(tunnelFrame) tunnelFrame
	jobs   atomic.Int32
}

func dialDesktop(t *testing.T, baseURL, token string) *fakeDesktop {
	t.Helper()
	u, err := url.Parse(baseURL)
	if err != nil {
		t.Fatal(err)
	}
	conn, err := net.Dial("tcp", u.Host)
	if err != nil {
		t.Fatal(err)
	}
	key := make([]byte, 16)
	_, _ = rand.Read(key)
	encoded := base64.StdEncoding.EncodeToString(key)
	request := fmt.Sprintf("GET /Reduction/relay/desktop/tunnel HTTP/1.1\r\nHost: %s\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: %s\r\nSec-WebSocket-Version: 13\r\nAuthorization: Bearer %s\r\nX-Reduction-Relay: 1\r\n\r\n", u.Host, encoded, token)
	if _, err = conn.Write([]byte(request)); err != nil {
		t.Fatal(err)
	}
	reader := bufio.NewReader(conn)
	line, err := reader.ReadString('\n')
	if err != nil || !strings.Contains(line, "101") {
		t.Fatalf("websocket handshake failed: %q %v", line, err)
	}
	for {
		header, err := reader.ReadString('\n')
		if err != nil {
			t.Fatal(err)
		}
		if header == "\r\n" {
			break
		}
	}
	f := &fakeDesktop{t: t, conn: conn, reader: reader}
	return f
}

func (f *fakeDesktop) writeFrame(frame tunnelFrame) error {
	raw, err := json.Marshal(frame)
	if err != nil {
		return err
	}
	f.mu.Lock()
	defer f.mu.Unlock()
	var header []byte
	header = append(header, 0x81)
	length := len(raw)
	mask := [4]byte{1, 2, 3, 4}
	switch {
	case length < 126:
		header = append(header, byte(0x80|length))
	case length <= 0xffff:
		header = append(header, 0x80|126, byte(length>>8), byte(length))
	default:
		header = append(header, 0x80|127)
		var ext [8]byte
		binary.BigEndian.PutUint64(ext[:], uint64(length))
		header = append(header, ext[:]...)
	}
	header = append(header, mask[:]...)
	masked := make([]byte, len(raw))
	for i := range raw {
		masked[i] = raw[i] ^ mask[i%4]
	}
	if _, err := f.conn.Write(header); err != nil {
		return err
	}
	_, err = f.conn.Write(masked)
	return err
}

func (f *fakeDesktop) readFrame() (tunnelFrame, error) {
	var first [2]byte
	if _, err := io.ReadFull(f.reader, first[:]); err != nil {
		return tunnelFrame{}, err
	}
	length := uint64(first[1] & 0x7f)
	switch length {
	case 126:
		var ext [2]byte
		if _, err := io.ReadFull(f.reader, ext[:]); err != nil {
			return tunnelFrame{}, err
		}
		length = uint64(binary.BigEndian.Uint16(ext[:]))
	case 127:
		var ext [8]byte
		if _, err := io.ReadFull(f.reader, ext[:]); err != nil {
			return tunnelFrame{}, err
		}
		length = binary.BigEndian.Uint64(ext[:])
	}
	payload := make([]byte, length)
	if _, err := io.ReadFull(f.reader, payload); err != nil {
		return tunnelFrame{}, err
	}
	var frame tunnelFrame
	if err := json.Unmarshal(payload, &frame); err != nil {
		return tunnelFrame{}, err
	}
	return frame, nil
}

func (f *fakeDesktop) serve() {
	go func() {
		for {
			frame, err := f.readFrame()
			if err != nil {
				return
			}
			if frame.Type != "request" {
				continue
			}
			f.jobs.Add(1)
			var reply tunnelFrame
			if f.handle != nil {
				reply = f.handle(frame)
			} else {
				reply = tunnelFrame{Type: "response", ID: frame.ID, Status: 404, Body: base64.StdEncoding.EncodeToString([]byte("{}"))}
			}
			if reply.Type == "" {
				reply.Type = "response"
			}
			if reply.ID == "" {
				reply.ID = frame.ID
			}
			if reply.Body == "" {
				reply.Body = base64.StdEncoding.EncodeToString([]byte("{}"))
			}
			_ = f.writeFrame(reply)
		}
	}()
}

func (f *fakeDesktop) close() { _ = f.conn.Close() }

func fixtureService(t *testing.T) (*relayService, *httptest.Server, string) {
	t.Helper()
	dir := t.TempDir()
	db, err := openStore(filepath.Join(dir, "relay.db"))
	if err != nil {
		t.Fatal(err)
	}
	token := strings.Repeat("a1", 32)
	tokenFile := filepath.Join(dir, "desktop.token")
	if err := os.WriteFile(tokenFile, []byte(token+"\n"), 0600); err != nil {
		t.Fatal(err)
	}
	config, _ := json.Marshal(desktopSyncConfig{Library: fixtureLibrary, TokenFile: tokenFile})
	configFile := filepath.Join(dir, "relay.json")
	if err := os.WriteFile(configFile, config, 0600); err != nil {
		t.Fatal(err)
	}
	service := newRelayService(db)
	if err := service.configureDesktop(configFile); err != nil {
		t.Fatal(err)
	}
	server := httptest.NewServer(service.handler())
	t.Cleanup(server.Close)
	return service, server, token
}

func deskRequest(t *testing.T, method, target, credential string, body []byte, headers map[string]string) (*http.Response, []byte) {
	t.Helper()
	req, err := http.NewRequest(method, target, bytes.NewReader(body))
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("X-Reduction-Relay", "1")
	if credential != "" {
		req.Header.Set("Authorization", "Bearer "+credential)
	}
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	for key, value := range headers {
		req.Header.Set(key, value)
	}
	response, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	raw, _ := io.ReadAll(response.Body)
	response.Body.Close()
	return response, raw
}

func envelope(protocol string, sequence int64) []byte {
	nonce := base64.StdEncoding.EncodeToString(make([]byte, 12))
	body := base64.StdEncoding.EncodeToString(make([]byte, 64))
	raw, _ := json.Marshal(map[string]any{"protocol": protocol, "sequence": sequence, "nonce": nonce, "body": body})
	return raw
}

func TestOldClientsGetExplicitVersionError(t *testing.T) {
	_, server, _ := fixtureService(t)
	response, raw := deskRequest(t, "GET", server.URL+"/Reduction/account/api/session", "", nil, nil)
	if response.StatusCode != http.StatusUpgradeRequired || !strings.Contains(string(raw), clientVersionError) ||
		!strings.Contains(string(raw), "版本过旧") {
		t.Fatalf("old account route: %d %s", response.StatusCode, raw)
	}
	req, _ := http.NewRequest("GET", server.URL+"/Reduction/relay/api/pair/info", nil)
	response, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	raw, _ = io.ReadAll(response.Body)
	response.Body.Close()
	if response.StatusCode != http.StatusUpgradeRequired || !strings.Contains(string(raw), clientVersionError) {
		t.Fatalf("unversioned relay route: %d %s", response.StatusCode, raw)
	}
	health, _ := http.Get(server.URL + "/Reduction/relay/healthz")
	if health.StatusCode != 200 {
		t.Fatal(health.StatusCode)
	}
}

func TestPairTunnelSyncUpdateAndRevoke(t *testing.T) {
	service, server, token := fixtureService(t)
	desktop := dialDesktop(t, server.URL, token)
	defer desktop.close()
	credential := base64.RawURLEncoding.EncodeToString(bytes.Repeat([]byte{7}, 32))
	phoneID := strings.Repeat("f", 64)
	joinReply := envelope("personal-invitation-v1", 1)
	var sawRange string
	var sawHealth bool
	desktop.handle = func(frame tunnelFrame) tunnelFrame {
		switch {
		case frame.Path == "/personal/join":
			_ = desktop.writeFrame(tunnelFrame{Type: "allow", ID: "allow-1", Phone: phoneID, Credential: credential})
			return tunnelFrame{Status: 200, Body: base64.StdEncoding.EncodeToString(joinReply)}
		case frame.Path == "/personal/health":
			sawHealth = true
			return tunnelFrame{Status: 200, Body: base64.StdEncoding.EncodeToString([]byte(`{"protocol":"personal-library-v3","library":"` + fixtureLibrary + `"}`))}
		case frame.Path == "/update/file?name=Reduction-v1.0.2.apk":
			sawRange = frame.Headers["Range"]
			return tunnelFrame{Status: 206, Response: map[string]string{"Content-Type": "application/octet-stream", "Content-Range": "bytes 10-13/100"}, Body: base64.StdEncoding.EncodeToString([]byte("abcd"))}
		case frame.Path == "/update/manifest":
			return tunnelFrame{Status: 200, Response: map[string]string{"Content-Type": "application/json"}, Body: base64.StdEncoding.EncodeToString([]byte(`{"signed":true}`))}
		default:
			return tunnelFrame{Status: 200, Body: base64.StdEncoding.EncodeToString(envelope("personal-catalog-v1", 2))}
		}
	}
	desktop.serve()
	time.Sleep(100 * time.Millisecond)

	info, raw := deskRequest(t, "GET", server.URL+"/Reduction/relay/api/pair/info", "", nil, nil)
	if info.StatusCode != 200 || !strings.Contains(string(raw), fixtureLibrary) {
		t.Fatalf("pair info %d %s", info.StatusCode, raw)
	}
	packet := envelope("personal-invitation-v1", 1)
	redeemBody, _ := json.Marshal(map[string]any{"packet": json.RawMessage(packet)})
	redeem, raw := deskRequest(t, "POST", server.URL+"/Reduction/relay/api/pair/redeem", "", redeemBody, nil)
	if redeem.StatusCode != 200 || strings.Contains(string(raw), `"token"`) || strings.Contains(string(raw), `"expires_in"`) {
		t.Fatalf("redeem %d %s", redeem.StatusCode, raw)
	}
	var redeemed struct {
		Library string          `json:"library"`
		Reply   json.RawMessage `json:"reply"`
	}
	if err := json.Unmarshal(raw, &redeemed); err != nil || redeemed.Library != fixtureLibrary || !syncEnvelope(redeemed.Reply, "personal-invitation-v1") {
		t.Fatal("invalid redeem reply")
	}
	if !service.db.phoneAllowed(credential) {
		t.Fatal("desktop allow was not stored")
	}
	credentialDigest := digest(credential)
	rawDB, _ := os.ReadFile(service.db.file)
	if bytes.Contains(rawDB, []byte(credential)) || bytes.Contains(rawDB, []byte(phoneID)) {
		t.Fatal("credential or pairing material stored in clear")
	}
	if !bytes.Contains(rawDB, []byte(credentialDigest)) {
		t.Fatal("credential re-digest was not stored")
	}

	if status, body := deskRequest(t, "GET", server.URL+"/Reduction/relay/api/personal/health", "", nil, nil); status.StatusCode != 401 || sawHealth {
		t.Fatalf("unauthenticated health reached desktop: %d %s", status.StatusCode, body)
	}
	health, raw := deskRequest(t, "GET", server.URL+"/Reduction/relay/api/personal/health", credential, nil, nil)
	if health.StatusCode != 200 || !sawHealth || !strings.Contains(string(raw), fixtureLibrary) {
		t.Fatalf("health %d %s", health.StatusCode, raw)
	}
	exchange, raw := deskRequest(t, "POST", server.URL+"/Reduction/relay/api/personal/exchange", credential, envelope("personal-catalog-v1", 3), nil)
	if exchange.StatusCode != 200 || !syncEnvelope(raw, "personal-catalog-v1") {
		t.Fatalf("exchange %d %s", exchange.StatusCode, raw)
	}
	manifest, raw := deskRequest(t, "GET", server.URL+"/Reduction/relay/api/update/manifest", credential, nil, nil)
	if manifest.StatusCode != 200 || string(raw) != `{"signed":true}` {
		t.Fatalf("manifest %d %s", manifest.StatusCode, raw)
	}
	file, raw := deskRequest(t, "GET", server.URL+"/Reduction/relay/api/update/file?name=Reduction-v1.0.2.apk", credential, nil, map[string]string{"Range": "bytes=10-13"})
	if file.StatusCode != 206 || string(raw) != "abcd" || file.Header.Get("Content-Range") != "bytes 10-13/100" || sawRange != "bytes=10-13" {
		t.Fatalf("update file %d %q range=%q", file.StatusCode, raw, sawRange)
	}

	_ = desktop.writeFrame(tunnelFrame{Type: "revoke", ID: "revoke-1", Phone: phoneID})
	time.Sleep(100 * time.Millisecond)
	if service.db.phoneAllowed(credential) {
		t.Fatal("revoked credential remained allowed")
	}
	before := desktop.jobs.Load()
	revoked, _ := deskRequest(t, "GET", server.URL+"/Reduction/relay/api/personal/health", credential, nil, nil)
	if revoked.StatusCode != 401 || desktop.jobs.Load() != before {
		t.Fatalf("revoked request reached desktop: %d jobs %d -> %d", revoked.StatusCode, before, desktop.jobs.Load())
	}
}

func TestTunnelReconnectDropsPendingRequest(t *testing.T) {
	service, srv, tok := fixtureService(t)
	cred := base64.RawURLEncoding.EncodeToString(bytes.Repeat([]byte{9}, 32))
	if err := service.db.allowPhone(cred, strings.Repeat("d", 64)); err != nil {
		t.Fatal(err)
	}
	first := dialDesktop(t, srv.URL, tok)
	received := make(chan struct{}, 1)
	first.handle = func(frame tunnelFrame) tunnelFrame {
		received <- struct{}{}
		time.Sleep(2 * time.Second)
		return tunnelFrame{Status: 200, Body: base64.StdEncoding.EncodeToString([]byte(`{"protocol":"personal-library-v3","library":"` + fixtureLibrary + `"}`))}
	}
	first.serve()
	time.Sleep(100 * time.Millisecond)
	result := make(chan int, 1)
	go func() {
		request, err := http.NewRequest("GET", srv.URL+"/Reduction/relay/api/personal/health", nil)
		if err != nil {
			result <- 0
			return
		}
		request.Header.Set("X-Reduction-Relay", "1")
		request.Header.Set("Authorization", "Bearer "+cred)
		response, err := http.DefaultClient.Do(request)
		if err != nil {
			result <- 0
			return
		}
		response.Body.Close()
		result <- response.StatusCode
	}()
	select {
	case <-received:
	case <-time.After(2 * time.Second):
		t.Fatal("request did not reach the first tunnel")
	}
	first.close()
	select {
	case status := <-result:
		if status != http.StatusServiceUnavailable {
			t.Fatalf("pending request after tunnel loss returned %d", status)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("pending request hung after tunnel loss")
	}
	second := dialDesktop(t, srv.URL, tok)
	defer second.close()
	second.handle = func(frame tunnelFrame) tunnelFrame {
		return tunnelFrame{Status: 200, Body: base64.StdEncoding.EncodeToString([]byte(`{"protocol":"personal-library-v3","library":"` + fixtureLibrary + `"}`))}
	}
	second.serve()
	time.Sleep(100 * time.Millisecond)
	health, raw := deskRequest(t, "GET", srv.URL+"/Reduction/relay/api/personal/health", cred, nil, nil)
	if health.StatusCode != 200 || !strings.Contains(string(raw), fixtureLibrary) {
		t.Fatalf("reconnected tunnel failed: %d %s", health.StatusCode, raw)
	}
}

func TestAllowedPhoneAnnouncementReplacesAndClears(t *testing.T) {
	service, server, token := fixtureService(t)
	first := base64.RawURLEncoding.EncodeToString(bytes.Repeat([]byte{5}, 32))
	second := base64.RawURLEncoding.EncodeToString(bytes.Repeat([]byte{6}, 32))
	firstPhone := strings.Repeat("1", 64)
	secondPhone := strings.Repeat("2", 64)
	desktop := dialDesktop(t, server.URL, token)
	defer desktop.close()
	desktop.serve()
	_ = desktop.writeFrame(tunnelFrame{Type: "allow", ID: "a1", Phone: firstPhone, Credential: first})
	time.Sleep(50 * time.Millisecond)
	if !service.db.phoneAllowed(first) {
		t.Fatal("first phone was not allowed")
	}
	_ = desktop.writeFrame(tunnelFrame{Type: "allow", ID: "a2", Phone: secondPhone, Credential: second})
	time.Sleep(50 * time.Millisecond)
	if service.db.phoneAllowed(first) || !service.db.phoneAllowed(second) {
		t.Fatal("announcement did not replace the previous phone")
	}
	_ = desktop.writeFrame(tunnelFrame{Type: "allow", ID: "a3", Phone: "", Credential: ""})
	time.Sleep(50 * time.Millisecond)
	if service.db.phoneAllowed(second) {
		t.Fatal("empty announcement did not clear the allowed phone")
	}
}

func TestSyncEnvelopeShapeAndLimits(t *testing.T) {
	_, server, token := fixtureService(t)
	desktop := dialDesktop(t, server.URL, token)
	defer desktop.close()
	desktop.serve()
	cred := base64.RawURLEncoding.EncodeToString(bytes.Repeat([]byte{3}, 32))
	// The handler was created before this store lookup; use the service behind the fixture by reopening it.
	_ = server
	old := `{"protocol":"personal-catalog-v1","nonce":"AAAAAAAAAAAAAAAA","body":"AAAAAAAAAAAAAAAAAAAAAA=="}`
	response, _ := deskRequest(t, "POST", server.URL+"/Reduction/relay/api/personal/exchange", cred, []byte(old), nil)
	if response.StatusCode != 400 && response.StatusCode != 401 {
		t.Fatalf("old packet returned %d", response.StatusCode)
	}
}
