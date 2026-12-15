// Package permanent keeps the registered users and their permanent rooms, and
// persists them to a JSON file so the rooms survive a restart.
package permanent

import (
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"os"
	"path/filepath"
	"sort"
	"sync"

	"github.com/aarush-io/melo/backend/codes"
)

// DefaultPolicy is the admission policy of a newly registered room.
const DefaultPolicy = "ask"

// User is a registered app install.
type User struct {
	DisplayName string `json:"displayName"`
	DeviceId    string `json:"deviceId"`
	UpdatedMs   int64  `json:"updatedMs"`
	// SecretHash is sha256 hex of the per-user secret issued at registration.
	// Empty for legacy entries loaded from an old file (they cannot pass
	// secret checks until they re-register... but re-register of an existing
	// user requires the secret, so legacy users with empty hash are treated
	// as: any presented secret is hashed and fails ConstantTimeCompare on
	// length mismatch except empty, which callers reject. They are locked
	// out rather than silently taken over.)
	SecretHash string `json:"secretHash,omitempty"`
}

// Room is a user's permanent room.
type Room struct {
	Code    string   `json:"code"`
	Policy  string   `json:"policy"`
	Invited []string `json:"invited"`
}

func (r Room) clone() Room {
	r.Invited = append(make([]string, 0, len(r.Invited)), r.Invited...)
	return r
}

// IsInvited reports whether [userId] is on the room's invite list.
func (r Room) IsInvited(userId string) bool {
	for _, id := range r.Invited {
		if id == userId {
			return true
		}
	}
	return false
}

type fileFormat struct {
	Users map[string]User `json:"users"`
	Rooms map[string]Room `json:"rooms"`
}

// ErrNoRoom is returned for a user with no permanent room.
var ErrNoRoom = errors.New("no permanent room")

// ErrNoCode is returned when every derived code for a user is taken.
var ErrNoCode = errors.New("no free room code")

// ErrBadSecret is returned when an existing user's secret does not match.
var ErrBadSecret = errors.New("bad secret")

// ErrUserCap is returned when registering a new user beyond the cap.
var ErrUserCap = errors.New("user cap")

// ErrPersist is wrapped around save failures so handlers can report
// persist_failed while registry state is rolled back.
var ErrPersist = errors.New("persist failed")

// Registry is the persisted set of users and rooms. Every method is safe for
// concurrent use. Callers must not hold a party lock while calling into it.
type Registry struct {
	mu     sync.Mutex
	path   string
	secret string
	users  map[string]User
	rooms  map[string]Room
}

// New is an empty registry saving to [path]; an empty path keeps it in
// memory only.
func New(path, secret string) *Registry {
	return &Registry{path: path, secret: secret, users: map[string]User{}, rooms: map[string]Room{}}
}

// Load reads the registry at [path]. A missing file starts an empty
// registry; an unreadable or malformed one is an error, so a damaged file is
// never silently replaced by an empty one on the next save.
func Load(path, secret string) (*Registry, error) {
	r := New(path, secret)
	raw, err := os.ReadFile(path)
	if errors.Is(err, os.ErrNotExist) {
		log.Printf("permanent rooms: %s does not exist yet; starting with no registered users", path)
		return r, nil
	}
	if err != nil {
		return nil, err
	}
	var f fileFormat
	if err := json.Unmarshal(raw, &f); err != nil {
		return nil, fmt.Errorf("permanent rooms: %s: %w", path, err)
	}
	for id, u := range f.Users {
		r.users[id] = u
	}
	for id, room := range f.Rooms {
		if room.Invited == nil {
			room.Invited = []string{}
		}
		r.rooms[id] = room
	}
	return r, nil
}

// save writes the registry atomically: a temporary file in the same
// directory, synced, then renamed over the old one. Called with r.mu held.
func (r *Registry) save() error {
	if r.path == "" {
		return nil
	}
	raw, err := json.MarshalIndent(fileFormat{Users: r.users, Rooms: r.rooms}, "", "  ")
	if err != nil {
		return err
	}
	tmp, err := os.CreateTemp(filepath.Dir(r.path), filepath.Base(r.path)+".tmp-*")
	if err != nil {
		return err
	}
	defer os.Remove(tmp.Name())
	if _, err := tmp.Write(raw); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Sync(); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	if err := os.Rename(tmp.Name(), r.path); err != nil {
		return err
	}
	// Fsync parent dir so rename survives crash.
	dir, err := os.Open(filepath.Dir(r.path))
	if err == nil {
		_ = dir.Sync()
		_ = dir.Close()
	}
	return nil
}

// codeHolder is the user whose room has [code], or "". Called with r.mu held.
func (r *Registry) codeHolder(code string) string {
	for id, room := range r.rooms {
		if room.Code == code {
			return id
		}
	}
	return ""
}

// Register adds or refreshes [userId] and makes sure it has a room. A new
// room gets the first derived code that no other registered room holds and
// [heldByOther] does not report taken, with DefaultPolicy and nobody invited.
// An existing room keeps its code unless [heldByOther] reports it taken, in
// which case it is moved to the next free code.
// HashSecret is sha256 hex of a per-user secret.
func HashSecret(secret string) string {
	sum := sha256.Sum256([]byte(secret))
	return hex.EncodeToString(sum[:])
}

func validHash(storedHash, presentedSecret string) bool {
	if storedHash == "" || presentedSecret == "" {
		return false
	}
	return subtle.ConstantTimeCompare([]byte(storedHash), []byte(HashSecret(presentedSecret))) == 1
}

// ValidSecret reports whether presentedSecret matches the stored hash for userId.
func (r *Registry) ValidSecret(userId, presentedSecret string) bool {
	r.mu.Lock()
	defer r.mu.Unlock()
	u, ok := r.users[userId]
	if !ok {
		return false
	}
	return validHash(u.SecretHash, presentedSecret)
}

func genSecret() (string, error) {
	b := make([]byte, 32)
	if _, err := rand.Read(b); err != nil {
		return "", err
	}
	return hex.EncodeToString(b), nil
}

// Register adds or refreshes [userId] and makes sure it has a room. See brief:
// new user gets generated secret; existing requires presentedSecret matching.
// maxUsers <=0 means unlimited. Returns (room, secretToReturn, error).
// On save error, in-memory state is rolled back and error wraps ErrPersist.
func (r *Registry) Register(userId, deviceId, displayName string, now int64, heldByOther func(code, owner string) bool, presentedSecret string, maxUsers int) (Room, string, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	prevUser, hadUser := r.users[userId]
	prevRoom, hadRoom := r.rooms[userId]

	var secret string
	newHash := ""
	if hadUser {
		if !validHash(prevUser.SecretHash, presentedSecret) {
			return Room{}, "", ErrBadSecret
		}
		secret = presentedSecret
		newHash = prevUser.SecretHash
	} else {
		if maxUsers > 0 && len(r.users) >= maxUsers {
			return Room{}, "", ErrUserCap
		}
		gen, err := genSecret()
		if err != nil {
			return Room{}, "", err
		}
		secret = gen
		newHash = HashSecret(gen)
	}

	room := prevRoom
	if !hadRoom {
		room = Room{Policy: DefaultPolicy, Invited: []string{}}
	}
	if !hadRoom || heldByOther(room.Code, userId) {
		code, err := r.freeCode(userId, heldByOther)
		if err != nil {
			return Room{}, "", err
		}
		room.Code = code
	}
	r.users[userId] = User{DisplayName: displayName, DeviceId: deviceId, UpdatedMs: now, SecretHash: newHash}
	r.rooms[userId] = room
	if err := r.save(); err != nil {
		// rollback
		if hadUser {
			r.users[userId] = prevUser
		} else {
			delete(r.users, userId)
		}
		if hadRoom {
			r.rooms[userId] = prevRoom
		} else {
			delete(r.rooms, userId)
		}
		return Room{}, "", fmt.Errorf("%w: %v", ErrPersist, err)
	}
	return room.clone(), secret, nil
}

// Reassign moves [userId]'s room to a free code, used when its stored code
// turns out to be held by another room. Called at startup.
func (r *Registry) Reassign(userId string, heldByOther func(code, owner string) bool) (Room, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	room, ok := r.rooms[userId]
	if !ok {
		return Room{}, ErrNoRoom
	}
	code, err := r.freeCode(userId, heldByOther)
	if err != nil {
		return Room{}, err
	}
	prev := room
	room.Code = code
	r.rooms[userId] = room
	if err := r.save(); err != nil {
		r.rooms[userId] = prev
		return Room{}, fmt.Errorf("%w: %v", ErrPersist, err)
	}
	return room.clone(), nil
}

func (r *Registry) freeCode(userId string, heldByOther func(code, owner string) bool) (string, error) {
	code, ok := codes.DeriveFreeCode(r.secret, userId, func(c string) bool {
		holder := r.codeHolder(c)
		return (holder != "" && holder != userId) || heldByOther(c, userId)
	})
	if !ok {
		return "", ErrNoCode
	}
	return code, nil
}

// User is the registered user [userId].
func (r *Registry) User(userId string) (User, bool) {
	r.mu.Lock()
	defer r.mu.Unlock()
	u, ok := r.users[userId]
	return u, ok
}

// Room is the permanent room of [userId].
func (r *Registry) Room(userId string) (Room, bool) {
	r.mu.Lock()
	defer r.mu.Unlock()
	room, ok := r.rooms[userId]
	return room.clone(), ok
}

// OwnerOfCode is the user whose permanent room has [code].
func (r *Registry) OwnerOfCode(code string) (string, Room, bool) {
	r.mu.Lock()
	defer r.mu.Unlock()
	id := r.codeHolder(code)
	if id == "" {
		return "", Room{}, false
	}
	return id, r.rooms[id].clone(), true
}

// SetPolicy changes the admission policy of [userId]'s room.
func (r *Registry) SetPolicy(userId, policy string) (Room, error) {
	return r.mutate(userId, func(room *Room) { room.Policy = policy })
}

// Invite adds [guest] to [userId]'s invite list, once.
func (r *Registry) Invite(userId, guest string) (Room, error) {
	return r.mutate(userId, func(room *Room) {
		if !room.IsInvited(guest) {
			room.Invited = append(room.Invited, guest)
		}
	})
}

// Revoke removes [guest] from [userId]'s invite list.
func (r *Registry) Revoke(userId, guest string) (Room, error) {
	return r.mutate(userId, func(room *Room) {
		kept := make([]string, 0, len(room.Invited))
		for _, id := range room.Invited {
			if id != guest {
				kept = append(kept, id)
			}
		}
		room.Invited = kept
	})
}

func (r *Registry) mutate(userId string, change func(*Room)) (Room, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	room, ok := r.rooms[userId]
	if !ok {
		return Room{}, ErrNoRoom
	}
	prev := room
	room = room.clone()
	change(&room)
	r.rooms[userId] = room
	if err := r.save(); err != nil {
		r.rooms[userId] = prev
		return Room{}, fmt.Errorf("%w: %v", ErrPersist, err)
	}
	return room.clone(), nil
}

// Entry is one registered user with its room, as [Entries] lists them.
type Entry struct {
	UserId string
	User   User
	Room   *Room
}

// Entries is every registered user, ordered by display name then userId.
func (r *Registry) Entries() []Entry {
	r.mu.Lock()
	out := make([]Entry, 0, len(r.users))
	for id, u := range r.users {
		e := Entry{UserId: id, User: u}
		if room, ok := r.rooms[id]; ok {
			c := room.clone()
			e.Room = &c
		}
		out = append(out, e)
	}
	r.mu.Unlock()
	sort.Slice(out, func(i, j int) bool {
		if out[i].User.DisplayName != out[j].User.DisplayName {
			return out[i].User.DisplayName < out[j].User.DisplayName
		}
		return out[i].UserId < out[j].UserId
	})
	return out
}

// Rooms is every permanent room by owner.
func (r *Registry) Rooms() map[string]Room {
	r.mu.Lock()
	defer r.mu.Unlock()
	out := make(map[string]Room, len(r.rooms))
	for id, room := range r.rooms {
		out[id] = room.clone()
	}
	return out
}
