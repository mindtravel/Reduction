package main

import (
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"os"
	"sync"
	"time"

	bolt "go.etcd.io/bbolt"
)

const bucketPhones = "phones"

type store struct {
	file string
	lock sync.Mutex
}

func openStore(file string) (*store, error) {
	s := &store{file: file}
	if info, err := os.Lstat(file); err == nil {
		if !info.Mode().IsRegular() || info.Mode().Perm()&0077 != 0 {
			return nil, errors.New("relay database must be a private regular file")
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return nil, err
	}
	err := s.write(func(tx *bolt.Tx) error {
		_, err := tx.CreateBucketIfNotExists([]byte(bucketPhones))
		return err
	})
	return s, err
}

func (s *store) transaction(write bool, fn func(*bolt.Tx) error) error {
	s.lock.Lock()
	defer s.lock.Unlock()
	db, err := bolt.Open(s.file, 0600, &bolt.Options{ReadOnly: !write, Timeout: 2 * time.Second})
	if err != nil {
		return err
	}
	defer db.Close()
	if write {
		return db.Update(fn)
	}
	return db.View(fn)
}

func (s *store) read(fn func(*bolt.Tx) error) error  { return s.transaction(false, fn) }
func (s *store) write(fn func(*bolt.Tx) error) error { return s.transaction(true, fn) }

// allowPhone stores only the re-digest of the credential the desktop derived from the pairing key.
// A desktop has one paired phone, so its announcement replaces the previous allowance.
func (s *store) allowPhone(credential, phone string) error {
	if !validToken(credential) || len(phone) != 64 {
		return errors.New("invalid phone credential")
	}
	return s.write(func(tx *bolt.Tx) error {
		b := tx.Bucket([]byte(bucketPhones))
		keys := [][]byte{}
		if err := b.ForEach(func(key, _ []byte) error {
			keys = append(keys, append([]byte(nil), key...))
			return nil
		}); err != nil {
			return err
		}
		for _, key := range keys {
			if err := b.Delete(key); err != nil {
				return err
			}
		}
		return b.Put([]byte(digest(credential)), []byte(digest(phone)))
	})
}

func (s *store) clearPhones() error {
	return s.write(func(tx *bolt.Tx) error {
		b := tx.Bucket([]byte(bucketPhones))
		keys := [][]byte{}
		if err := b.ForEach(func(key, _ []byte) error {
			keys = append(keys, append([]byte(nil), key...))
			return nil
		}); err != nil {
			return err
		}
		for _, key := range keys {
			if err := b.Delete(key); err != nil {
				return err
			}
		}
		return nil
	})
}

func (s *store) revokePhone(phone string) error {
	target := digest(phone)
	return s.write(func(tx *bolt.Tx) error {
		b := tx.Bucket([]byte(bucketPhones))
		keys := []string{}
		if err := b.ForEach(func(key, value []byte) error {
			if string(value) == target {
				keys = append(keys, string(key))
			}
			return nil
		}); err != nil {
			return err
		}
		for _, key := range keys {
			if err := b.Delete([]byte(key)); err != nil {
				return err
			}
		}
		return nil
	})
}

func (s *store) phoneAllowed(credential string) bool {
	if !validToken(credential) {
		return false
	}
	allowed := false
	_ = s.read(func(tx *bolt.Tx) error {
		allowed = tx.Bucket([]byte(bucketPhones)).Get([]byte(digest(credential))) != nil
		return nil
	})
	return allowed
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

func putJSON(tx *bolt.Tx, bucketName string, key string, value any) error {
	raw, err := json.Marshal(value)
	if err != nil {
		return err
	}
	return tx.Bucket([]byte(bucketName)).Put([]byte(key), raw)
}
