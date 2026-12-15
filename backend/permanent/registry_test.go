package permanent

import (
	"os"
	"path/filepath"
	"testing"

	"github.com/aarush-io/melo/backend/codes"
)

func never(string, string) bool { return false }

func TestRegisterIsIdempotent(t *testing.T) {
	r := New(filepath.Join(t.TempDir(), "p.json"), "k")
	a, secret, err := r.Register("u1", "u1", "Ann", 1, never, "", 0)
	if err != nil {
		t.Fatal(err)
	}
	if secret == "" {
		t.Fatal("secret not issued")
	}
	// bad secret refused
	if _, _, err := r.Register("u1", "u1", "Evil", 2, never, "wrong", 0); err == nil {
		t.Fatal("bad secret accepted")
	}
	b, _, _ := r.Register("u1", "u1", "Ann B", 2, never, secret, 0)
	if a.Code != b.Code || a.Code != codes.DeriveCode("k", "u1") {
		t.Fatalf("codes %s %s", a.Code, b.Code)
	}
	if a.Policy != DefaultPolicy || a.Invited == nil || len(a.Invited) != 0 {
		t.Fatalf("new room = %+v", a)
	}
	if u, _ := r.User("u1"); u.DisplayName != "Ann B" || u.UpdatedMs != 2 {
		t.Fatalf("user not refreshed: %+v", u)
	}
}

func TestRegisterSkipsCodesHeldElsewhere(t *testing.T) {
	r := New("", "k")
	held := codes.DeriveCode("k", "u1")
	room, sec, _ := r.Register("u1", "u1", "Ann", 1, func(c, owner string) bool { return c == held }, "", 0)
	if room.Code != codes.DeriveCodeAttempt("k", "u1", 1) {
		t.Fatalf("got %s, want the second attempt", room.Code)
	}
	// Once the plain code frees up the room keeps the one it has.
	again, _, _ := r.Register("u1", "u1", "Ann", 2, never, sec, 0)
	if again.Code != room.Code {
		t.Fatal("a registered room changed code")
	}
}

func TestSaveLoadRoundTrip(t *testing.T) {
	path := filepath.Join(t.TempDir(), "p.json")
	r := New(path, "k")
	room, _, _ := r.Register("u1", "d1", "Ann", 5, never, "", 0)
	r.Register("u2", "d2", "Bob", 6, never, "", 0)
	r.SetPolicy("u1", "private")
	r.Invite("u1", "u2")
	r.Invite("u1", "u2")
	r.Invite("u1", "u3")
	r.Revoke("u1", "u3")

	loaded, err := Load(path, "k")
	if err != nil {
		t.Fatal(err)
	}
	got, ok := loaded.Room("u1")
	if !ok || got.Code != room.Code || got.Policy != "private" || len(got.Invited) != 1 || got.Invited[0] != "u2" {
		t.Fatalf("loaded room = %+v", got)
	}
	if u, _ := loaded.User("u1"); u.DeviceId != "d1" || u.DisplayName != "Ann" || u.UpdatedMs != 5 {
		t.Fatalf("loaded user = %+v", u)
	}
	if id, _, ok := loaded.OwnerOfCode(room.Code); !ok || id != "u1" {
		t.Fatal("code lookup lost")
	}
	// No temporary files are left next to it.
	entries, _ := os.ReadDir(filepath.Dir(path))
	if len(entries) != 1 {
		t.Fatalf("directory holds %d files", len(entries))
	}
}

func TestLoadMissingAndBrokenFiles(t *testing.T) {
	dir := t.TempDir()
	r, err := Load(filepath.Join(dir, "absent.json"), "k")
	if err != nil || len(r.Entries()) != 0 {
		t.Fatalf("missing file: %v", err)
	}
	broken := filepath.Join(dir, "broken.json")
	os.WriteFile(broken, []byte("{not json"), 0o600)
	if _, err := Load(broken, "k"); err == nil {
		t.Fatal("a broken file must not load as empty")
	}
}

func TestMutationsNeedARoom(t *testing.T) {
	r := New("", "k")
	if _, err := r.SetPolicy("nobody", "public"); err != ErrNoRoom {
		t.Fatalf("err = %v", err)
	}
}
