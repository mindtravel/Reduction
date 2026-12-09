package main

import (
	"encoding/json"
	"errors"
	"os"
	"sync"
	"time"

	bolt "go.etcd.io/bbolt"
)

const (
	bucketAccounts      = "accounts"
	bucketEnroll        = "enrollments"
	bucketEnrollUsers   = "enrollment-users"
	bucketSessions      = "sessions"
	bucketDevices       = "device-grants"
	bucketDeviceCodes   = "device-user-codes"
	bucketPairingTokens = "pairing-tokens"
)

var (
	errInvalidGrant    = errors.New("invalid grant")
	errAccountExists   = errors.New("account already exists")
	errUnauthenticated = errors.New("authentication required")
	errCapacity        = errors.New("too many pending devices")
)

type accountPublic struct {
	ID       string `json:"id"`
	Username string `json:"username"`
}

type accountRecord struct {
	Account  accountPublic
	Password passwordRecord
}

type enrollment struct {
	Username string
	Expires  int64
}

type session struct {
	Account accountPublic
	Kind    string
	Expires int64
}

type deviceGrant struct {
	CodeHash string
	Client   string
	Account  accountPublic
	Expires  int64
	NextPoll int64
}

type store struct {
	file string
	lock sync.Mutex
}

func openStore(file string) (*store, error) {
	s := &store{file: file}
	if info, err := os.Lstat(file); err == nil {
		if !info.Mode().IsRegular() || info.Mode().Perm()&0077 != 0 {
			return nil, errors.New("account database must be a private regular file")
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return nil, err
	}
	err := s.write(func(tx *bolt.Tx) error {
		for _, name := range []string{
			bucketAccounts, bucketEnroll, bucketEnrollUsers, bucketSessions, bucketDevices, bucketDeviceCodes, bucketPairingTokens,
		} {
			if _, err := tx.CreateBucketIfNotExists([]byte(name)); err != nil {
				return err
			}
		}
		return nil
	})
	return s, err
}

func (s *store) transaction(write bool, fn func(*bolt.Tx) error) error {
	// Close between transactions so the local enrollment CLI can open the same database.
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

func bucket(tx *bolt.Tx, name string) *bolt.Bucket { return tx.Bucket([]byte(name)) }

func get[T any](tx *bolt.Tx, name, key string) (T, bool, error) {
	var item T
	raw := bucket(tx, name).Get([]byte(key))
	if raw == nil {
		return item, false, nil
	}
	return item, true, json.Unmarshal(raw, &item)
}

func put(tx *bolt.Tx, name, key string, item any) error {
	raw, err := json.Marshal(item)
	if err != nil {
		return err
	}
	return bucket(tx, name).Put([]byte(key), raw)
}

func remove(tx *bolt.Tx, name, key string) error {
	return bucket(tx, name).Delete([]byte(key))
}

func (s *store) issueEnrollment(username, ticket string, expires int64) error {
	return s.write(func(tx *bolt.Tx) error {
		if _, exists, err := get[accountRecord](tx, bucketAccounts, username); err != nil {
			return err
		} else if exists {
			return errAccountExists
		}
		if last, exists, err := get[string](tx, bucketEnrollUsers, username); err != nil {
			return err
		} else if exists {
			if err := remove(tx, bucketEnroll, last); err != nil {
				return err
			}
		}
		key := digest(ticket)
		if err := put(tx, bucketEnroll, key, enrollment{Username: username, Expires: expires}); err != nil {
			return err
		}
		return put(tx, bucketEnrollUsers, username, key)
	})
}

func enrollmentAt(tx *bolt.Tx, key string, now int64) (enrollment, error) {
	deal, exists, err := get[enrollment](tx, bucketEnroll, key)
	if err != nil {
		return enrollment{}, err
	}
	if !exists || deal.Expires <= now {
		return enrollment{}, errInvalidGrant
	}
	return deal, nil
}

func (s *store) pendingEnrollment(ticket string, now int64) (enrollment, error) {
	var deal enrollment
	err := s.read(func(tx *bolt.Tx) error {
		var err error
		deal, err = enrollmentAt(tx, digest(ticket), now)
		return err
	})
	return deal, err
}

func (s *store) activate(ticket string, account accountRecord, now int64) error {
	return s.write(func(tx *bolt.Tx) error {
		key := digest(ticket)
		deal, err := enrollmentAt(tx, key, now)
		if err != nil {
			return err
		}
		if deal.Username != account.Account.Username || bucket(tx, bucketAccounts).Get([]byte(deal.Username)) != nil {
			return errInvalidGrant
		}
		if err := put(tx, bucketAccounts, deal.Username, account); err != nil {
			return err
		}
		if err := remove(tx, bucketEnroll, key); err != nil {
			return err
		}
		return remove(tx, bucketEnrollUsers, deal.Username)
	})
}

func (s *store) account(username string) (accountRecord, bool, error) {
	var record accountRecord
	var exists bool
	err := s.read(func(tx *bolt.Tx) error {
		var err error
		record, exists, err = get[accountRecord](tx, bucketAccounts, username)
		return err
	})
	return record, exists, err
}

func (s *store) issueSession(token string, row session, previous string) error {
	return s.write(func(tx *bolt.Tx) error {
		if previous != "" {
			key := digest(previous)
			old, found, err := get[session](tx, bucketSessions, key)
			if err != nil {
				return err
			}
			if found && old.Kind == row.Kind {
				if err := remove(tx, bucketSessions, key); err != nil {
					return err
				}
			}
		}
		return put(tx, bucketSessions, digest(token), row)
	})
}

func findSession(tx *bolt.Tx, key, kind string, now int64) (session, error) {
	row, exists, err := get[session](tx, bucketSessions, key)
	if err != nil {
		return session{}, err
	}
	if !exists || row.Expires <= now || row.Kind != kind {
		return session{}, errUnauthenticated
	}
	return row, nil
}

func (s *store) session(token, kind string, now int64) (session, error) {
	var row session
	err := s.read(func(tx *bolt.Tx) error {
		var err error
		row, err = findSession(tx, digest(token), kind, now)
		return err
	})
	return row, err
}

func (s *store) revokeSession(token, kind string) error {
	return s.write(func(tx *bolt.Tx) error {
		key := digest(token)
		row, exists, err := get[session](tx, bucketSessions, key)
		if err != nil || !exists || row.Kind != kind {
			return err
		}
		return remove(tx, bucketSessions, key)
	})
}

func (s *store) startGrant(token, userCode string, grant deviceGrant) error {
	return s.write(func(tx *bolt.Tx) error {
		if bucket(tx, bucketDevices).Stats().KeyN >= 4096 {
			return errCapacity
		}
		if bucket(tx, bucketDeviceCodes).Get([]byte(grant.CodeHash)) != nil {
			return errCapacity
		}
		key := digest(token)
		if err := put(tx, bucketDevices, key, grant); err != nil {
			return err
		}
		return put(tx, bucketDeviceCodes, digest(userCode), key)
	})
}

func (s *store) approveGrant(userCode, webToken string, now int64) error {
	return s.write(func(tx *bolt.Tx) error {
		userSession, err := findSession(tx, digest(webToken), "web", now)
		if err != nil {
			return err
		}
		key, exists, err := get[string](tx, bucketDeviceCodes, digest(userCode))
		if err != nil {
			return err
		}
		if !exists {
			return errInvalidGrant
		}
		grant, exists, err := get[deviceGrant](tx, bucketDevices, key)
		if err != nil {
			return err
		}
		if !exists || grant.Expires <= now || (grant.Account.ID != "" && grant.Account != userSession.Account) {
			return errInvalidGrant
		}
		grant.Account = userSession.Account
		return put(tx, bucketDevices, key, grant)
	})
}

type devicePoll struct {
	Pending bool
	Wait    int
	Token   string
	Account accountPublic
}

func (s *store) pollGrant(deviceCode string, now int64, interval int, sessionExpiry int64) (devicePoll, error) {
	var result devicePoll
	err := s.write(func(tx *bolt.Tx) error {
		key := digest(deviceCode)
		grant, exists, err := get[deviceGrant](tx, bucketDevices, key)
		if err != nil {
			return err
		}
		if !exists || grant.Expires <= now {
			return errInvalidGrant
		}
		if grant.NextPoll > now {
			result.Wait = int(grant.NextPoll - now)
			return nil
		}
		if grant.Account.ID == "" {
			grant.NextPoll = now + int64(interval)
			result.Pending = true
			return put(tx, bucketDevices, key, grant)
		}
		token, err := secret(32)
		if err != nil {
			return err
		}
		if err := put(tx, bucketSessions, digest(token), session{Account: grant.Account, Kind: "device", Expires: sessionExpiry}); err != nil {
			return err
		}
		if err := remove(tx, bucketDeviceCodes, grant.CodeHash); err != nil {
			return err
		}
		if err := remove(tx, bucketDevices, key); err != nil {
			return err
		}
		result = devicePoll{Token: token, Account: grant.Account}
		return nil
	})
	return result, err
}

func (s *store) prune(now int64) error {
	return s.write(func(tx *bolt.Tx) error {
		if err := pruneRows(tx, bucketSessions, func(row session) (int64, error) {
			return row.Expires, nil
		}, now); err != nil {
			return err
		}
		if err := pruneRows(tx, bucketEnroll, func(row enrollment) (int64, error) {
			if row.Expires <= now {
				return row.Expires, remove(tx, bucketEnrollUsers, row.Username)
			}
			return row.Expires, nil
		}, now); err != nil {
			return err
		}
		if err := pruneRows(tx, bucketPairingTokens, func(row pairingRecord) (int64, error) {
			return row.Expires, nil
		}, now); err != nil {
			return err
		}
		return pruneRows(tx, bucketDevices, func(row deviceGrant) (int64, error) {
			if row.Expires <= now {
				return row.Expires, remove(tx, bucketDeviceCodes, row.CodeHash)
			}
			return row.Expires, nil
		}, now)
	})
}

func pruneRows[T any](tx *bolt.Tx, name string, expires func(T) (int64, error), now int64) error {
	b := bucket(tx, name)
	keys := []string{}
	if err := b.ForEach(func(key, raw []byte) error {
		var row T
		if err := json.Unmarshal(raw, &row); err != nil {
			return err
		}
		until, err := expires(row)
		if until <= now && err == nil {
			keys = append(keys, string(key))
		}
		return err
	}); err != nil {
		return err
	}
	for _, key := range keys {
		if err := remove(tx, name, key); err != nil {
			return err
		}
	}
	return nil
}
