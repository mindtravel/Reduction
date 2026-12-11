package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"time"
)

const (
	// maxRelayChunk is the most bytes one update/file response may carry. The
	// phone loops with Range requests to fetch the rest.
	maxRelayChunk  = 8 << 20
	chunkTimeout   = 30 * time.Second
	syncTimeout    = 70 * time.Second
	manifestLimit  = 2 << 20
	desktopTimeout = 700 * time.Millisecond
)

type syncRoute struct {
	name, method, upstream string
	limit                  int64
}

var syncRoutes = []syncRoute{
	{"health", "GET", "/personal/health", 4096},
	{"exchange", "POST", "/personal/exchange", 64 << 20},
	{"parts", "POST", "/personal/parts", 2 << 20},
	{"control", "POST", "/control/exchange", 17 << 20},
}

type desktopSyncConfig struct {
	Library   string `json:"library"`
	Port      int    `json:"port"`
	TokenFile string `json:"tokenFile"`
}

var libraryIDPattern = regexp.MustCompile(`^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$`)
var relayTokenPattern = regexp.MustCompile(`^[a-fA-F0-9]{64}$`)

type desktopRelay struct {
	library string
	base    string
	token   string
	client  *http.Client
}

func (d *desktopRelay) online() bool {
	host := strings.TrimPrefix(d.base, "http://")
	conn, err := net.DialTimeout("tcp", host, desktopTimeout)
	if err != nil {
		return false
	}
	_ = conn.Close()
	return true
}

func (d *desktopRelay) request(ctx context.Context, method, path string, body io.Reader) (*http.Request, error) {
	req, err := http.NewRequestWithContext(ctx, method, d.base+path, body)
	if err != nil {
		return nil, err
	}
	req.Header.Set("X-Reduction", "1")
	return req, nil
}

func (d *desktopRelay) join(ctx context.Context, packet []byte) ([]byte, int) {
	ctx, cancel := context.WithTimeout(ctx, syncTimeout)
	defer cancel()
	req, err := d.request(ctx, "POST", "/personal/join", bytes.NewReader(packet))
	if err != nil {
		return nil, http.StatusServiceUnavailable
	}
	req.Header.Set("Content-Type", "application/json")
	resp, err := d.client.Do(req)
	if err != nil {
		return nil, http.StatusServiceUnavailable
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusBadRequest || resp.StatusCode == http.StatusUnauthorized || resp.StatusCode == http.StatusForbidden {
		return nil, http.StatusBadRequest
	}
	if resp.StatusCode != http.StatusOK {
		return nil, http.StatusServiceUnavailable
	}
	reply, err := io.ReadAll(io.LimitReader(resp.Body, 4097))
	if err != nil || len(reply) == 0 || len(reply) > 4096 {
		return nil, http.StatusBadGateway
	}
	return reply, http.StatusOK
}

func (d *desktopRelay) exchange(ctx context.Context, route syncRoute, body []byte, authorization string) ([]byte, int) {
	ctx, cancel := context.WithTimeout(ctx, syncTimeout)
	defer cancel()
	req, err := d.request(ctx, route.method, route.upstream, bytes.NewReader(body))
	if err != nil {
		return nil, http.StatusServiceUnavailable
	}
	if authorization != "" {
		req.Header.Set("Authorization", authorization)
	}
	if route.method == "POST" {
		req.Header.Set("Content-Type", "application/json")
	}
	resp, err := d.client.Do(req)
	if err != nil {
		return nil, http.StatusServiceUnavailable
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, http.StatusBadGateway
	}
	data, err := io.ReadAll(io.LimitReader(resp.Body, route.limit+1))
	if err != nil || int64(len(data)) > route.limit {
		return nil, http.StatusBadGateway
	}
	return data, http.StatusOK
}

func (s *relayService) configureSync(path string) error {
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
		return errors.New("invalid desktop relay configuration")
	}
	if !libraryIDPattern.MatchString(cfg.Library) || cfg.Port < 1024 || cfg.Port > 65535 || !filepath.IsAbs(cfg.TokenFile) {
		return errors.New("invalid library or local tunnel settings")
	}
	info, err := os.Lstat(cfg.TokenFile)
	if err != nil || !info.Mode().IsRegular() || info.Mode().Perm()&0027 != 0 || info.Size() > 128 {
		return errors.New("expected private relay token file")
	}
	raw, err := os.ReadFile(cfg.TokenFile)
	if err != nil {
		return err
	}
	token := strings.TrimSpace(string(raw))
	if !relayTokenPattern.MatchString(token) {
		return errors.New("invalid relay token format")
	}
	transport := &http.Transport{
		DialContext:           (&net.Dialer{Timeout: 4 * time.Second}).DialContext,
		ResponseHeaderTimeout: 15 * time.Second,
		MaxIdleConnsPerHost:   4,
		IdleConnTimeout:       30 * time.Second,
		DisableCompression:    true,
	}
	desktop := &desktopRelay{
		library: cfg.Library,
		base:    "http://127.0.0.1:" + strconv.Itoa(cfg.Port),
		token:   token,
		client: &http.Client{
			Transport:     transport,
			CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
		},
	}
	s.desktop = desktop
	s.pairing = newPairingRegistry(cfg.Library)
	return nil
}

func bearerToken(r *http.Request) string {
	scheme, value, found := strings.Cut(r.Header.Get("Authorization"), " ")
	if !found || !strings.EqualFold(scheme, "Bearer") {
		return ""
	}
	return strings.TrimSpace(value)
}

func (s *relayService) authorize(r *http.Request) (string, int) {
	if s.desktop == nil {
		return "", http.StatusServiceUnavailable
	}
	digest, ok := credentialDigest(bearerToken(r))
	if !ok {
		return "", http.StatusUnauthorized
	}
	phone, found, err := s.db.phoneByDigest(s.desktop.library, digest)
	if err != nil {
		return "", http.StatusServiceUnavailable
	}
	if !found {
		return "", http.StatusUnauthorized
	}
	return phone, http.StatusOK
}

func (s *relayService) desktopCaller(r *http.Request) bool {
	return s.desktop != nil && constantStringEqual(bearerToken(r), s.desktop.token)
}

func (s *relayService) sync(w http.ResponseWriter, r *http.Request) {
	route, ok := syncRouteNamed(r.URL.Path)
	if !ok {
		problem(w, http.StatusNotFound, "not_found")
		return
	}
	if _, status := s.authorize(r); status != http.StatusOK {
		problem(w, status, authCode(status))
		return
	}
	if !s.desktop.online() {
		problem(w, http.StatusServiceUnavailable, "computer_offline")
		return
	}
	var body []byte
	if route.method == "POST" {
		var err error
		body, err = io.ReadAll(http.MaxBytesReader(w, r.Body, route.limit))
		if err != nil {
			problem(w, http.StatusRequestEntityTooLarge, "packet_too_large")
			return
		}
	}
	data, status := s.desktop.exchange(r.Context(), route, body, r.Header.Get("Authorization"))
	if status != http.StatusOK {
		if status == http.StatusServiceUnavailable {
			problem(w, status, "computer_offline")
		} else {
			problem(w, status, "computer_rejected")
		}
		return
	}
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write(data)
}

func syncRouteNamed(path string) (syncRoute, bool) {
	for _, route := range syncRoutes {
		if path == prefix+"/api/sync/"+route.name {
			return route, true
		}
	}
	return syncRoute{}, false
}

func authCode(status int) string {
	if status == http.StatusUnauthorized {
		return "not_paired"
	}
	return "service_busy"
}

func (s *relayService) manifest(w http.ResponseWriter, r *http.Request) {
	if _, status := s.authorize(r); status != http.StatusOK {
		problem(w, status, authCode(status))
		return
	}
	if !s.desktop.online() {
		problem(w, http.StatusServiceUnavailable, "computer_offline")
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), syncTimeout)
	defer cancel()
	req, err := s.desktop.request(ctx, "GET", "/update/manifest", nil)
	if err != nil {
		problem(w, http.StatusServiceUnavailable, "computer_offline")
		return
	}
	req.Header.Set("Authorization", r.Header.Get("Authorization"))
	resp, err := s.desktop.client.Do(req)
	if err != nil {
		problem(w, http.StatusServiceUnavailable, "computer_offline")
		return
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		problem(w, http.StatusBadGateway, "computer_rejected")
		return
	}
	data, err := io.ReadAll(io.LimitReader(resp.Body, manifestLimit+1))
	if err != nil || len(data) > manifestLimit {
		problem(w, http.StatusBadGateway, "computer_rejected")
		return
	}
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write(data)
}

type byteRange struct {
	start, end int64
	hasEnd     bool
}

func parseByteRange(value string) (byteRange, bool) {
	if value == "" {
		return byteRange{}, true
	}
	rest, ok := strings.CutPrefix(value, "bytes=")
	if !ok || strings.Contains(rest, ",") {
		return byteRange{}, false
	}
	first, last, ok := strings.Cut(rest, "-")
	if !ok || first == "" {
		return byteRange{}, false
	}
	start, err := strconv.ParseInt(first, 10, 64)
	if err != nil || start < 0 {
		return byteRange{}, false
	}
	result := byteRange{start: start}
	if last == "" {
		return result, true
	}
	end, err := strconv.ParseInt(last, 10, 64)
	if err != nil || end < start {
		return byteRange{}, false
	}
	result.end, result.hasEnd = end, true
	return result, true
}

func parseContentRange(value string) (start, end, total int64, ok bool) {
	rest, found := strings.CutPrefix(value, "bytes ")
	if !found {
		return 0, 0, 0, false
	}
	span, size, found := strings.Cut(rest, "/")
	if !found {
		return 0, 0, 0, false
	}
	first, last, found := strings.Cut(span, "-")
	if !found {
		return 0, 0, 0, false
	}
	start, err := strconv.ParseInt(first, 10, 64)
	if err != nil || start < 0 {
		return 0, 0, 0, false
	}
	end, err = strconv.ParseInt(last, 10, 64)
	if err != nil || end < start {
		return 0, 0, 0, false
	}
	total = -1
	if size != "*" {
		total, err = strconv.ParseInt(size, 10, 64)
		if err != nil || total <= end {
			return 0, 0, 0, false
		}
	}
	return start, end, total, true
}

type chunkWriter struct {
	w       http.ResponseWriter
	control *http.ResponseController
}

func (c *chunkWriter) Write(p []byte) (int, error) {
	_ = c.control.SetWriteDeadline(time.Now().Add(chunkTimeout))
	return c.w.Write(p)
}

func (s *relayService) updateFile(w http.ResponseWriter, r *http.Request) {
	if _, status := s.authorize(r); status != http.StatusOK {
		problem(w, status, authCode(status))
		return
	}
	if !s.desktop.online() {
		problem(w, http.StatusServiceUnavailable, "computer_offline")
		return
	}
	requested, ok := parseByteRange(r.Header.Get("Range"))
	if !ok {
		problem(w, http.StatusRequestedRangeNotSatisfiable, "invalid_range")
		return
	}
	last := requested.start + maxRelayChunk - 1
	if requested.hasEnd && requested.end < last {
		last = requested.end
	}
	path := "/update/file?" + r.URL.RawQuery
	req, err := s.desktop.request(r.Context(), "GET", path, nil)
	if err != nil {
		problem(w, http.StatusServiceUnavailable, "computer_offline")
		return
	}
	req.Header.Set("Range", fmt.Sprintf("bytes=%d-%d", requested.start, last))
	req.Header.Set("Authorization", r.Header.Get("Authorization"))
	resp, err := s.desktop.client.Do(req)
	if err != nil {
		problem(w, http.StatusServiceUnavailable, "computer_offline")
		return
	}
	defer resp.Body.Close()
	switch resp.StatusCode {
	case http.StatusPartialContent:
		first, finish, total, ok := parseContentRange(resp.Header.Get("Content-Range"))
		if !ok || first != requested.start {
			problem(w, http.StatusBadGateway, "range_mismatch")
			return
		}
		if finish-first+1 > maxRelayChunk {
			finish = first + maxRelayChunk - 1
		}
		copyDownloadHeaders(w, resp.Header)
		w.Header().Set("Content-Range", contentRange(first, finish, total))
		w.Header().Set("Content-Length", strconv.FormatInt(finish-first+1, 10))
		w.WriteHeader(http.StatusPartialContent)
		_ = serveChunk(w, resp.Body, finish-first+1)
	case http.StatusOK:
		total := resp.ContentLength
		if total >= 0 && requested.start >= total {
			w.Header().Set("Content-Range", fmt.Sprintf("bytes */%d", total))
			w.WriteHeader(http.StatusRequestedRangeNotSatisfiable)
			return
		}
		if requested.start > 0 {
			if _, err := io.CopyN(io.Discard, resp.Body, requested.start); err != nil {
				problem(w, http.StatusBadGateway, "range_mismatch")
				return
			}
		}
		finish := requested.start + maxRelayChunk - 1
		if total >= 0 && finish >= total {
			finish = total - 1
		}
		copyDownloadHeaders(w, resp.Header)
		w.Header().Set("Content-Range", contentRange(requested.start, finish, total))
		w.Header().Set("Content-Length", strconv.FormatInt(finish-requested.start+1, 10))
		w.WriteHeader(http.StatusPartialContent)
		_ = serveChunk(w, resp.Body, finish-requested.start+1)
	case http.StatusRequestedRangeNotSatisfiable:
		if value := resp.Header.Get("Content-Range"); value != "" {
			w.Header().Set("Content-Range", value)
		}
		w.WriteHeader(http.StatusRequestedRangeNotSatisfiable)
	default:
		problem(w, http.StatusBadGateway, "computer_rejected")
	}
}

func serveChunk(w http.ResponseWriter, body io.Reader, length int64) error {
	writer := &chunkWriter{w: w, control: http.NewResponseController(w)}
	_ = writer.control.SetWriteDeadline(time.Now().Add(chunkTimeout))
	_, err := io.CopyN(writer, body, length)
	return err
}

func copyDownloadHeaders(w http.ResponseWriter, header http.Header) {
	for _, name := range []string{"Content-Type", "ETag", "Last-Modified", "Accept-Ranges"} {
		if value := header.Get(name); value != "" {
			w.Header().Set(name, value)
		}
	}
}

func contentRange(start, end, total int64) string {
	size := "*"
	if total >= 0 {
		size = strconv.FormatInt(total, 10)
	}
	return fmt.Sprintf("bytes %d-%d/%s", start, end, size)
}

func (s *relayService) allow(w http.ResponseWriter, r *http.Request) {
	if !s.desktopCaller(r) {
		problem(w, http.StatusUnauthorized, "not_paired")
		return
	}
	var input struct {
		Phone string `json:"phone"`
		Hash  string `json:"credentialDigest"`
	}
	if !parseJSON(w, r, &input) {
		return
	}
	if input.Phone == "" || len(input.Phone) > 256 || !lowercaseHex64.MatchString(input.Hash) {
		problem(w, http.StatusBadRequest, "invalid_request")
		return
	}
	if err := s.db.allowPhone(input.Phone, s.desktop.library, input.Hash); err != nil {
		problem(w, http.StatusServiceUnavailable, "service_busy")
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func (s *relayService) revoke(w http.ResponseWriter, r *http.Request) {
	if !s.desktopCaller(r) {
		problem(w, http.StatusUnauthorized, "not_paired")
		return
	}
	var input struct {
		Phone string `json:"phone"`
	}
	if !parseJSON(w, r, &input) {
		return
	}
	if input.Phone == "" || len(input.Phone) > 256 {
		problem(w, http.StatusBadRequest, "invalid_request")
		return
	}
	if err := s.db.revokePhone(input.Phone); err != nil {
		problem(w, http.StatusServiceUnavailable, "service_busy")
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func decodeJoin(value string) ([]byte, bool) {
	raw, err := base64.StdEncoding.DecodeString(value)
	if err != nil {
		raw, err = base64.RawStdEncoding.DecodeString(value)
	}
	if err != nil || len(raw) == 0 || len(raw) > 4096 {
		return nil, false
	}
	return raw, true
}
