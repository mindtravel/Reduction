package main

import (
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"log"
	"mime"
	"net/http"
	"strings"
	"sync"

	bolt "go.etcd.io/bbolt"
)

const (
	clientVersionError = "client_version_too_old"
	clientVersionText  = "版本过旧，请同时升级电脑、服务器和手机上的 Reduction"
)

type relayService struct {
	db           *store
	library      string
	desktopToken string
	mu           sync.Mutex
	tunnel       *relayTunnel
	pending      map[string]chan tunnelResult
}

func newRelayService(db *store) *relayService {
	return &relayService{db: db, pending: make(map[string]chan tunnelResult)}
}

func (s *relayService) handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET "+prefix+"/healthz", s.healthz)
	mux.HandleFunc("GET "+prefix+"/api/pair/info", s.pairInfo)
	mux.HandleFunc("POST "+prefix+"/api/pair/redeem", s.pairRedeem)
	mux.HandleFunc("GET "+prefix+"/api/personal/health", s.syncRoute("GET", "/personal/health", "", 4096))
	mux.HandleFunc("POST "+prefix+"/api/personal/join", s.syncRoute("POST", "/personal/join", "personal-invitation-v1", 4096))
	mux.HandleFunc("POST "+prefix+"/api/personal/exchange", s.syncRoute("POST", "/personal/exchange", "personal-catalog-v1", 64<<20))
	mux.HandleFunc("POST "+prefix+"/api/personal/parts", s.syncRoute("POST", "/personal/parts", "personal-original-v1", 2<<20))
	mux.HandleFunc("POST "+prefix+"/api/control/exchange", s.syncRoute("POST", "/control/exchange", "workspace-control-sealed-v1", 17<<20))
	mux.HandleFunc("GET "+prefix+"/api/update/manifest", s.updateRoute("/update/manifest"))
	mux.HandleFunc("GET "+prefix+"/api/update/file", s.updateRoute("/update/file"))
	mux.HandleFunc(prefix+"/desktop/tunnel", s.tunnelHandler)
	mux.HandleFunc(prefix, func(w http.ResponseWriter, r *http.Request) { problem(w, http.StatusNotFound, "not_found") })
	mux.HandleFunc(accountPrefix, s.oldClient)
	mux.HandleFunc(accountPrefix+"/", s.oldClient)
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) { problem(w, http.StatusNotFound, "not_found") })

	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("Referrer-Policy", "no-referrer")
		w.Header().Set("X-Content-Type-Options", "nosniff")
		isNew := r.URL.Path == prefix+"/healthz" || strings.HasPrefix(r.URL.Path, prefix+"/api/") ||
			r.URL.Path == prefix+"/desktop/tunnel"
		if isNew && r.URL.Path != prefix+"/healthz" && r.Header.Get(relayVersionHeader) != relayProtocol {
			s.oldClient(w, r)
			return
		}
		mux.ServeHTTP(w, r)
	})
}

func (s *relayService) oldClient(w http.ResponseWriter, _ *http.Request) {
	problemText(w, http.StatusUpgradeRequired, clientVersionError, clientVersionText)
}

func sendJSON(w http.ResponseWriter, status int, data any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(data)
}

func problem(w http.ResponseWriter, status int, code string) {
	sendJSON(w, status, map[string]string{"error": code})
}

func problemText(w http.ResponseWriter, status int, code, message string) {
	sendJSON(w, status, map[string]string{"error": code, "message": message})
}

func parseJSON(w http.ResponseWriter, r *http.Request, limit int64, output any) bool {
	media, _, err := mime.ParseMediaType(r.Header.Get("Content-Type"))
	if err != nil || media != "application/json" {
		problem(w, http.StatusUnsupportedMediaType, "invalid_content_type")
		return false
	}
	decoder := json.NewDecoder(http.MaxBytesReader(w, r.Body, limit))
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

func bearer(r *http.Request) string {
	header := r.Header.Get("Authorization")
	scheme, value, found := strings.Cut(header, " ")
	if !found || !strings.EqualFold(scheme, "Bearer") || !validToken(value) {
		return ""
	}
	return value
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
	if !s.desktopConfigured() {
		problem(w, http.StatusServiceUnavailable, "desktop_unavailable")
		return
	}
	sendJSON(w, http.StatusOK, map[string]string{"library": s.library})
}

func (s *relayService) pairRedeem(w http.ResponseWriter, r *http.Request) {
	if !s.desktopConfigured() {
		problem(w, http.StatusServiceUnavailable, "desktop_unavailable")
		return
	}
	var input struct {
		Packet json.RawMessage `json:"packet"`
	}
	if !parseJSON(w, r, 8192, &input) {
		return
	}
	if len(input.Packet) == 0 || len(input.Packet) > 4096 || !syncEnvelope(input.Packet, "personal-invitation-v1") {
		problem(w, http.StatusBadRequest, "invalid_pairing_packet")
		return
	}
	headers := map[string]string{"X-Reduction": "1", "Content-Type": "application/json"}
	result, err := s.forward(r.Context(), "POST", "/personal/join", headers, input.Packet, desktopRequestLimit)
	if err != nil {
		if errors.Is(err, errDesktopUnavailable) || errors.Is(err, errDesktopTimeout) {
			problem(w, http.StatusServiceUnavailable, "desktop_unavailable")
		} else {
			problem(w, http.StatusGatewayTimeout, "desktop_unavailable")
		}
		return
	}
	if result.status != http.StatusOK {
		if result.status == http.StatusBadRequest || result.status == http.StatusUnauthorized || result.status == http.StatusForbidden {
			problem(w, http.StatusBadRequest, "invalid_pairing_code")
		} else {
			problem(w, http.StatusBadGateway, "desktop_exchange_failed")
		}
		return
	}
	if len(result.body) > 4096 || !syncEnvelope(result.body, "personal-invitation-v1") {
		problem(w, http.StatusBadGateway, "desktop_exchange_failed")
		return
	}
	sendJSON(w, http.StatusOK, map[string]any{
		"library": s.library,
		"reply":   json.RawMessage(result.body),
	})
}

func (s *relayService) syncRoute(method, target, protocol string, limit int64) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if !s.desktopConfigured() {
			problem(w, http.StatusServiceUnavailable, "desktop_unavailable")
			return
		}
		headers := map[string]string{"X-Reduction": "1"}
		if target != "/personal/join" {
			credential := bearer(r)
			if credential == "" || !s.db.phoneAllowed(credential) {
				problem(w, http.StatusUnauthorized, "not_authenticated")
				return
			}
			headers["Authorization"] = "Bearer " + credential
		}
		var body []byte
		if method == "POST" {
			ct, _, err := mime.ParseMediaType(r.Header.Get("Content-Type"))
			if err != nil || ct != "application/json" {
				problem(w, http.StatusUnsupportedMediaType, "invalid_content_type")
				return
			}
			body, err = io.ReadAll(http.MaxBytesReader(w, r.Body, limit))
			if err != nil {
				problem(w, http.StatusRequestEntityTooLarge, "packet_too_large")
				return
			}
			if !syncEnvelope(body, protocol) {
				problem(w, http.StatusBadRequest, "invalid_sync_packet")
				return
			}
			headers["Content-Type"] = "application/json"
		}
		result, err := s.forward(r.Context(), method, target, headers, body, desktopRequestLimit)
		if err != nil {
			problem(w, http.StatusServiceUnavailable, "desktop_unavailable")
			return
		}
		if result.status == http.StatusOK && method == "POST" && !syncEnvelope(result.body, protocol) {
			problem(w, http.StatusBadGateway, "desktop_exchange_failed")
			return
		}
		if result.status == http.StatusOK && target == "/personal/health" {
			var health struct {
				Protocol string `json:"protocol"`
				Library  string `json:"library"`
			}
			if json.Unmarshal(result.body, &health) != nil || health.Protocol != "personal-library-v3" || health.Library == "" {
				problem(w, http.StatusBadGateway, "desktop_exchange_failed")
				return
			}
		}
		log.Printf("relay %s %s -> %d (%d bytes)", method, target, result.status, len(result.body))
		w.Header().Set("Content-Type", "application/json; charset=utf-8")
		w.WriteHeader(result.status)
		_, _ = w.Write(result.body)
	}
}

func (s *relayService) updateRoute(target string) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if !s.desktopConfigured() {
			problem(w, http.StatusServiceUnavailable, "desktop_unavailable")
			return
		}
		credential := bearer(r)
		if credential == "" || !s.db.phoneAllowed(credential) {
			problem(w, http.StatusUnauthorized, "not_authenticated")
			return
		}
		path := target
		if r.URL.RawQuery != "" {
			path += "?" + r.URL.RawQuery
		}
		headers := map[string]string{"X-Reduction": "1", "Authorization": "Bearer " + credential}
		if rangeHeader := r.Header.Get("Range"); rangeHeader != "" {
			headers["Range"] = rangeHeader
		}
		result, err := s.forward(r.Context(), "GET", path, headers, nil, desktopRequestLimit)
		if err != nil {
			problem(w, http.StatusServiceUnavailable, "desktop_unavailable")
			return
		}
		contentType := result.headers["Content-Type"]
		if contentType == "" {
			contentType = "application/octet-stream"
		}
		w.Header().Set("Content-Type", contentType)
		if value := result.headers["Content-Range"]; value != "" {
			w.Header().Set("Content-Range", value)
		}
		if value := result.headers["ETag"]; value != "" {
			w.Header().Set("ETag", value)
		}
		log.Printf("relay GET %s -> %d (%d bytes)", target, result.status, len(result.body))
		w.WriteHeader(result.status)
		if r.Method != "HEAD" {
			_, _ = w.Write(result.body)
		}
	}
}

func syncEnvelope(data []byte, protocol string) bool {
	var fields map[string]json.RawMessage
	if json.Unmarshal(data, &fields) != nil || len(fields) != 4 {
		return false
	}
	var label, nonce, body string
	var sequence int64
	if json.Unmarshal(fields["protocol"], &label) != nil || label != protocol ||
		json.Unmarshal(fields["sequence"], &sequence) != nil || sequence <= 0 ||
		json.Unmarshal(fields["nonce"], &nonce) != nil || json.Unmarshal(fields["body"], &body) != nil {
		return false
	}
	nonceBytes, err := base64.StdEncoding.DecodeString(nonce)
	if err != nil || len(nonceBytes) != 12 {
		return false
	}
	encoding := base64.StdEncoding
	if protocol == "personal-original-v1" {
		encoding = base64.URLEncoding
	}
	bodyBytes, err := encoding.DecodeString(body)
	return err == nil && len(bodyBytes) >= 16
}
