package main

import (
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"regexp"
	"strings"
	"unicode"
	"unicode/utf8"

	"golang.org/x/crypto/argon2"
)

type passwordRecord struct {
	KDF     string
	Version int
	Memory  uint32
	Passes  uint32
	Threads uint8
	Salt    []byte
	Hash    []byte
}

type passwordCost struct {
	memory  uint32
	passes  uint32
	threads uint8
}

var productionPasswordCost = passwordCost{memory: 64 * 1024, passes: 3, threads: 1}

func (c passwordCost) derive(salt []byte, password string) []byte {
	return argon2.IDKey([]byte(password), salt, c.passes, c.memory, c.threads, 32)
}

func (c passwordCost) hashPassword(password string) (passwordRecord, error) {
	salt := make([]byte, 16)
	if _, err := rand.Read(salt); err != nil {
		return passwordRecord{}, err
	}
	return passwordRecord{KDF: "argon2id", Version: argon2.Version, Memory: c.memory, Passes: c.passes, Threads: c.threads,
		Salt: salt, Hash: c.derive(salt, password)}, nil
}

func (record passwordRecord) matches(password string) bool {
	if record.KDF != "argon2id" || record.Version != argon2.Version || len(record.Salt) != 16 || len(record.Hash) != 32 ||
		record.Threads < 1 || record.Threads > 4 || record.Passes < 1 || record.Passes > 8 ||
		record.Memory < uint32(record.Threads)*8 || record.Memory > 128*1024 {
		return false
	}
	cost := passwordCost{record.Memory, record.Passes, record.Threads}
	return subtle.ConstantTimeCompare(record.Hash, cost.derive(record.Salt, password)) == 1
}

var usernamePattern = regexp.MustCompile(`^[a-z0-9][a-z0-9._+@-]{2,63}$`)

func normalizeUsername(raw string) (string, bool) {
	value := strings.ToLower(strings.TrimSpace(raw))
	return value, usernamePattern.MatchString(value)
}

func passwordInputOK(password string) bool {
	return len(password) > 0 && len(password) <= 256 && utf8.ValidString(password)
}

var commonlyUsed = map[string]bool{
	"password": true, "passw0rd": true, "changeme": true, "letmein": true, "welcome": true,
	"qwerty": true, "qwertyuiop": true, "iloveyou": true, "administrator": true, "admin": true,
}

func checkPassword(username, password string) error {
	if !passwordInputOK(password) || utf8.RuneCountInString(password) < 14 {
		return errors.New("use at least 14 characters and at most 256 bytes")
	}
	local, _, _ := strings.Cut(username, "@")
	lower := strings.ToLower(strings.TrimSpace(password))
	if lower == username || lower == local {
		return errors.New("use a password different from the username")
	}
	seen := make(map[rune]bool)
	var letters, other bool
	for _, r := range lower {
		seen[r] = true
		letters = letters || unicode.IsLetter(r)
		other = other || !unicode.IsSpace(r) && !unicode.IsLetter(r)
	}
	lettersOnly := func(value string) string {
		return strings.Map(func(r rune) rune {
			if unicode.IsLetter(r) {
				return r
			}
			return -1
		}, value)
	}
	word := lettersOnly(lower)
	if len(seen) < 8 || !letters || (!other && len(strings.Fields(lower)) < 3) ||
		commonlyUsed[word] || strings.Contains(lower, "password") || strings.Contains(lower, "passw0rd") ||
		strings.Contains(lower, "qwerty") || strings.Contains(lower, "12345678") ||
		word == lettersOnly(username) || word == lettersOnly(local) {
		return errors.New("use a less predictable password or a phrase with several words")
	}
	return nil
}

func secret(bytes int) (string, error) {
	data := make([]byte, bytes)
	if _, err := rand.Read(data); err != nil {
		return "", err
	}
	return base64.RawURLEncoding.EncodeToString(data), nil
}

func digest(value string) string {
	sum := sha256.Sum256([]byte(value))
	return hex.EncodeToString(sum[:])
}

func validToken(token string) bool {
	if len(token) != base64.RawURLEncoding.EncodedLen(32) {
		return false
	}
	_, err := base64.RawURLEncoding.Strict().DecodeString(token)
	return err == nil
}

const deviceAlphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

func newUserCode() (string, error) {
	var bytes [8]byte
	if _, err := rand.Read(bytes[:]); err != nil {
		return "", err
	}
	for i := range bytes {
		bytes[i] = deviceAlphabet[bytes[i]&31]
	}
	return string(bytes[:4]) + "-" + string(bytes[4:]), nil
}

func normalizeUserCode(code string) (string, bool) {
	code = strings.ReplaceAll(strings.ToUpper(strings.TrimSpace(code)), "-", "")
	if len(code) != 8 || strings.ContainsFunc(code, func(r rune) bool {
		return !strings.ContainsRune(deviceAlphabet, r)
	}) {
		return "", false
	}
	return code[:4] + "-" + code[4:], true
}
