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
	// A desktop invitation code is redeemed once for a relay token. It is bound to the
	// configured library and does not need an account session.
	code := strings.Repeat("a1", 16)
	redeem := func(value string) *httptest.ResponseRecorder {
		req := httptest.NewRequest("POST", fixtureOrigin+prefix+"/api/pair/redeem", strings.NewReader(`{"code":"`+value+`"}`))
		req.Header.Set("Content-Type", "application/json")
		out := httptest.NewRecorder()
		handler.ServeHTTP(out, req)
		return out
	}
	issued := redeem(code)
	requireStatus(t, issued, 200, "")
	var pairing struct {
		Token   string `json:"token"`
		Library string `json:"library"`
	}
	if err := json.Unmarshal(issued.Body.Bytes(), &pairing); err != nil || !validToken(pairing.Token) || pairing.Library != library {
		t.Fatalf("invalid pairing reply %q: %v", issued.Body.String(), err)
	}
	if ask("GET", "health", pairing.Token, "") != 200 || calls[len(calls)-1] != "/personal/health" {
		t.Fatal("Pairing token did not reach the paired desktop")
	}
	replayed := redeem(code)
	requireStatus(t, replayed, 200, "")
	var again struct {
		Token string `json:"token"`
	}
	if err := json.Unmarshal(replayed.Body.Bytes(), &again); err != nil || again.Token != pairing.Token {
		t.Fatal("Pairing retry changed the relay token")
	}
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
