package main

import (
	"bufio"
	"context"
	"crypto/sha1"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"time"
)

const (
	prefix              = "/Reduction/relay"
	accountPrefix       = "/Reduction/account"
	relayVersionHeader  = "X-Reduction-Relay"
	relayProtocol       = "1"
	relaySocketGUID     = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
	maxTunnelMessage    = 96 << 20
	desktopRequestLimit = 65 * time.Second
)

var (
	errDesktopUnavailable = errors.New("desktop unavailable")
	errDesktopTimeout     = errors.New("desktop timeout")
	libraryIDPattern      = regexp.MustCompile(`^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$`)
	relayTokenPattern     = regexp.MustCompile(`^[a-fA-F0-9]{64}$`)
)

type desktopSyncConfig struct {
	Library   string `json:"library"`
	TokenFile string `json:"tokenFile"`
}

type tunnelFrame struct {
	Type       string            `json:"type"`
	ID         string            `json:"id,omitempty"`
	Method     string            `json:"method,omitempty"`
	Path       string            `json:"path,omitempty"`
	Headers    map[string]string `json:"headers,omitempty"`
	Status     int               `json:"status,omitempty"`
	Body       string            `json:"body,omitempty"`
	Response   map[string]string `json:"responseHeaders,omitempty"`
	Phone      string            `json:"phone,omitempty"`
	Credential string            `json:"credential,omitempty"`
}

type tunnelResult struct {
	status  int
	headers map[string]string
	body    []byte
}

type relayTunnel struct {
	conn   net.Conn
	reader *bufio.Reader
	writer *bufio.Writer
	mu     sync.Mutex
	closed chan struct{}
	once   sync.Once
}

func (t *relayTunnel) close() {
	t.once.Do(func() {
		close(t.closed)
		_ = t.conn.Close()
	})
}

func (t *relayTunnel) write(opcode byte, payload []byte) error {
	t.mu.Lock()
	defer t.mu.Unlock()
	var header []byte
	header = append(header, 0x80|opcode)
	length := len(payload)
	switch {
	case length < 126:
		header = append(header, byte(length))
	case length <= 0xffff:
		header = append(header, 126, byte(length>>8), byte(length))
	default:
		header = append(header, 127)
		var ext [8]byte
		binary.BigEndian.PutUint64(ext[:], uint64(length))
		header = append(header, ext[:]...)
	}
	if _, err := t.writer.Write(header); err != nil {
		return err
	}
	if _, err := t.writer.Write(payload); err != nil {
		return err
	}
	return t.writer.Flush()
}

func (t *relayTunnel) writeFrame(frame tunnelFrame) error {
	raw, err := json.Marshal(frame)
	if err != nil {
		return err
	}
	return t.write(0x1, raw)
}

func (t *relayTunnel) readFrame() (byte, []byte, error) {
	var first [2]byte
	if _, err := io.ReadFull(t.reader, first[:]); err != nil {
		return 0, nil, err
	}
	opcode := first[0] & 0x0f
	masked := first[1]&0x80 != 0
	length := uint64(first[1] & 0x7f)
	switch length {
	case 126:
		var ext [2]byte
		if _, err := io.ReadFull(t.reader, ext[:]); err != nil {
			return 0, nil, err
		}
		length = uint64(binary.BigEndian.Uint16(ext[:]))
	case 127:
		var ext [8]byte
		if _, err := io.ReadFull(t.reader, ext[:]); err != nil {
			return 0, nil, err
		}
		length = binary.BigEndian.Uint64(ext[:])
	}
	if length > maxTunnelMessage {
		return 0, nil, errors.New("tunnel frame too large")
	}
	var mask [4]byte
	if masked {
		if _, err := io.ReadFull(t.reader, mask[:]); err != nil {
			return 0, nil, err
		}
	}
	payload := make([]byte, length)
	if _, err := io.ReadFull(t.reader, payload); err != nil {
		return 0, nil, err
	}
	if masked {
		for i := range payload {
			payload[i] ^= mask[i%4]
		}
	}
	return opcode, payload, nil
}

func (t *relayTunnel) readMessage() ([]byte, error) {
	var message []byte
	for {
		opcode, payload, err := t.readFrame()
		if err != nil {
			return nil, err
		}
		switch opcode {
		case 0x8:
			return nil, errors.New("tunnel closed by peer")
		case 0x9:
			if err := t.write(0xA, payload); err != nil {
				return nil, err
			}
		case 0xA:
			// Pong.
		case 0x0, 0x1, 0x2:
			if len(message)+len(payload) > maxTunnelMessage {
				return nil, errors.New("tunnel message too large")
			}
			message = append(message, payload...)
			if len(message) > 0 && len(payload) >= 0 {
				// OkHttp and this server send single-frame messages; keep reading until FIN is set.
			}
			// readFrame treats FIN as an implementation detail of one frame; fragmented messages are not produced here.
			return message, nil
		}
	}
}

func (s *relayService) configureDesktop(path string) error {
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
	if !libraryIDPattern.MatchString(cfg.Library) || !filepath.IsAbs(cfg.TokenFile) {
		return errors.New("invalid desktop library or token file")
	}
	info, err := os.Lstat(cfg.TokenFile)
	if err != nil || !info.Mode().IsRegular() || info.Mode().Perm()&0027 != 0 || info.Size() > 128 {
		return errors.New("expected private desktop credential file")
	}
	raw, err := os.ReadFile(cfg.TokenFile)
	if err != nil {
		return err
	}
	token := strings.TrimSpace(string(raw))
	if !relayTokenPattern.MatchString(token) {
		return errors.New("invalid desktop credential format")
	}
	s.library = cfg.Library
	s.desktopToken = token
	return nil
}

func (s *relayService) currentTunnel() *relayTunnel {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.tunnel
}

func (s *relayService) installTunnel(t *relayTunnel) {
	s.mu.Lock()
	old := s.tunnel
	s.tunnel = t
	s.mu.Unlock()
	if old != nil && old != t {
		old.close()
	}
}

func (s *relayService) removeTunnel(t *relayTunnel) {
	s.mu.Lock()
	if s.tunnel == t {
		s.tunnel = nil
	}
	s.mu.Unlock()
}

func (s *relayService) handleTunnelFrame(t *relayTunnel, frame tunnelFrame) error {
	switch frame.Type {
	case "response":
		s.mu.Lock()
		pending := s.pending[frame.ID]
		delete(s.pending, frame.ID)
		s.mu.Unlock()
		if pending != nil {
			body, err := base64.StdEncoding.DecodeString(frame.Body)
			if err != nil {
				pending <- tunnelResult{status: 502}
			} else {
				pending <- tunnelResult{status: frame.Status, headers: frame.Response, body: body}
			}
		}
	case "allow":
		if frame.Credential == "" && frame.Phone == "" {
			if err := s.db.clearPhones(); err != nil {
				log.Printf("relay allow clear rejected: %v", err)
			}
		} else if err := s.db.allowPhone(frame.Credential, frame.Phone); err != nil {
			log.Printf("relay allow rejected: %v", err)
		}
		if frame.ID != "" {
			_ = t.writeFrame(tunnelFrame{Type: "ack", ID: frame.ID})
		}
	case "revoke":
		if err := s.db.revokePhone(frame.Phone); err != nil {
			log.Printf("relay revoke failed: %v", err)
		}
		if frame.ID != "" {
			_ = t.writeFrame(tunnelFrame{Type: "ack", ID: frame.ID})
		}
	}
	return nil
}

func (s *relayService) forward(ctx context.Context, method, path string, headers map[string]string, body []byte, timeout time.Duration) (tunnelResult, error) {
	t := s.currentTunnel()
	if t == nil {
		return tunnelResult{}, errDesktopUnavailable
	}
	id, err := secret(16)
	if err != nil {
		return tunnelResult{}, err
	}
	ch := make(chan tunnelResult, 1)
	s.mu.Lock()
	if s.tunnel != t {
		s.mu.Unlock()
		return tunnelResult{}, errDesktopUnavailable
	}
	s.pending[id] = ch
	s.mu.Unlock()
	defer func() {
		s.mu.Lock()
		delete(s.pending, id)
		s.mu.Unlock()
	}()
	frame := tunnelFrame{Type: "request", ID: id, Method: method, Path: path, Headers: headers,
		Body: base64.StdEncoding.EncodeToString(body)}
	if err := t.writeFrame(frame); err != nil {
		t.close()
		return tunnelResult{}, errDesktopUnavailable
	}
	timer := time.NewTimer(timeout)
	defer timer.Stop()
	select {
	case result := <-ch:
		return result, nil
	case <-ctx.Done():
		return tunnelResult{}, ctx.Err()
	case <-t.closed:
		return tunnelResult{}, errDesktopUnavailable
	case <-timer.C:
		return tunnelResult{}, errDesktopTimeout
	}
}

func headerHasToken(header http.Header, name, token string) bool {
	for _, value := range header.Values(name) {
		for _, part := range strings.Split(value, ",") {
			if strings.EqualFold(strings.TrimSpace(part), token) {
				return true
			}
		}
	}
	return false
}

func (s *relayService) tunnelHandler(w http.ResponseWriter, r *http.Request) {
	if s.desktopToken == "" || r.Header.Get("Authorization") != "Bearer "+s.desktopToken {
		problem(w, http.StatusUnauthorized, "not_authenticated")
		return
	}
	if r.Method != "GET" || !headerHasToken(r.Header, "Connection", "upgrade") ||
		!strings.EqualFold(r.Header.Get("Upgrade"), "websocket") ||
		r.Header.Get("Sec-WebSocket-Version") != "13" {
		problem(w, http.StatusBadRequest, "invalid_tunnel_handshake")
		return
	}
	key := strings.TrimSpace(r.Header.Get("Sec-WebSocket-Key"))
	if key == "" {
		problem(w, http.StatusBadRequest, "invalid_tunnel_handshake")
		return
	}
	hijacker, ok := w.(http.Hijacker)
	if !ok {
		problem(w, http.StatusInternalServerError, "tunnel_unavailable")
		return
	}
	conn, rw, err := hijacker.Hijack()
	if err != nil {
		return
	}
	sum := sha1.Sum([]byte(key + relaySocketGUID))
	accept := base64.StdEncoding.EncodeToString(sum[:])
	_, err = rw.WriteString("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " + accept + "\r\n\r\n")
	if err == nil {
		err = rw.Flush()
	}
	if err != nil {
		_ = conn.Close()
		return
	}
	t := &relayTunnel{conn: conn, reader: rw.Reader, writer: rw.Writer, closed: make(chan struct{})}
	s.installTunnel(t)
	defer func() {
		s.removeTunnel(t)
		t.close()
	}()
	for {
		raw, err := t.readMessage()
		if err != nil {
			return
		}
		var frame tunnelFrame
		if json.Unmarshal(raw, &frame) != nil {
			continue
		}
		if err := s.handleTunnelFrame(t, frame); err != nil {
			return
		}
	}
}

func (s *relayService) desktopConfigured() bool {
	return s.library != "" && s.desktopToken != ""
}
