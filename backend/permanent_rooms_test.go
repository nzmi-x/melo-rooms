package main

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"

	"github.com/gorilla/websocket"

	"github.com/aarush-io/melo/backend/codes"
	"github.com/aarush-io/melo/backend/party"
	"github.com/aarush-io/melo/backend/permanent"
	"github.com/aarush-io/melo/backend/protocol"
)

const testRoomSecret = "test-secret"

// permServer is a loopback server with a fresh party store and a registry
// persisted to a temporary file.
func permServer(t *testing.T) (*httptest.Server, string) {
	t.Helper()
	path := filepath.Join(t.TempDir(), "permanent.json")
	testSecrets = map[string]string{}
	testKnockSecrets = map[string]string{}
	store = party.NewPartyStore()
	store.RegistryCodeOwner = func(code string) bool { _, _, ok := registry.OwnerOfCode(code); return ok }
	registry = permanent.New(path, testRoomSecret)
	store.RegistryCodeOwner = func(code string) bool { _, _, ok := registry.OwnerOfCode(code); return ok }
	ts := setupTestServer()
	t.Cleanup(ts.Close)
	return ts, path
}

type registered struct {
	UserId  string   `json:"userId"`
	Code    string   `json:"code"`
	Policy  string   `json:"policy"`
	Invited []string `json:"invited"`
	Secret  string   `json:"secret"`
}

// secrets cache for test helpers
var testSecrets = map[string]string{}
var testKnockSecrets = map[string]string{}

func secretFor(id string) string { return testSecrets[id] }

func postWithSecret(t *testing.T, target, body, token, userSecret string) (*http.Response, []byte) {
	t.Helper()
	req, _ := http.NewRequest(http.MethodPost, target, strings.NewReader(body))
	req.Header.Set("Content-Type", "application/json")
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	if userSecret != "" {
		req.Header.Set("X-User-Secret", userSecret)
	}
	res, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("POST %s: %v", target, err)
	}
	var buf bytes.Buffer
	_, _ = buf.ReadFrom(res.Body)
	res.Body.Close()
	return res, buf.Bytes()
}

func identity(id string) string {
	return `{"userId":"` + id + `","deviceId":"` + id + `","displayName":"` + id + `"}`
}

func register(t *testing.T, ts *httptest.Server, id string) registered {
	t.Helper()
	res, raw := postWithSecret(t, ts.URL+"/api/users/register", identity(id), "", testSecrets[id])
	if res.StatusCode != http.StatusOK {
		t.Fatalf("register %s: %d %s", id, res.StatusCode, raw)
	}
	var out registered
	if err := json.Unmarshal(raw, &out); err != nil {
		t.Fatal(err)
	}
	if out.Secret != "" {
		testSecrets[id] = out.Secret
	}
	return out
}

func ensureRegistered(t *testing.T, ts *httptest.Server, id string) {
	t.Helper()
	if _, ok := testSecrets[id]; !ok {
		register(t, ts, id)
	}
}

type knockReply struct {
	Status      string                 `json:"status"`
	KnockSecret string                 `json:"knockSecret"`
	Error       string                 `json:"error"`
	Code        string                 `json:"code"`
	Token       string                 `json:"token"`
	You         map[string]interface{} `json:"you"`
	Party       map[string]interface{} `json:"party"`
}

func knock(t *testing.T, ts *httptest.Server, code, id string) (int, knockReply) {
	t.Helper()
	ensureRegistered(t, ts, id)
	res, raw := postWithSecret(t, ts.URL+"/api/parties/"+code+"/knock", identity(id), "", testSecrets[id])
	var out knockReply
	_ = json.Unmarshal(raw, &out)
	if out.KnockSecret != "" {
		testKnockSecrets[code+":"+id] = out.KnockSecret
	}
	return res.StatusCode, out
}

func knockWithSecretHeader(t *testing.T, ts *httptest.Server, code, id, userSecret, device string) (int, knockReply) {
	t.Helper()
	body := `{"userId":"` + id + `","deviceId":"` + device + `","displayName":"` + id + `"}`
	if device == "" {
		body = identity(id)
	}
	res, raw := postWithSecret(t, ts.URL+"/api/parties/"+code+"/knock", body, "", userSecret)
	var out knockReply
	_ = json.Unmarshal(raw, &out)
	if out.KnockSecret != "" {
		testKnockSecrets[code+":"+id] = out.KnockSecret
	}
	return res.StatusCode, out
}

func getJSON(t *testing.T, target string, dst interface{}) int {
	t.Helper()
	res, err := http.Get(target)
	if err != nil {
		t.Fatal(err)
	}
	defer res.Body.Close()
	if err := json.NewDecoder(res.Body).Decode(dst); err != nil {
		t.Fatalf("GET %s: %v", target, err)
	}
	return res.StatusCode
}

func getJSONWithHeaders(t *testing.T, target string, headers map[string]string, dst interface{}) int {
	t.Helper()
	req, _ := http.NewRequest(http.MethodGet, target, nil)
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	res, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer res.Body.Close()
	_ = json.NewDecoder(res.Body).Decode(dst)
	return res.StatusCode
}

func knockStatus(t *testing.T, ts *httptest.Server, code, id string) knockReply {
	t.Helper()
	var out knockReply
	ks := testKnockSecrets[code+":"+id]
	hdr := map[string]string{}
	if ks != "" {
		hdr["X-Knock-Secret"] = ks
	}
	if s := getJSONWithHeaders(t, ts.URL+"/api/parties/"+code+"/knock/status?userId="+id, hdr, &out); s != http.StatusOK {
		t.Fatalf("status: %d", s)
	}
	return out
}

func knockStatusRaw(t *testing.T, ts *httptest.Server, code, id, knockSecret string) (int, knockReply) {
	t.Helper()
	var out knockReply
	hdr := map[string]string{}
	if knockSecret != "" {
		hdr["X-Knock-Secret"] = knockSecret
	}
	s := getJSONWithHeaders(t, ts.URL+"/api/parties/"+code+"/knock/status?userId="+id, hdr, &out)
	return s, out
}

func post(t *testing.T, ts *httptest.Server, path, body, token string) (int, map[string]interface{}) {
	t.Helper()
	res, raw := postJSON(t, ts.URL+path, body, token)
	out := map[string]interface{}{}
	_ = json.Unmarshal(raw, &out)
	return res.StatusCode, out
}

// ownerOnline registers [id], enters its room as host and opens the host
// socket past welcome.
func ownerOnline(t *testing.T, ts *httptest.Server, id string) (registered, string, *websocket.Conn) {
	t.Helper()
	reg := register(t, ts, id)
	status, in := knock(t, ts, reg.Code, id)
	if status != http.StatusOK || in.Status != "joined" || in.You["isHost"] != true {
		t.Fatalf("owner knock: %d %+v", status, in)
	}
	ws := dialRoom(t, ts, reg.Code, in.Token)
	t.Cleanup(func() { ws.Close() })
	readUntil(t, ws, protocol.FrameWelcome)
	return reg, in.Token, ws
}

func TestRegisterHTTP(t *testing.T) {
	ts, _ := permServer(t)
	a := register(t, ts, "alice")
	b := register(t, ts, "alice")
	if a.Code != b.Code || a.Code != codes.DeriveCode(testRoomSecret, "alice") {
		t.Fatalf("codes %s %s", a.Code, b.Code)
	}
	if a.UserId != "alice" || a.Policy != "ask" || a.Invited == nil || len(a.Invited) != 0 {
		t.Fatalf("register reply %+v", a)
	}
	p := store.Find(a.Code)
	if p == nil || !p.Permanent || p.OwnerUserId != "alice" || p.Policy != "ask" {
		t.Fatalf("live party %+v", p)
	}
	if s, _ := post(t, ts, "/api/users/register", `{"userId":"","deviceId":"d","displayName":"x"}`, ""); s != http.StatusUnprocessableEntity {
		t.Fatalf("invalid register: %d", s)
	}
}

func TestPolicyEndpoint(t *testing.T) {
	ts, _ := permServer(t)
	reg, hostToken, _ := ownerOnline(t, ts, "owner")
	if s, out := post(t, ts, "/api/rooms/mine/policy", `{"policy":"public"}`, hostToken); s != 200 || out["policy"] != "public" {
		t.Fatalf("policy: %d %v", s, out)
	}
	if store.Find(reg.Code).Policy != "public" {
		t.Fatal("party policy not updated")
	}
	if room, _ := registry.Room("owner"); room.Policy != "public" {
		t.Fatal("registry policy not updated")
	}
	if s, _ := post(t, ts, "/api/rooms/mine/policy", `{"policy":"open"}`, hostToken); s != 422 {
		t.Fatalf("bad policy: %d", s)
	}
	if s, _ := post(t, ts, "/api/rooms/mine/policy", `{"policy":"ask"}`, ""); s != 401 {
		t.Fatalf("no token: %d", s)
	}
	if s, _ := post(t, ts, "/api/rooms/mine/policy", `{"policy":"ask"}`, "nope"); s != 401 {
		t.Fatalf("bad token: %d", s)
	}
	// A guest of the (now public) room is not its host.
	_, guest := knock(t, ts, reg.Code, "guest")
	if s, out := post(t, ts, "/api/rooms/mine/policy", `{"policy":"ask"}`, guest.Token); s != 403 || out["error"] != "host_only" {
		t.Fatalf("guest policy: %d %v", s, out)
	}
}

func TestKnockPublicAndPrivate(t *testing.T) {
	ts, _ := permServer(t)
	reg, hostToken, _ := ownerOnline(t, ts, "owner")

	post(t, ts, "/api/rooms/mine/policy", `{"policy":"public"}`, hostToken)
	s, in := knock(t, ts, reg.Code, "walker")
	if s != 200 || in.Status != "joined" || in.Token == "" || in.Code != reg.Code ||
		in.You["isHost"] != false || in.Party["code"] != reg.Code {
		t.Fatalf("public knock: %d %+v", s, in)
	}

	post(t, ts, "/api/rooms/mine/policy", `{"policy":"private"}`, hostToken)
	if s, out := knock(t, ts, reg.Code, "stranger"); s != 403 || out.Status != "denied" {
		t.Fatalf("private stranger: %d %+v", s, out)
	}
	if s, out := post(t, ts, "/api/rooms/mine/invite", `{"userId":"friend"}`, hostToken); s != 200 {
		t.Fatalf("invite: %d %v", s, out)
	}
	if s, in := knock(t, ts, reg.Code, "friend"); s != 200 || in.Status != "joined" || in.Token == "" {
		t.Fatalf("private invited: %d %+v", s, in)
	}

	if s, out := knock(t, ts, "ZZZZZZ", "friend"); s != 404 || out.Error != "no_such_party" {
		t.Fatalf("unknown code: %d %+v", s, out)
	}
	ordinary := createRoom(t, ts, identity("plain"))
	if s, out := knock(t, ts, ordinary.Code, "friend"); s != 404 || out.Error != "no_such_party" {
		t.Fatalf("ordinary room: %d %+v", s, out)
	}
}

func TestKnockAskHostOffline(t *testing.T) {
	ts, _ := permServer(t)
	reg := register(t, ts, "owner")
	// No host member at all.
	if s, out := knock(t, ts, reg.Code, "visitor"); s != 409 || out.Status != "host_offline" {
		t.Fatalf("no host: %d %+v", s, out)
	}
	// A host member whose socket is not open.
	if _, in := knock(t, ts, reg.Code, "owner"); in.You["isHost"] != true {
		t.Fatalf("owner is not host: %+v", in)
	}
	if s, out := knock(t, ts, reg.Code, "visitor"); s != 409 || out.Status != "host_offline" {
		t.Fatalf("host offline: %d %+v", s, out)
	}
	if got := knockStatus(t, ts, reg.Code, "visitor"); got.Status != "none" {
		t.Fatalf("a knock was stored: %+v", got)
	}
	if n := len(store.Find(reg.Code).Knocks); n != 0 {
		t.Fatalf("%d knocks stored", n)
	}
}

func TestKnockAskAcceptAndDeny(t *testing.T) {
	ts, _ := permServer(t)
	reg, hostToken, hostWS := ownerOnline(t, ts, "owner")

	if s, out := knock(t, ts, reg.Code, "visitor"); s != 200 || out.Status != "pending" {
		t.Fatalf("knock: %d %+v", s, out)
	}
	frame := readUntil(t, hostWS, FrameKnock)
	if frame["userId"] != "visitor" || frame["displayName"] != "visitor" {
		t.Fatalf("knock frame %v", frame)
	}
	if got := knockStatus(t, ts, reg.Code, "visitor"); got.Status != "pending" {
		t.Fatalf("status: %+v", got)
	}

	answer := func(token, body string) (int, map[string]interface{}) {
		return post(t, ts, "/api/parties/"+reg.Code+"/knock/answer", body, token)
	}
	if s, _ := answer(hostToken, `{"knockUserId":"nobody","accept":true}`); s != 404 {
		t.Fatalf("no pending knock: %d", s)
	}
	if s, _ := answer("", `{"knockUserId":"visitor","accept":true}`); s != 401 {
		t.Fatalf("no token: %d", s)
	}
	if s, out := answer(hostToken, `{"knockUserId":"visitor","accept":true}`); s != 200 || out["ok"] != true {
		t.Fatalf("accept: %d %v", s, out)
	}
	members := readUntil(t, hostWS, protocol.FrameMembers)
	if list, _ := members["members"].([]interface{}); len(list) != 2 {
		t.Fatalf("members after accept: %v", members)
	}

	got := knockStatus(t, ts, reg.Code, "visitor")
	if got.Status != "accepted" || got.Token == "" || got.Code != reg.Code || got.You["userId"] != "visitor" || got.Party["code"] != reg.Code {
		t.Fatalf("accepted status: %+v", got)
	}
	// The token opens the room's socket.
	guestWS := dialRoom(t, ts, reg.Code, got.Token)
	defer guestWS.Close()
	welcome := readUntil(t, guestWS, protocol.FrameWelcome)
	if you, _ := welcome["you"].(map[string]interface{}); you["userId"] != "visitor" {
		t.Fatalf("welcome %v", welcome)
	}
	if again := knockStatus(t, ts, reg.Code, "visitor"); again.Status != "accepted" {
		t.Fatalf("accepted knock should be retained until TTL: %+v", again)
	}

	// A member who is not host cannot answer.
	knock(t, ts, reg.Code, "second")
	if s, out := answer(got.Token, `{"knockUserId":"second","accept":true}`); s != 403 || out["error"] != "host_only" {
		t.Fatalf("guest answer: %d %v", s, out)
	}
	if s, _ := answer(hostToken, `{"knockUserId":"second","accept":false}`); s != 200 {
		t.Fatalf("deny: %d", s)
	}
	if got := knockStatus(t, ts, reg.Code, "second"); got.Status != "denied" || got.Token != "" {
		t.Fatalf("denied status: %+v", got)
	}
	if got := knockStatus(t, ts, reg.Code, "second"); got.Status != "denied" {
		t.Fatalf("denied knock should be retained until TTL: %+v", got)
	}
}

func TestInviteAndRevokeKicks(t *testing.T) {
	ts, _ := permServer(t)
	reg, hostToken, hostWS := ownerOnline(t, ts, "owner")
	post(t, ts, "/api/rooms/mine/policy", `{"policy":"private"}`, hostToken)

	for _, id := range []string{"friend", "friend", "other"} {
		post(t, ts, "/api/rooms/mine/invite", `{"userId":"`+id+`"}`, hostToken)
	}
	if room, _ := registry.Room("owner"); len(room.Invited) != 2 {
		t.Fatalf("invites not deduplicated: %v", room.Invited)
	}
	if s, _ := post(t, ts, "/api/rooms/mine/invite", `{"userId":"  "}`, hostToken); s != 422 {
		t.Fatalf("blank invite: %d", s)
	}

	_, in := knock(t, ts, reg.Code, "friend")
	friendWS := dialRoom(t, ts, reg.Code, in.Token)
	defer friendWS.Close()
	readUntil(t, friendWS, protocol.FrameWelcome)
	readUntil(t, hostWS, protocol.FrameMembers)

	s, out := post(t, ts, "/api/rooms/mine/revoke", `{"userId":"friend"}`, hostToken)
	if list, _ := out["invited"].([]interface{}); s != 200 || len(list) != 1 || list[0] != "other" {
		t.Fatalf("revoke: %d %v", s, out)
	}
	if bye := readUntil(t, friendWS, protocol.FrameBye); bye["reason"] != "kicked" {
		t.Fatalf("bye %v", bye)
	}
	for {
		m := readUntil(t, hostWS, protocol.FrameMembers)
		if list, _ := m["members"].([]interface{}); len(list) == 1 {
			break
		}
	}
	if n := len(store.Find(reg.Code).Members); n != 1 {
		t.Fatalf("%d members after revoke", n)
	}
	if s, out := knock(t, ts, reg.Code, "friend"); s != 403 || out.Status != "denied" {
		t.Fatalf("revoked knock: %d %+v", s, out)
	}
}

type friendsReply struct {
	Friends []struct {
		UserId      string `json:"userId"`
		DisplayName string `json:"displayName"`
		Room        *struct {
			Code        string `json:"code"`
			Policy      string `json:"policy"`
			Invited     bool   `json:"invited"`
			Live        bool   `json:"live"`
			MemberCount int    `json:"memberCount"`
			Listening   *struct {
				Playing bool   `json:"playing"`
				Title   string `json:"title"`
				Artist  string `json:"artist"`
			} `json:"listening"`
		} `json:"room"`
	} `json:"friends"`
}

func TestFriendsList(t *testing.T) {
	ts, _ := permServer(t)
	reg, hostToken, hostWS := ownerOnline(t, ts, "bob")
	idle := register(t, ts, "carol")
	register(t, ts, "anna")
	post(t, ts, "/api/rooms/mine/invite", `{"userId":"anna"}`, hostToken)
	_ = hostWS.WriteJSON(map[string]interface{}{
		"type": "control", "action": "setTrack", "isPlaying": true,
		"track": map[string]interface{}{"videoId": "v1", "title": "Song", "artist": "Singer"},
	})
	readUntil(t, hostWS, protocol.FrameState)

	var got friendsReply
	if s := getJSONWithHeaders(t, ts.URL+"/api/friends?userId=anna", map[string]string{"X-User-Secret": testSecrets["anna"]}, &got); s != 200 {
		t.Fatalf("friends: %d", s)
	}
	if len(got.Friends) != 2 || got.Friends[0].UserId != "bob" || got.Friends[1].UserId != "carol" {
		t.Fatalf("friends %+v", got.Friends)
	}
	bob := got.Friends[0]
	if bob.DisplayName != "bob" || bob.Room == nil || bob.Room.Code != reg.Code || bob.Room.Policy != "ask" ||
		!bob.Room.Invited || !bob.Room.Live || bob.Room.MemberCount != 1 ||
		bob.Room.Listening == nil || !bob.Room.Listening.Playing || bob.Room.Listening.Title != "Song" || bob.Room.Listening.Artist != "Singer" {
		t.Fatalf("bob %+v %+v", bob, bob.Room)
	}
	carol := got.Friends[1]
	if carol.Room == nil || carol.Room.Code != idle.Code || carol.Room.Invited || !carol.Room.Live ||
		carol.Room.MemberCount != 0 || carol.Room.Listening != nil {
		t.Fatalf("carol %+v", carol.Room)
	}

	// The invited flag is the requester's.
	var forCarol friendsReply
	getJSONWithHeaders(t, ts.URL+"/api/friends?userId=carol", map[string]string{"X-User-Secret": testSecrets["carol"]}, &forCarol)
	if forCarol.Friends[0].UserId != "anna" || forCarol.Friends[1].Room.Invited {
		t.Fatalf("carol's view %+v", forCarol.Friends)
	}

	var missing map[string]interface{}
	if s := getJSON(t, ts.URL+"/api/friends?userId=nobody", &missing); s != 404 || missing["error"] != "unknown_user" {
		t.Fatalf("unknown: %d %v", s, missing)
	}
	if s := getJSON(t, ts.URL+"/api/friends", &missing); s != 404 {
		t.Fatalf("missing userId: %d", s)
	}
}

func TestRegistryRestoreRecreatesRooms(t *testing.T) {
	ts, path := permServer(t)
	_, hostToken, _ := ownerOnline(t, ts, "owner")
	post(t, ts, "/api/rooms/mine/policy", `{"policy":"private"}`, hostToken)
	post(t, ts, "/api/rooms/mine/invite", `{"userId":"friend"}`, hostToken)
	want, _ := registry.Room("owner")

	// A restart: a fresh store and the registry read back from the file.
	store = party.NewPartyStore()
	loaded, err := permanent.Load(path, testRoomSecret)
	if err != nil {
		t.Fatal(err)
	}
	registry = loaded
	restorePermanentRooms()

	p := store.Find(want.Code)
	if p == nil || !p.Permanent || p.OwnerUserId != "owner" || p.Policy != "private" || len(p.Members) != 0 {
		t.Fatalf("restored party %+v", p)
	}
	if s, in := knock(t, ts, want.Code, "friend"); s != 200 || in.Status != "joined" {
		t.Fatalf("invite lost: %d %+v", s, in)
	}
	if s, out := knock(t, ts, want.Code, "stranger"); s != 403 || out.Status != "denied" {
		t.Fatalf("stranger: %d %+v", s, out)
	}
}

func TestKnockBringsBackAnEndedRoom(t *testing.T) {
	ts, _ := permServer(t)
	reg := register(t, ts, "owner")
	store.Drop(reg.Code)
	if s, in := knock(t, ts, reg.Code, "owner"); s != 200 || in.Status != "joined" || in.You["isHost"] != true {
		t.Fatalf("knock on ended room: %d %+v", s, in)
	}
	if p := store.Find(reg.Code); p == nil || !p.Permanent {
		t.Fatal("room not recreated")
	}
}
