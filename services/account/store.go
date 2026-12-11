package main

import (
	"encoding/json"
	"errors"
	"os"
	"sync"
	"time"

	bolt "go.etcd.io/bbolt"
)

const bucketPhones = "relay-phones"

// legacyBuckets held account data. The relay keeps only the phones the computer
// allowed, so opening an old database removes every account bucket.
var legacyBuckets = []string{
	"accounts", "enrollments", "enrollment-users", "sessions",
	"device-grants", "device-user-codes", "pairing-tokens", "desktop-library-owners",
}

type phoneRecord struct {
	Library          string `json:"library"`
	CredentialDigest string `json:"credentialDigest"`
}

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
		for _, name := range legacyBuckets {
			if tx.Bucket([]byte(name)) == nil {
				continue
			}
			if err := tx.DeleteBucket([]byte(name)); err != nil {
				return err
			}
		}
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

func (s *store) allowPhone(phone, library, credentialDigest string) error {
	return s.write(func(tx *bolt.Tx) error {
		raw, err := json.Marshal(phoneRecord{Library: library, CredentialDigest: credentialDigest})
		if err != nil {
			return err
		}
		return tx.Bucket([]byte(bucketPhones)).Put([]byte(phone), raw)
	})
}

func (s *store) revokePhone(phone string) error {
	return s.write(func(tx *bolt.Tx) error {
		return tx.Bucket([]byte(bucketPhones)).Delete([]byte(phone))
	})
}

// phoneByDigest returns the phone whose stored digest matches. Revocation deletes
// the only row, so a removed phone can never match again.
func (s *store) phoneByDigest(library, credentialDigest string) (string, bool, error) {
	phone := ""
	found := false
	err := s.read(func(tx *bolt.Tx) error {
		return tx.Bucket([]byte(bucketPhones)).ForEach(func(key, raw []byte) error {
			var row phoneRecord
			if err := json.Unmarshal(raw, &row); err != nil {
				return err
			}
			if row.Library == library && constantStringEqual(row.CredentialDigest, credentialDigest) {
				phone, found = string(key), true
			}
			return nil
		})
	})
	return phone, found, err
}

func (s *store) phone(phone string) (phoneRecord, bool, error) {
	var row phoneRecord
	var found bool
	err := s.read(func(tx *bolt.Tx) error {
		raw := tx.Bucket([]byte(bucketPhones)).Get([]byte(phone))
		if raw == nil {
			return nil
		}
		found = true
		return json.Unmarshal(raw, &row)
	})
	return row, found, err
}
