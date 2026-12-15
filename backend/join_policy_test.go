package main

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

// joinDirect posts to /join as [id] (device id == user id), with [token] as
// the rejoin Bearer credential when non-empty.
func joinDirect(t *testing.T, ts *httptest.Server, code, id, token string) (int, map[string]interface{}) {
	t.Helper()
	// ordinary rooms: no registration needed. permanent: caller should have registered.
	// Auto-register if not bot and not yet? But stranger tests expect policy denial not not_registered.
	// Register stranger so secret check passes then policy applies.
	if id != botUserId {
		if _, ok := testSecrets[id]; !ok {
			// Only register if party is permanent (to avoid polluting ordinary tests? registering is harmless)
			if p := store.Find(code); p != nil && p.Permanent {
				register(t, ts, id)
			}
		}
	}
	return postJoin(t, ts, code, id, token, testSecrets[id], "")
}

func postJoin(t *testing.T, ts *httptest.Server, code, id, token, userSecret, botSecret string) (int, map[string]interface{}) {
	t.Helper()
	req, _ := http.NewRequest(http.MethodPost, ts.URL+"/api/parties/"+code+"/join", strings.NewReader(identity(id)))
	req.Header.Set("Content-Type", "application/json")
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	if userSecret != "" {
		req.Header.Set("X-User-Secret", userSecret)
	}
	if botSecret != "" {
		req.Header.Set("X-Bot-Secret", botSecret)
	}
	res, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer res.Body.Close()
	var out map[string]interface{}
	_ = decodeBodyJSON(res, &out)
	return res.StatusCode, out
}

func decodeBodyJSON(res *http.Response, out *map[string]interface{}) error {
	b, _ := io.ReadAll(res.Body)
	if len(b) == 0 {
		return nil
	}
	return json.Unmarshal(b, out)
}

func isMember(code, deviceId string) bool {
	p := store.Find(code)
	p.Lock()
	defer p.Unlock()
	for _, m := range p.Members {
		if m.DeviceId == deviceId {
			return true
		}
	}
	return false
}

func TestJoinPrivateRoomNeedsInvite(t *testing.T) {
	ts, _ := permServer(t)
	reg, hostToken, _ := ownerOnline(t, ts, "owner")
	post(t, ts, "/api/rooms/mine/policy", `{"policy":"private"}`, hostToken)

	s, out := joinDirect(t, ts, reg.Code, "stranger", "")
	if s != 403 || out["error"] != "denied" || out["message"] != "This room is invite only." {
		t.Fatalf("private stranger: %d %v", s, out)
	}
	if isMember(reg.Code, "stranger") {
		t.Fatal("refused stranger became a member")
	}

	post(t, ts, "/api/rooms/mine/invite", `{"userId":"friend"}`, hostToken)
	s, out = joinDirect(t, ts, reg.Code, "friend", "")
	if s != 200 || out["token"] == "" || !isMember(reg.Code, "friend") {
		t.Fatalf("private invited: %d %v", s, out)
	}

	// Bot without secret fails, with env secret passes.
	t.Setenv("JAM_BOT_SECRET", "botsecret123")
	if s, out := postJoin(t, ts, reg.Code, botUserId, "", "", ""); s != 401 {
		t.Fatalf("bot without secret: %d %v", s, out)
	}
	if s, out := postJoin(t, ts, reg.Code, botUserId, "", "", "botsecret123"); s != 200 || out["token"] == "" {
		t.Fatalf("bot on private: %d %v", s, out)
	}
}

func TestJoinAskRoomNeedsKnock(t *testing.T) {
	ts, _ := permServer(t)
	reg, hostToken, _ := ownerOnline(t, ts, "owner")

	s, out := joinDirect(t, ts, reg.Code, "visitor", "")
	if s != 403 || out["error"] != "knock_required" ||
		out["message"] != "Knock first: POST /api/parties/"+reg.Code+"/knock." {
		t.Fatalf("ask stranger: %d %v", s, out)
	}
	if isMember(reg.Code, "visitor") {
		t.Fatal("refused visitor became a member")
	}

	// The knock flow still admits the same user.
	if s, k := knock(t, ts, reg.Code, "visitor"); s != 200 || k.Status != "pending" {
		t.Fatalf("knock: %d %+v", s, k)
	}
	if s, a := post(t, ts, "/api/parties/"+reg.Code+"/knock/answer", `{"knockUserId":"visitor","accept":true}`, hostToken); s != 200 || a["ok"] != true {
		t.Fatalf("accept: %d %v", s, a)
	}
	got := knockStatus(t, ts, reg.Code, "visitor")
	if got.Status != "accepted" || got.Token == "" || !isMember(reg.Code, "visitor") {
		t.Fatalf("accepted: %+v", got)
	}

	// A member rejoining with its token is not blocked by the policy.
	if s, out := joinDirect(t, ts, reg.Code, "visitor", got.Token); s != 200 || out["token"] != got.Token {
		t.Fatalf("member rejoin on ask: %d %v", s, out)
	}
	// Without the token the existing rejoin check still refuses it.
	if s, out := joinDirect(t, ts, reg.Code, "visitor", ""); s != 401 || out["error"] != "rejoin_denied" {
		t.Fatalf("member rejoin without token: %d %v", s, out)
	}
}

func TestJoinMemberRejoinOnPrivate(t *testing.T) {
	ts, _ := permServer(t)
	reg, hostToken, _ := ownerOnline(t, ts, "owner")
	post(t, ts, "/api/rooms/mine/policy", `{"policy":"public"}`, hostToken)
	_, in := knock(t, ts, reg.Code, "walker")
	post(t, ts, "/api/rooms/mine/policy", `{"policy":"private"}`, hostToken)

	// walker is a member but not invited; its token still brings it back.
	if s, out := joinDirect(t, ts, reg.Code, "walker", in.Token); s != 200 || out["token"] != in.Token {
		t.Fatalf("member rejoin on private: %d %v", s, out)
	}
	// The owner rejoining with its host token keeps host.
	s, out := joinDirect(t, ts, reg.Code, "owner", hostToken)
	if you, _ := out["you"].(map[string]interface{}); s != 200 || you["isHost"] != true {
		t.Fatalf("owner rejoin: %d %v", s, out)
	}
}

func TestJoinPublicRoomAndOwner(t *testing.T) {
	ts, _ := permServer(t)
	reg := register(t, ts, "owner")

	// The owner's first /join, without any token, is let in and made host.
	s, out := joinDirect(t, ts, reg.Code, "owner", "")
	if you, _ := out["you"].(map[string]interface{}); s != 200 || you["isHost"] != true {
		t.Fatalf("owner join: %d %v", s, out)
	}
	hostToken, _ := out["token"].(string)

	post(t, ts, "/api/rooms/mine/policy", `{"policy":"public"}`, hostToken)
	if s, out := joinDirect(t, ts, reg.Code, "walker", ""); s != 200 || out["token"] == "" {
		t.Fatalf("public stranger: %d %v", s, out)
	}
}

func TestJoinEmptyPolicyFailsClosed(t *testing.T) {
	ts, _ := permServer(t)
	reg := register(t, ts, "owner")
	p := store.Find(reg.Code)
	p.Lock()
	p.Policy = ""
	p.Unlock()
	if s, out := joinDirect(t, ts, reg.Code, "visitor", ""); s != 403 || out["error"] != "knock_required" {
		t.Fatalf("empty policy: %d %v", s, out)
	}
}

func TestJoinOrdinaryRoomUnchanged(t *testing.T) {
	ts, _ := permServer(t)
	room := createRoom(t, ts, identity("plain"))
	if s, out := joinDirect(t, ts, room.Code, "anyone", ""); s != 200 || out["token"] == "" {
		t.Fatalf("ordinary join: %d %v", s, out)
	}
}
