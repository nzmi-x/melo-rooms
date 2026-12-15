package main

import (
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
}
