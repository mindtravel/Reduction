package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"mime"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"time"

	bolt "go.etcd.io/bbolt"
)

// The installed desktop relay still enforces the encrypted packet type and the desktop
// verifies its pairing key. This adapter only supplies transport to the configured account.
type syncRoute struct {
	name, method, upstream, protocol string
	limit                            int64
}

var syncRoutes = []syncRoute{
	{"health", "GET", "/personal/health", "personal-library-v3", 4096},
	{"join", "POST", "/personal/join", "personal-invitation-v1", 4096},
	{"exchange", "POST", "/personal/exchange", "personal-catalog-v1", 64 << 20},
	{"parts", "POST", "/personal/parts", "personal-original-v1", 2 << 20},
	{"control", "POST", "/control/exchange", "workspace-control-sealed-v1", 17 << 20},
}

type desktopSyncConfig struct {
	Owner     string `json:"owner"`
	Library   string `json:"library"`
	Port      int    `json:"port"`
	TokenFile string `json:"tokenFile"`
}

var libraryIDPattern = regexp.MustCompile(`^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$`)
var relayTokenPattern = regexp.MustCompile(`^[a-fA-F0-9]{64}$`)

type desktopJoin func(context.Context, []byte) ([]byte, int)

func (s *accountService) configureSync(path string) error {
	if path == "" {
		return nil
	}
	f, err := os.Open(path)
	if err != nil {
		return err
	}
	defer f.Close()
	var cfg desktopSyncConfig
	decoder := json.NewDecoder(io.LimitReader(f, 8192))
	decoder.DisallowUnknownFields()
	if decoder.Decode(&cfg) != nil || decoder.Decode(&struct{}{}) != io.EOF {
		return errors.New("invalid desktop sync configuration")
	}
	owner, ok := normalizeUsername(cfg.Owner)
	if !ok || owner != cfg.Owner || !libraryIDPattern.MatchString(cfg.Library) || cfg.Port < 1024 || cfg.Port > 65535 || !filepath.IsAbs(cfg.TokenFile) {
		return errors.New("invalid owner, desktop library or local relay settings")
	}
	info, err := os.Lstat(cfg.TokenFile)
	if err != nil || !info.Mode().IsRegular() || info.Mode().Perm()&0027 != 0 || info.Size() > 128 {
		return errors.New("expected private relay credential file")
	}
	raw, err := os.ReadFile(cfg.TokenFile)
	if err != nil {
		return err
	}
	key := strings.TrimSpace(string(raw))
	if !relayTokenPattern.MatchString(key) {
		return errors.New("invalid relay credential format")
	}
	base := "http://127.0.0.1:" + strconv.Itoa(cfg.Port)
	client := &http.Client{Timeout: 65 * time.Second, Transport: &http.Transport{
		DialContext: (&net.Dialer{Timeout: 4 * time.Second}).DialContext, MaxIdleConnsPerHost: 4, IdleConnTimeout: 30 * time.Second,
	}, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	mux := http.NewServeMux()
	slots := make(chan struct{}, 4)
	forwardJoin := func(ctx context.Context, packet []byte) ([]byte, int) {
		select {
		case slots <- struct{}{}:
			defer func() { <-slots }()
		default:
			return nil, http.StatusServiceUnavailable
		}
		req, err := http.NewRequestWithContext(ctx, "POST", base+"/personal/join", bytes.NewReader(packet))
		if err != nil {
			return nil, http.StatusServiceUnavailable
		}
		req.Header.Set("X-Reduction", "1")
		req.Header.Set("Authorization", "Bearer "+key)
		req.Header.Set("Content-Type", "application/json")
		resp, err := client.Do(req)
		if err != nil {
			return nil, http.StatusServiceUnavailable
		}
		defer resp.Body.Close()
		data, err := io.ReadAll(io.LimitReader(resp.Body, 4097))
		if err != nil || len(data) > 4096 {
			return nil, http.StatusBadGateway
		}
		return data, resp.StatusCode
	}
	for _, entry := range syncRoutes {
		route := entry
		mux.HandleFunc(route.method+" "+prefix+"/api/sync/"+route.name, func(w http.ResponseWriter, r *http.Request) {
			if !s.clientOrigin(w, r) {
				return
			}
			token, kind := authToken(r)
			if token == "" || kind != "device" {
				problem(w, 401, "not_authenticated")
				return
			}
			paired := false
			record, err := s.db.session(token, "device", s.now().Unix())
			if errors.Is(err, errUnauthenticated) && s.pairing != nil && s.pairing.valid(token, s.now()) {
				paired = true
			} else if errors.Is(err, errUnauthenticated) {
				problem(w, 401, "not_authenticated")
				return
			} else if err != nil {
				problem(w, 503, "service_busy")
				return
			}
			if !paired && record.Account.Username != cfg.Owner {
				problem(w, 403, "desktop_not_linked")
				return
			}
			if !paired {
				// A recreated username must not silently acquire an earlier owner's desktop.
				err = s.db.write(func(tx *bolt.Tx) error {
					b, err := tx.CreateBucketIfNotExists([]byte("desktop-library-owners"))
					if err != nil {
						return err
					}
					old := b.Get([]byte(cfg.Library))
					if old == nil {
						return b.Put([]byte(cfg.Library), []byte(record.Account.ID))
					}
					if string(old) != record.Account.ID {
						return errUnauthenticated
					}
					return nil
				})
				if errors.Is(err, errUnauthenticated) {
					problem(w, 403, "desktop_not_linked")
					return
				}
				if err != nil {
					problem(w, 503, "service_busy")
					return
				}
			}
			select {
			case slots <- struct{}{}:
				defer func() { <-slots }()
			default:
				problem(w, 503, "desktop_busy")
				return
			}
			exchange := func(method, path string, body []byte, limit int64) ([]byte, int) {
				req, err := http.NewRequestWithContext(r.Context(), method, base+path, bytes.NewReader(body))
				if err != nil {
					return nil, 502
				}
				req.Header.Set("X-Reduction", "1")
				req.Header.Set("Authorization", "Bearer "+key)
				if method == "POST" {
					req.Header.Set("Content-Type", "application/json")
				}
				resp, err := client.Do(req)
				if err != nil {
					return nil, 503
				}
				defer resp.Body.Close()
				if resp.StatusCode != 200 {
					return nil, 502
				}
				data, err := io.ReadAll(io.LimitReader(resp.Body, limit+1))
				if err != nil || int64(len(data)) > limit {
					return nil, 502
				}
				return data, 200
			}
			health, status := exchange("GET", "/personal/health", nil, 4096)
			if status != 200 {
				problem(w, status, "desktop_unavailable")
				return
			}
			var identity struct {
				Protocol string `json:"protocol"`
				Library  string `json:"library"`
			}
			if json.Unmarshal(health, &identity) != nil || identity.Protocol != "personal-library-v3" || identity.Library != cfg.Library {
				problem(w, 409, "desktop_library_changed")
				return
			}
			data := health
			if route.method == "POST" {
				ct, _, _ := mime.ParseMediaType(r.Header.Get("Content-Type"))
				if ct != "application/json" {
					problem(w, 415, "invalid_content_type")
					return
				}
				body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, route.limit))
				if err != nil {
					problem(w, 413, "packet_too_large")
					return
				}
				if !syncEnvelope(body, route.protocol) {
					problem(w, 400, "invalid_sync_packet")
					return
				}
				data, status = exchange(route.method, route.upstream, body, route.limit)
				if status != 200 || !syncEnvelope(data, route.protocol) {
					problem(w, 502, "desktop_exchange_failed")
					return
				}
			}
			w.Header().Set("Content-Type", "application/json; charset=utf-8")
			w.Write(data)
		})
	}
	s.pairing = newPairingRegistry(s.db, cfg.Library)
	s.joinDesktop = forwardJoin
	s.sync = mux
	return nil
}

func syncEnvelope(data []byte, protocol string) bool {
	var fields map[string]json.RawMessage
	if json.Unmarshal(data, &fields) != nil || len(fields) != 3 {
		return false
	}
	var label, nonce, body string
	return json.Unmarshal(fields["protocol"], &label) == nil && label == protocol &&
		json.Unmarshal(fields["nonce"], &nonce) == nil && len(nonce) == 16 &&
		json.Unmarshal(fields["body"], &body) == nil && len(body) >= 24
}

func (s *accountService) registerSync(mux *http.ServeMux) {
	if s.sync != nil {
		mux.Handle(prefix+"/api/sync/", s.sync)
		return
	}
	mux.HandleFunc(prefix+"/api/sync/", func(w http.ResponseWriter, r *http.Request) { problem(w, 503, "desktop_not_linked") })
}
