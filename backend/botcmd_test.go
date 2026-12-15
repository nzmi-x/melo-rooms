package main

import (
	"testing"

	"github.com/gorilla/websocket"

	"github.com/aarush-io/melo/backend/protocol"
)

// botRoom opens a room with a host and a guest socket, both past welcome.
func botRoom(t *testing.T) (hostWS, guestWS *websocket.Conn, done func()) {
	t.Helper()
	ts := setupTestServer()
	host := createRoom(t, ts, `{"userId":"h","deviceId":"h","displayName":"Host"}`)
	guest := joinRoom(t, ts, host.Code, "g")
	hostWS = dialRoom(t, ts, host.Code, host.Token)
	guestWS = dialRoom(t, ts, host.Code, guest.Token)
	readUntil(t, hostWS, protocol.FrameWelcome)
	readUntil(t, guestWS, protocol.FrameWelcome)
	return hostWS, guestWS, func() {
		hostWS.Close()
		guestWS.Close()
		ts.Close()
	}
}

func botControl(fields map[string]interface{}) map[string]interface{} {
	frame := map[string]interface{}{"type": protocol.FrameControl, "action": protocol.ActionBot}
	for k, v := range fields {
		frame[k] = v
	}
	return frame
}

func TestHostBotCommandsAreBroadcast(t *testing.T) {
	cases := []struct {
		name string
		send map[string]interface{}
		want map[string]interface{}
	}{
		{"start", map[string]interface{}{"botAction": "start"},
			map[string]interface{}{"botAction": "start"}},
		{"stop ignores stray fields", map[string]interface{}{"botAction": "stop", "percent": 5, "muted": true},
			map[string]interface{}{"botAction": "stop"}},
		{"volume", map[string]interface{}{"botAction": "volume", "percent": 40},
			map[string]interface{}{"botAction": "volume", "percent": float64(40)}},
		{"volume zero", map[string]interface{}{"botAction": "volume", "percent": 0},
			map[string]interface{}{"botAction": "volume", "percent": float64(0)}},
		{"mute", map[string]interface{}{"botAction": "mute", "muted": true},
			map[string]interface{}{"botAction": "mute", "muted": true}},
		{"unmute", map[string]interface{}{"botAction": "mute", "muted": false},
			map[string]interface{}{"botAction": "mute", "muted": false}},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			hostWS, guestWS, done := botRoom(t)
			defer done()

			_ = hostWS.WriteJSON(botControl(c.send))
			for who, ws := range map[string]*websocket.Conn{"host": hostWS, "guest": guestWS} {
				got := readUntil(t, ws, protocol.FrameBotCmd)
				if len(got) != len(c.want)+1 {
					t.Fatalf("%s: unexpected fields in %v", who, got)
				}
				for k, v := range c.want {
					if got[k] != v {
						t.Fatalf("%s: %s = %v, want %v (frame %v)", who, k, got[k], v, got)
					}
				}
			}
		})
	}
}

func TestBadBotCommandsAreRejected(t *testing.T) {
	cases := []struct {
		name    string
		byGuest bool
		send    map[string]interface{}
		errCode string
	}{
		{"guest cannot start the bot", true, map[string]interface{}{"botAction": "start"}, "host_only"},
		{"missing botAction", false, map[string]interface{}{}, "bad_bot_command"},
		{"unknown botAction", false, map[string]interface{}{"botAction": "dance"}, "bad_bot_command"},
		{"botAction not a string", false, map[string]interface{}{"botAction": 1}, "bad_bot_command"},
		{"volume missing percent", false, map[string]interface{}{"botAction": "volume"}, "bad_bot_command"},
		{"volume above 100", false, map[string]interface{}{"botAction": "volume", "percent": 101}, "bad_bot_command"},
		{"volume below 0", false, map[string]interface{}{"botAction": "volume", "percent": -1}, "bad_bot_command"},
		{"volume fractional", false, map[string]interface{}{"botAction": "volume", "percent": 50.5}, "bad_bot_command"},
		{"volume as string", false, map[string]interface{}{"botAction": "volume", "percent": "50"}, "bad_bot_command"},
		{"mute missing muted", false, map[string]interface{}{"botAction": "mute"}, "bad_bot_command"},
		{"mute not a bool", false, map[string]interface{}{"botAction": "mute", "muted": "true"}, "bad_bot_command"},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			hostWS, guestWS, done := botRoom(t)
			defer done()

			sender, other := hostWS, guestWS
			if c.byGuest {
				sender, other = guestWS, hostWS
			}
			_ = sender.WriteJSON(botControl(c.send))
			got := readUntil(t, sender, protocol.FrameError)
			if got["error"] != c.errCode {
				t.Fatalf("error = %v, want %s", got["error"], c.errCode)
			}
			if msg, _ := got["message"].(string); msg == "" {
				t.Fatalf("error frame needs a message: %v", got)
			}

			// Nothing was broadcast: the first botcmd anyone sees is this
			// follow-up, which the host sends after the rejection.
			_ = hostWS.WriteJSON(botControl(map[string]interface{}{"botAction": "stop"}))
			for _, ws := range []*websocket.Conn{sender, other} {
				if first := readUntil(t, ws, protocol.FrameBotCmd); first["botAction"] != "stop" {
					t.Fatalf("a rejected command was broadcast: %v", first)
				}
			}
		})
	}
}

func TestBotCommandLeavesPartyStateAlone(t *testing.T) {
	hostWS, _, done := botRoom(t)
	defer done()

	// Between the bot command and the sync reply the host must see only the
	// botcmd: no state, queue or activity frame. Members frames from the
	// sockets arriving may interleave and are skipped.
	_ = hostWS.WriteJSON(botControl(map[string]interface{}{"botAction": "start"}))
	_ = hostWS.WriteJSON(map[string]interface{}{"type": protocol.FrameSync})
	want := []string{protocol.FrameBotCmd, protocol.FrameState}
	for len(want) > 0 {
		var frame map[string]interface{}
		if err := hostWS.ReadJSON(&frame); err != nil {
			t.Fatal(err)
		}
		if frame["type"] == protocol.FrameMembers {
			continue
		}
		if frame["type"] != want[0] {
			t.Fatalf("expected %s, got %v", want[0], frame)
		}
		want = want[1:]
	}
}
