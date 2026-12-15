package main

import (
	"encoding/json"
	"net/http"
	"strings"
	"testing"
)

// The room is always there: policy/invite manage it by owner secret alone, with no live party.
func TestPolicyAndInviteBySecretAlone(t *testing.T) {
	ts, _ := permServer(t)
	owner := register(t, ts, "ownerS")
	register(t, ts, "guestS")

	res, raw := postWithSecret(t, ts.URL+"/api/rooms/mine/policy", `{"policy":"private"}`, "", owner.Secret)
	if res.StatusCode != 200 || !strings.Contains(string(raw), `"private"`) {
		t.Fatalf("policy by secret: %d %s", res.StatusCode, raw)
	}
	res, raw = postWithSecret(t, ts.URL+"/api/rooms/mine/policy", `{"policy":"public"}`, "", "wrong")
	if res.StatusCode != 401 || !strings.Contains(string(raw), "bad_secret") {
		t.Fatalf("policy wrong secret: %d %s", res.StatusCode, raw)
	}
	res, raw = postWithSecret(t, ts.URL+"/api/rooms/mine/invite", `{"userId":"guestS"}`, "", owner.Secret)
	if res.StatusCode != 200 || !strings.Contains(string(raw), "guestS") {
		t.Fatalf("invite by secret: %d %s", res.StatusCode, raw)
	}
	// A secret presented alongside a bogus bearer still resolves by secret, never by the party.
	res, _ = postWithSecret(t, ts.URL+"/api/rooms/mine/policy", `{"policy":"ask"}`, "bogus-token", owner.Secret)
	if res.StatusCode != 200 {
		t.Fatalf("policy secret+bogus bearer: %d", res.StatusCode)
	}
	// Stale secret falls back to a valid host bearer instead of failing outright.
	_, hostToken, _ := ownerOnline(t, ts, "ownerS2")
	res, _ = postWithSecret(t, ts.URL+"/api/rooms/mine/policy", `{"policy":"public"}`, hostToken, "stale-wrong")
	if res.StatusCode != 200 {
		t.Fatalf("policy stale secret + valid bearer: %d", res.StatusCode)
	}
}

// The bot's userId is a public constant: it must present the bot secret in ordinary
// rooms too, or anyone could occupy its slot.
func TestBotIdentityAuthenticatedInOrdinaryRoom(t *testing.T) {
	t.Setenv("JAM_BOT_SECRET", "botsecret123")
	ts, _ := permServer(t)
	res, raw := postJSON(t, ts.URL+"/api/parties", `{"userId":"hostO","deviceId":"d-hostO","displayName":"host","name":"ordinary"}`, "")
	if res.StatusCode != 201 {
		t.Fatalf("create: %d %s", res.StatusCode, raw)
	}
	var created struct {
		Code string `json:"code"`
	}
	if err := json.Unmarshal(raw, &created); err != nil {
		t.Fatal(err)
	}
	join := `{"userId":"naz-music","deviceId":"naz-music-lite","displayName":"Naz Music"}`
	res, _ = postJSON(t, ts.URL+"/api/parties/"+created.Code+"/join", join, "")
	if res.StatusCode != 401 {
		t.Fatalf("bot join without secret: %d", res.StatusCode)
	}
	req, _ := http.NewRequest(http.MethodPost, ts.URL+"/api/parties/"+created.Code+"/join", strings.NewReader(join))
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("X-Bot-Secret", "botsecret123")
	res2, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	if res2.StatusCode != 200 {
		t.Fatalf("bot join with secret: %d", res2.StatusCode)
	}
}
