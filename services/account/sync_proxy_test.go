package main

import (
	"encoding/json"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"
)

func TestSyncProxyScopesAccountsAndForwardsOnlySealedRoutes(t *testing.T) {
	const library = "2bc35c29-e3c1-4356-816f-f350c9cf6729"
	currentLibrary := library
	relayKey := strings.Repeat("a1", 32)
	var calls []string
	rejectJoin := false
	joinCalls := 0
	relay := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls = append(calls, r.URL.Path)
		if r.Header.Get("Authorization") != "Bearer "+relayKey || r.Header.Get("X-Reduction") != "1" {
			w.WriteHeader(403)
			return
		}
		if r.URL.Path == "/personal/health" {
			json.NewEncoder(w).Encode(map[string]string{"protocol": "personal-library-v3", "library": currentLibrary})
			return
		}
		if r.URL.Path == "/personal/join" {
			joinCalls++
			if rejectJoin {
				w.WriteHeader(400)
				return
			}
		}
		if r.Method == "POST" {
			io.Copy(w, r.Body)
			return
		}
		w.WriteHeader(404)
	}))
	defer relay.Close()
	_, portText, _ := net.SplitHostPort(relay.Listener.Addr().String())
	port, _ := strconv.Atoi(portText)
	dir := t.TempDir()
	credential := filepath.Join(dir, "relay-key")
	if err := os.WriteFile(credential, []byte(relayKey), 0600); err != nil {
		t.Fatal(err)
	}
	config, _ := json.Marshal(desktopSyncConfig{Owner: "test-owner", Library: library, Port: port, TokenFile: credential})
	conf := filepath.Join(dir, "sync.json")
	if err := os.WriteFile(conf, config, 0600); err != nil {
		t.Fatal(err)
	}
	db, err := openStore(filepath.Join(dir, "accounts.db"))
	if err != nil {
		t.Fatal(err)
	}
	s, err := newAccountService(db, fixtureOrigin, false, passwordCost{8192, 1, 1}, time.Now)
	if err != nil {
		t.Fatal(err)
	}
	if err = s.configureSync(conf); err != nil {
		t.Fatal(err)
	}
	handler := s.handler()
	token := strings.Repeat("A", 43)
	other := strings.Repeat("B", 42) + "A"
	web := strings.Repeat("C", 42) + "A"
	for key, row := range map[string]session{
		token: {Account: accountPublic{ID: "first", Username: "test-owner"}, Kind: "device", Expires: time.Now().Add(time.Hour).Unix()},
		other: {Account: accountPublic{ID: "other", Username: "other-user"}, Kind: "device", Expires: time.Now().Add(time.Hour).Unix()},
		web:   {Account: accountPublic{ID: "first", Username: "test-owner"}, Kind: "web", Expires: time.Now().Add(time.Hour).Unix()},
	} {
		if err = db.issueSession(key, row, ""); err != nil {
			t.Fatal(err)
		}
	}
	ask := func(method, endpoint, key, body string) int {
		req := httptest.NewRequest(method, fixtureOrigin+prefix+"/api/sync/"+endpoint, strings.NewReader(body))
		if key != "" {
			req.Header.Set("Authorization", "Bearer "+key)
		}
		req.Header.Set("Content-Type", "application/json")
		out := httptest.NewRecorder()
		handler.ServeHTTP(out, req)
		return out.Code
	}
	if ask("GET", "health", "", "") != 401 || ask("GET", "health", web, "") != 401 || ask("GET", "health", other, "") != 403 || len(calls) != 0 {
		t.Fatal("Unauthorized requests reached relay")
	}
	if ask("GET", "health", token, "") != 200 {
		t.Fatal("Bound device health failed")
	}
	// The server only learns the configured library. The phone sends a sealed JOIN packet,
	// which is forwarded to the desktop; only the desktop can prove that the code is valid.
	info := func() *httptest.ResponseRecorder {
		req := httptest.NewRequest("GET", fixtureOrigin+prefix+"/api/pair/info", nil)
		out := httptest.NewRecorder()
		handler.ServeHTTP(out, req)
		return out
	}
	infoReply := info()
	requireStatus(t, infoReply, 200, "")
	var infoBody struct {
		Library string `json:"library"`
	}
	if err := json.Unmarshal(infoReply.Body.Bytes(), &infoBody); err != nil || infoBody.Library != library {
		t.Fatalf("invalid pairing info %q: %v", infoReply.Body.String(), err)
	}
	packet := `{"protocol":"personal-invitation-v1","nonce":"AAAAAAAAAAAAAAAA","body":"AAAAAAAAAAAAAAAAAAAAAA=="}`
	redeem := func(value string) *httptest.ResponseRecorder {
		req := httptest.NewRequest("POST", fixtureOrigin+prefix+"/api/pair/redeem",
			strings.NewReader(`{"packet":`+value+`}`))
		req.Header.Set("Content-Type", "application/json")
		out := httptest.NewRecorder()
		handler.ServeHTTP(out, req)
		return out
	}
	issued := redeem(packet)
	requireStatus(t, issued, 200, "")
	var pairing struct {
		Token   string          `json:"token"`
		Library string          `json:"library"`
		Reply   json.RawMessage `json:"reply"`
	}
	if err := json.Unmarshal(issued.Body.Bytes(), &pairing); err != nil || !validToken(pairing.Token) ||
		pairing.Library != library || string(pairing.Reply) != packet {
		t.Fatalf("invalid pairing reply %q: %v", issued.Body.String(), err)
	}
	if joinCalls != 1 {
		t.Fatalf("pairing did not forward exactly one join, got %d", joinCalls)
	}
	if ask("GET", "health", pairing.Token, "") != 200 || calls[len(calls)-1] != "/personal/health" {
		t.Fatal("Pairing token did not reach the paired desktop")
	}
	replayed := redeem(packet)
	requireStatus(t, replayed, 200, "")
	var again struct {
		Token string `json:"token"`
	}
	if err := json.Unmarshal(replayed.Body.Bytes(), &again); err != nil || again.Token != pairing.Token || joinCalls != 1 {
		t.Fatal("Pairing retry changed the relay token or forwarded again")
	}
	if status := redeem(`{"bad":true}`); status.Code != 400 || joinCalls != 1 {
		t.Fatal("Malformed pairing packet was forwarded")
	}
	rejectJoin = true
	rejected := redeem(`{"protocol":"personal-invitation-v1","nonce":"BBBBBBBBBBBBBBBB","body":"AAAAAAAAAAAAAAAAAAAAAA=="}`)
	if rejected.Code != 400 || joinCalls != 2 {
		t.Fatalf("Desktop rejection returned %d, joins=%d", rejected.Code, joinCalls)
	}
	rejectJoin = false
	for _, route := range syncRoutes[1:] {
		packet := `{"protocol":"` + route.protocol + `","nonce":"AAAAAAAAAAAAAAAA","body":"AAAAAAAAAAAAAAAAAAAAAA=="}`
		if status := ask("POST", route.name, token, packet); status != 200 || calls[len(calls)-1] != route.upstream {
			t.Fatalf("%s returned %d", route.name, status)
		}
	}
	if ask("POST", "join", token, `{"unsealed":true}`) != 400 || ask("POST", "pair", token, "{}") != 404 {
		t.Fatal("Expected envelope/route rejection")
	}
	currentLibrary = "5e55b479-1651-4cb1-b7d4-da98d452beff"
	if ask("POST", "control", token, `{}`) != 409 || calls[len(calls)-1] != "/personal/health" {
		t.Fatal("Unexpected library was used")
	}
	if err = db.revokeSession(token, "device"); err != nil {
		t.Fatal(err)
	}
	if ask("GET", "health", token, "") != 401 {
		t.Fatal("Revoked session still usable")
	}
}
