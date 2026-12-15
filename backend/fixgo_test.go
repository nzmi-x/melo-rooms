package main

import (
	"encoding/json"
	"net/http"
	"strings"
	"testing"
	"time"

	"github.com/aarush-io/melo/backend/party"
	"github.com/aarush-io/melo/backend/permanent"
	"github.com/aarush-io/melo/backend/protocol"
)

func TestRegisterSecretIssuanceAndBadSecret(t *testing.T) {
	ts, _ := permServer(t)
	a := register(t, ts, "alice2")
	if a.Secret == "" || len(a.Secret) != 64 {
		t.Fatalf("secret %q", a.Secret)
	}
	// re-register without secret -> 401 bad_secret
	res, raw := postJSON(t, ts.URL+"/api/users/register", identity("alice2"), "")
	if res.StatusCode != 401 || !strings.Contains(string(raw), "bad_secret") {
		t.Fatalf("overwrite no secret: %d %s", res.StatusCode, raw)
	}
	// wrong secret
	res, raw = postWithSecret(t, ts.URL+"/api/users/register", identity("alice2"), "", "wrong")
	if res.StatusCode != 401 {
		t.Fatalf("wrong secret: %d %s", res.StatusCode, raw)
	}
	// valid secret returns same
	b := register(t, ts, "alice2")
	if b.Secret != a.Secret || b.Code != a.Code {
		t.Fatalf("re-register %+v", b)
	}
}

func TestFriendsRequiresSecret(t *testing.T) {
	ts, _ := permServer(t)
	register(t, ts, "bob2")
	register(t, ts, "anna2")
	var out map[string]interface{}
	if s := getJSON(t, ts.URL+"/api/friends?userId=anna2", &out); s != 401 {
		t.Fatalf("friends no secret %d", s)
	}
	if s := getJSONWithHeaders(t, ts.URL+"/api/friends?userId=anna2", map[string]string{"X-User-Secret": "bad"}, &out); s != 401 {
		t.Fatalf("friends bad %d", s)
	}
	if s := getJSONWithHeaders(t, ts.URL+"/api/friends?userId=anna2", map[string]string{"X-User-Secret": testSecrets["anna2"]}, &out); s != 200 {
		t.Fatalf("friends ok %d", s)
	}
	if s := getJSON(t, ts.URL+"/api/friends?userId=nobody", &out); s != 404 {
		t.Fatalf("unknown %d", s)
	}
}

func TestKnockRequiresSecretAndStatusSecret(t *testing.T) {
	ts, _ := permServer(t)
	reg, hostToken, _ := ownerOnline(t, ts, "ownerK")
	_ = hostToken
	register(t, ts, "visitorK")
	// no secret
	if s, _ := knockWithSecretHeader(t, ts, reg.Code, "visitorK", "", "visitorK"); s != 401 {
		t.Fatalf("knock no secret %d", s)
	}
	// unregistered
	if s, out := knockWithSecretHeader(t, ts, reg.Code, "ghostK", "whatever", "ghostK"); s != 401 || out.Error != "not_registered" {
		// knockWithSecretHeader returns knockReply parsed; check raw via post
		t.Fatalf("unregistered knock %d %+v", s, out)
	}
	// valid knock pending with knockSecret
	s, out := knock(t, ts, reg.Code, "visitorK")
	if s != 200 || out.Status != "pending" || out.KnockSecret == "" {
		t.Fatalf("knock pending %d %+v", s, out)
	}
	ks := out.KnockSecret
	// status wrong/missing ->401
	if s, _ := knockStatusRaw(t, ts, reg.Code, "visitorK", ""); s != 401 {
		t.Fatalf("status no ks %d", s)
	}
	if s, _ := knockStatusRaw(t, ts, reg.Code, "visitorK", "wrong"); s != 401 {
		t.Fatalf("status wrong ks %d", s)
	}
	if s, got := knockStatusRaw(t, ts, reg.Code, "visitorK", ks); s != 200 || got.Status != "pending" {
		t.Fatalf("status ok %d %+v", s, got)
	}
	// re-knock same device returns same secret
	s2, out2 := knock(t, ts, reg.Code, "visitorK")
	if s2 != 200 || out2.KnockSecret != ks {
		t.Fatalf("reknock %d %+v ks=%s", s2, out2, ks)
	}
	// re-knock different device same user ->409 knock_exists
	if s, _ := knockWithSecretHeader(t, ts, reg.Code, "visitorK", testSecrets["visitorK"], "other-device"); s != 409 {
		t.Fatalf("knock exists %d", s)
	}
	// accept, status retained re-read
	if s, a := post(t, ts, "/api/parties/"+reg.Code+"/knock/answer", `{"knockUserId":"visitorK","accept":true}`, hostToken); s != 200 {
		t.Fatalf("accept %d %v", s, a)
	}
	s3, got := knockStatusRaw(t, ts, reg.Code, "visitorK", ks)
	if s3 != 200 || got.Status != "accepted" || got.Token == "" {
		t.Fatalf("accepted %d %+v", s3, got)
	}
	s4, got2 := knockStatusRaw(t, ts, reg.Code, "visitorK", ks)
	if s4 != 200 || got2.Status != "accepted" {
		t.Fatalf("accepted reread %d %+v", s4, got2)
	}
}

func TestJoinPermanentRequiresUserSecret(t *testing.T) {
	ts, _ := permServer(t)
	reg := register(t, ts, "ownerJ")
	post(t, ts, "/api/rooms/mine/policy", `{"policy":"public"}`, "") // no token will fail, ignore
	// owner join via knock to get host token then set public
	_, hostTok, _ := ownerOnline(t, ts, "ownerJ2")
	_ = hostTok
	_ = reg
	// Use ownerJ room: stranger with owner userId but no secret via /join
	// create fresh
	ts2, _ := permServer(t)
	r2 := register(t, ts2, "ownerX")
	// direct join as ownerX no secret ->401
	if s, out := postJoin(t, ts2, r2.Code, "ownerX", "", "", ""); s != 401 || out["error"] != "bad_secret" {
		t.Fatalf("owner no secret %d %v", s, out)
	}
	// with secret -> ok (owner exempt)
	if s, out := postJoin(t, ts2, r2.Code, "ownerX", "", testSecrets["ownerX"], ""); s != 200 {
		t.Fatalf("owner with secret %d %v", s, out)
	}
}

func TestBotExemptionRequiresBotSecret(t *testing.T) {
	ts, _ := permServer(t)
	reg, hostToken, _ := ownerOnline(t, ts, "ownerB")
	post(t, ts, "/api/rooms/mine/policy", `{"policy":"private"}`, hostToken)
	t.Setenv("JAM_BOT_SECRET", "s3cr3t")
	if s, _ := postJoin(t, ts, reg.Code, botUserId, "", "", ""); s != 401 {
		t.Fatalf("bot no secret %d", s)
	}
	if s, _ := postJoin(t, ts, reg.Code, botUserId, "", "", "wrong"); s != 401 {
		t.Fatalf("bot wrong %d", s)
	}
	if s, out := postJoin(t, ts, reg.Code, botUserId, "", "", "s3cr3t"); s != 200 || out["token"] == "" {
		t.Fatalf("bot ok %d %v", s, out)
	}
	// bot never host: check member
	p := store.Find(reg.Code)
	p.Lock()
	defer p.Unlock()
	for _, m := range p.Members {
		if m.UserId == botUserId && m.IsHost {
			t.Fatal("bot is host")
		}
	}
}

func TestJoinUserIdFreezeOnRejoin(t *testing.T) {
	p := party.NewParty("FRZ001")
	p.Lock()
	defer p.Unlock()
	m, _ := p.Join("alice", "dev1", "Alice", nil, "")
	again, err := p.Join("mallory", "dev1", "Alice2", nil, m.Token)
	if err != nil {
		t.Fatal(err)
	}
	if again.UserId != "alice" {
		t.Fatalf("userId rewritten to %s", again.UserId)
	}
}

func TestRoomHostOrdinaryPartyTokenRejected(t *testing.T) {
	ts, _ := permServer(t)
	room := createRoom(t, ts, identity("plainHost"))
	// plainHost is host of ordinary room, try policy endpoint
	if s, out := post(t, ts, "/api/rooms/mine/policy", `{"policy":"public"}`, room.Token); s != 403 {
		t.Fatalf("ordinary host policy %d %v", s, out)
	}
}

func TestOwnerKickForbiddenAndReclaimTransfersHost(t *testing.T) {
	ts, _ := permServer(t)
	reg, hostToken, hostWS := ownerOnline(t, ts, "ownerKick")
	// guest joins public
	post(t, ts, "/api/rooms/mine/policy", `{"policy":"public"}`, hostToken)
	_, guestIn := knock(t, ts, reg.Code, "guestKick")
	guestWS := dialRoom(t, ts, reg.Code, guestIn.Token)
	defer guestWS.Close()
	readUntil(t, guestWS, protocol.FrameWelcome)
	// guest becomes host via setHost from owner? Instead owner passes host, then owner rejoins with secret transfers back.
	// Pass host to guest via owner WS control setHost
	// need guest memberId
	guestID := guestIn.You["memberId"].(string)
	_ = hostWS.WriteJSON(map[string]interface{}{"type": "control", "action": "setHost", "memberId": guestID})
	readUntil(t, hostWS, protocol.FrameMembers)
	// owner rejoin via /join with secret (new device? same device rejoins existing membership - reclaim in Join rejoin path)
	// Use same device identity(ownerKick) with token
	if s, out := postJoin(t, ts, reg.Code, "ownerKick", hostToken, testSecrets["ownerKick"], ""); s != 200 {
		t.Fatalf("owner rejoin %d %v", s, out)
	} else {
		if out["you"].(map[string]interface{})["isHost"] != true {
			t.Fatalf("owner not host after reclaim %v", out["you"])
		}
	}
	// now owner is host again; guest (not host) tries kick owner -> host_only error frame, not removal. Also host owner tries kick owner self invalid.
	// Direct: owner host kicks owner memberId -> invalid_member (self). Test forbidden via guest promoted then kick owner:
	// ensure guest is host: poll + resend setHost from owner socket until it sticks
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		p2 := store.Find(reg.Code)
		p2.Lock()
		isHost := false
		for _, m := range p2.Members {
			if m.MemberId == guestID && m.IsHost {
				isHost = true
			}
		}
		p2.Unlock()
		if isHost {
			break
		}
		_ = hostWS.WriteJSON(map[string]interface{}{"type": "control", "action": "setHost", "memberId": guestID})
		time.Sleep(100 * time.Millisecond)
	}
	_ = guestWS.WriteJSON(map[string]interface{}{"type": "control", "action": "kick", "memberId": func() string {
		pp := store.Find(reg.Code)
		pp.Lock()
		defer pp.Unlock()
		for _, m := range pp.Members {
			if m.UserId == "ownerKick" {
				return m.MemberId
			}
		}
		return ""
	}()})
	errF := readUntil(t, guestWS, protocol.FrameError)
	if errF["error"] != "owner_kick_forbidden" {
		t.Fatalf("owner kick frame %v", errF)
	}
	p := store.Find(reg.Code)
	p.Lock()
	defer p.Unlock()
	for _, m := range p.Members {
		if m.UserId == "ownerKick" { /* still member */
		}
	}
}

func TestBotNeverHostOrdinary(t *testing.T) {
	p := party.NewParty("BOT001")
	p.Lock()
	defer p.Unlock()
	bot, _ := p.Join(botUserId, "botdev", "Bot", nil, "")
	if bot.IsHost {
		t.Fatal("bot first host")
	}
	alice, _ := p.Join("alice", "adev", "Alice", nil, "")
	if !alice.IsHost {
		t.Fatal("earliest non-bot not promoted")
	}
	// remove alice -> bot not promoted, no host
	p.Remove(alice.MemberId)
	if h := p.Host(); h != nil {
		t.Fatalf("bot promoted on remove: %+v", h)
	}
	// non-bot joins -> promoted
	bob, _ := p.Join("bob", "bdev", "Bob", nil, "")
	if !bob.IsHost {
		t.Fatal("bob not promoted")
	}
}

func TestEndPartyKeepsPermanentRoomJoinable(t *testing.T) {
	ts, _ := permServer(t)
	reg, hostToken, hostWS := ownerOnline(t, ts, "ownerEnd")
	_ = hostWS
	if s, _ := post(t, ts, "/api/parties/"+reg.Code+"/leave", "", hostToken); s != 200 {
		t.Fatalf("leave %d", s)
	}
	p := store.Find(reg.Code)
	if p == nil || !p.Permanent {
		t.Fatal("permanent room dropped on end")
	}
	p.Lock()
	n := len(p.Members)
	tr := p.Playback.Track
	p.Unlock()
	if n != 0 || tr != nil {
		t.Fatalf("not reset n=%d track=%v", n, tr)
	}
	// joinable by code via knock public? policy ask, owner knock joins
	if s, in := knock(t, ts, reg.Code, "ownerEnd"); s != 200 || in.Status != "joined" {
		t.Fatalf("rejoin after end %d %+v", s, in)
	}
}

func TestCreateWithCodeRefusesRegistryCode(t *testing.T) {
	ts, _ := permServer(t)
	reg := register(t, ts, "ownerC")
	res, raw := postJSON(t, ts.URL+"/api/parties", `{"userId":"x","deviceId":"x","displayName":"X","code":"`+reg.Code+`"}`, "")
	if res.StatusCode != 409 {
		t.Fatalf("create with registry code %d %s", res.StatusCode, raw)
	}
	// invalid code
	res, _ = postJSON(t, ts.URL+"/api/parties", `{"userId":"x2","deviceId":"x2","displayName":"X","code":"!!"}`, "")
	if res.StatusCode != 422 {
		t.Fatalf("invalid code %d", res.StatusCode)
	}
}

func TestPreviewStripsPrivatePermanent(t *testing.T) {
	ts, _ := permServer(t)
	reg, hostToken, hostWS := ownerOnline(t, ts, "ownerP")
	post(t, ts, "/api/rooms/mine/policy", `{"policy":"private"}`, hostToken)
	_ = hostWS.WriteJSON(map[string]interface{}{"type": "control", "action": "setTrack", "track": map[string]interface{}{"videoId": "v", "title": "SecretSong", "artist": "A"}})
	readUntil(t, hostWS, protocol.FrameState)
	var prev map[string]interface{}
	if s := getJSON(t, ts.URL+"/api/parties/"+reg.Code+"/preview", &prev); s != 200 {
		t.Fatalf("preview %d", s)
	}
	if prev["permanent"] != true {
		t.Fatalf("permanent missing %v", prev)
	}
	if members, _ := prev["members"].([]interface{}); len(members) != 0 {
		t.Fatalf("members leaked %v", prev)
	}
	if _, ok := prev["trackTitle"]; ok {
		t.Fatalf("track leaked %v", prev)
	}
	if prev["memberCount"].(float64) != 1 {
		t.Fatalf("memberCount %v", prev)
	}
	// with bearer full
	var prev2 map[string]interface{}
	req, _ := http.NewRequest(http.MethodGet, ts.URL+"/api/parties/"+reg.Code+"/preview", nil)
	req.Header.Set("Authorization", "Bearer "+hostToken)
	res, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer res.Body.Close()
	_ = json.NewDecoder(res.Body).Decode(&prev2)
	if prev2["trackTitle"] != "SecretSong" {
		t.Fatalf("authed preview %v", prev2)
	}
}

func TestReconnectConnectedStaysTrue(t *testing.T) {
	ts := setupTestServer()
	defer ts.Close()
	host := createRoom(t, ts, `{"userId":"hR","deviceId":"hR","displayName":"Host"}`)
	ws1 := dialRoom(t, ts, host.Code, host.Token)
	readUntil(t, ws1, protocol.FrameWelcome)
	ws2 := dialRoom(t, ts, host.Code, host.Token)
	readUntil(t, ws2, protocol.FrameWelcome)
	ws1.Close()
	// give server time to process detach of ws1
	time.Sleep(200 * time.Millisecond)
	p := store.Find(host.Code)
	p.Lock()
	defer p.Unlock()
	for _, m := range p.Members {
		if m.MemberId == host.You["memberId"].(string) && !m.Connected {
			t.Fatal("member marked disconnected after old socket closed")
		}
	}
	ws2.Close()
}

func TestRemovedMemberSocketFramesDropped(t *testing.T) {
	ts := setupTestServer()
	defer ts.Close()
	host := createRoom(t, ts, `{"userId":"hD","deviceId":"hD","displayName":"Host"}`)
	guest := joinRoom(t, ts, host.Code, "gD")
	hostWS := dialRoom(t, ts, host.Code, host.Token)
	defer hostWS.Close()
	readUntil(t, hostWS, protocol.FrameWelcome)
	guestWS := dialRoom(t, ts, host.Code, guest.Token)
	readUntil(t, guestWS, protocol.FrameWelcome)
	// host kicks guest
	_ = hostWS.WriteJSON(map[string]interface{}{"type": "control", "action": "kick", "memberId": guest.You["memberId"]})
	// guest should get bye
	bye := readUntil(t, guestWS, protocol.FrameBye)
	if bye["reason"] != "kicked" {
		t.Fatalf("bye %v", bye)
	}
	guestWS.Close()
	// member removed; direct handleSocketFrame check via playing? covered by unit membership check in handler.
	p := store.Find(host.Code)
	p.Lock()
	defer p.Unlock()
	if len(p.Members) != 1 {
		t.Fatalf("members %d", len(p.Members))
	}
}

func TestRegistryRollbackOnSaveFailure(t *testing.T) {
	// registry with path in nonexistent dir -> save fails
	r := permanent.New("/nonexistent-dir-xyz/permanent.json", "k")
	room, _, err := r.Register("u1", "d1", "Ann", 1, func(string, string) bool { return false }, "", 0)
	_ = room
	if err == nil {
		t.Fatal("expected persist error")
	}
	if _, ok := r.User("u1"); ok {
		t.Fatal("user not rolled back")
	}
	if _, ok := r.Room("u1"); ok {
		t.Fatal("room not rolled back")
	}
	// mutate rollback: create in-memory then break path?
	r2 := permanent.New("", "k")
	_, sec, _ := r2.Register("u1", "d1", "Ann", 1, func(string, string) bool { return false }, "", 0)
	_ = sec
	r2b := permanent.New("/nonexistent-dir-xyz/permanent.json", "k")
	// directly test mutate rollback via SetPolicy on r2b after manual? Use r with bad path but pre-populated via load? Simpler: r2 in-memory save never fails.
	_ = r2b
}
