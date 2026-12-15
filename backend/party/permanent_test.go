package party

import (
	"testing"

	"github.com/aarush-io/melo/backend/clock"
	"github.com/aarush-io/melo/backend/config"
)

func TestSweepKeepsPermanentRoomsButExpiresTheirMembers(t *testing.T) {
	s := NewPartyStore()
	perm, err := s.EnsurePermanent("PERM01", "owner", PolicyAsk)
	if err != nil {
		t.Fatal(err)
	}
	ordinary, _ := s.Create()
	perm.Lock()
	stale, _ := perm.Join("guest", "guest-dev", "Guest", nil, "")
	perm.Unlock()

	// Past every TTL: the room's max age, the empty-room TTL and the
	// disconnect grace.
	later := clock.NowMs() + config.PartyMaxAgeMs + config.EmptyPartyTTLMs + config.DisconnectGraceMs + 1
	changed := s.Sweep(later)

	if s.Find("PERM01") != perm {
		t.Fatal("the permanent room was swept")
	}
	if s.Find(ordinary.Code) != nil {
		t.Fatal("the ordinary room was not swept")
	}
	if _, still := perm.Members[stale.MemberId]; still {
		t.Fatal("the stale member of the permanent room was kept")
	}
	if len(changed) != 1 || changed[0] != perm {
		t.Fatalf("changed = %v, want the permanent room", changed)
	}
}

func TestOwnerReclaimsHostOfPermanentRoom(t *testing.T) {
	s := NewPartyStore()
	p, _ := s.EnsurePermanent("PERM02", "owner", PolicyPublic)
	p.Lock()
	defer p.Unlock()

	guest, _ := p.Join("guest", "guest-dev", "Guest", nil, "")
	if guest.IsHost {
		t.Fatal("a guest arriving first took the host of a permanent room")
	}
	owner, _ := p.Join("owner", "owner-dev", "Owner", nil, "")
	if !owner.IsHost || guest.IsHost {
		t.Fatalf("owner host=%v guest host=%v", owner.IsHost, guest.IsHost)
	}

	// The owner leaving promotes nobody; coming back (as a new member)
	// takes the host again.
	p.Remove(owner.MemberId)
	if p.Host() != nil {
		t.Fatal("a guest was promoted in a permanent room")
	}
	back, _ := p.Join("owner", "owner-dev", "Owner", nil, "")
	if !back.IsHost {
		t.Fatal("the returning owner is not the host")
	}

	// A rejoin (same device, its token) of the owner in a hostless room
	// takes the host too.
	back.IsHost = false
	again, err := p.Join("owner", "owner-dev", "Owner", nil, back.Token)
	if err != nil || again != back || !again.IsHost {
		t.Fatalf("rejoin: %v host=%v", err, again != nil && again.IsHost)
	}
}

func TestOrdinaryRoomHostingUnchanged(t *testing.T) {
	p := NewParty("ORD001")
	first, _ := p.Join("a", "a", "A", nil, "")
	second, _ := p.Join("b", "b", "B", nil, "")
	if !first.IsHost || second.IsHost {
		t.Fatal("first joiner must host an ordinary room")
	}
	p.Remove(first.MemberId)
	if !second.IsHost {
		t.Fatal("ordinary room must promote on host leave")
	}
}

func TestPermanentRoomsAreOutsideTheRoomLimit(t *testing.T) {
	s := NewPartyStore()
	if _, err := s.EnsurePermanent("PERM03", "owner", PolicyAsk); err != nil {
		t.Fatal(err)
	}
	if _, err := s.CreateWithLimit(1); err != nil {
		t.Fatalf("a permanent room counted against the limit: %v", err)
	}
	if _, err := s.CreateWithLimit(1); err == nil {
		t.Fatal("the limit no longer applies to ordinary rooms")
	}
	if _, err := s.EnsurePermanent("PERM03", "someone-else", PolicyAsk); err == nil {
		t.Fatal("another owner took a permanent room's code")
	}
	if !s.HeldByOther("PERM03", "someone-else") || s.HeldByOther("PERM03", "owner") || s.HeldByOther("FREE00", "x") {
		t.Fatal("HeldByOther is wrong")
	}
}

func TestKnocksAreBoundedAndExpire(t *testing.T) {
	p := NewParty("KNOCK1")
	now := clock.NowMs()
	for i := 0; i < MaxKnocks; i++ {
		if !p.AddKnock(&Knock{UserId: string(rune('a'+i%26)) + string(rune('A'+i/26)), CreatedMs: now}) {
			t.Fatalf("knock %d refused", i)
		}
	}
	if p.AddKnock(&Knock{UserId: "one-too-many", CreatedMs: now}) {
		t.Fatal("knocks are unbounded")
	}
	if !p.AddKnock(&Knock{UserId: "aA", CreatedMs: now}) {
		t.Fatal("a repeated knock must replace, not count")
	}
	if p.KnockOf("aA", now+KnockTTLMs+1) != nil || len(p.Knocks) != 0 {
		t.Fatal("old knocks were kept")
	}
}
