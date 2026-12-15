package main

import (
	"errors"
	"log"
	"net/http"
	"strings"

	"github.com/aarush-io/melo/backend/clock"
	"github.com/aarush-io/melo/backend/codes"
	"github.com/aarush-io/melo/backend/config"
	"github.com/aarush-io/melo/backend/party"
	"github.com/aarush-io/melo/backend/permanent"
	"github.com/aarush-io/melo/backend/protocol"
)

// FrameKnock tells a room's members that somebody asks to come in.
const FrameKnock = "knock"

// registry holds the registered users and their permanent rooms. main()
// replaces it with the one loaded from JAM_PERMANENT_FILE; until then (and in
// tests that do not set their own) it lives in memory only.
//
// Lock order: the registry is never called with a party lock held.
var registry = permanent.New("", config.RoomSecret)

// No limiter of their own on these routes: none of them creates more than one
// room per registered user, and registration is bounded by the request size
// and the service-wide limits, like the join and preview endpoints.
func registerPermanentRoutes(mux *http.ServeMux) {
	mux.HandleFunc("POST /api/users/register", handleRegisterUser)
	mux.HandleFunc("GET /api/friends", handleFriends)
	mux.HandleFunc("POST /api/rooms/mine/policy", handleRoomPolicy)
	mux.HandleFunc("POST /api/rooms/mine/invite", handleRoomInvite)
	mux.HandleFunc("POST /api/rooms/mine/revoke", handleRoomRevoke)
	mux.HandleFunc("POST /api/parties/{code}/knock", handleKnock)
	mux.HandleFunc("GET /api/parties/{code}/knock/status", handleKnockStatus)
	mux.HandleFunc("POST /api/parties/{code}/knock/answer", handleKnockAnswer)
}

// restorePermanentRooms brings every registered room back as an empty
// permanent party, at startup.
func restorePermanentRooms() {
	for owner, room := range registry.Rooms() {
		if _, _, err := ensurePermanentParty(owner, room); err != nil {
			log.Printf("permanent room of %s not restored: %v", owner, err)
		}
	}
}

// ensurePermanentParty returns [owner]'s live permanent party, creating it
// when there is none. A stored code that another room holds meanwhile (an
// ordinary room took it while the permanent one was ended) moves the room to
// its next free derived code.
func ensurePermanentParty(owner string, room permanent.Room) (*party.Party, permanent.Room, error) {
	p, err := store.EnsurePermanent(room.Code, owner, room.Policy)
	if err == nil {
		return p, room, nil
	}
	room, err = registry.Reassign(owner, store.HeldByOther)
	if err != nil {
		return nil, room, err
	}
	p, err = store.EnsurePermanent(room.Code, owner, room.Policy)
	return p, room, err
}

// ownedParty is [owner]'s live permanent party, or nil.
func ownedParty(owner string, room permanent.Room) *party.Party {
	p := store.Find(room.Code)
	if p == nil || !p.Permanent || p.OwnerUserId != owner {
		return nil
	}
	return p
}

func writePartyError(w http.ResponseWriter, err error) {
	var pe *party.PartyError
	if errors.As(err, &pe) {
		jsonError(w, pe.Status, pe.Code, pe.Message)
		return
	}
	jsonError(w, http.StatusInternalServerError, "server_error", err.Error())
}

func writeRegistryError(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, permanent.ErrNoRoom):
		jsonError(w, http.StatusNotFound, "no_room", "You have no permanent room yet.")
	case errors.Is(err, permanent.ErrNoCode):
		jsonError(w, http.StatusServiceUnavailable, "code_exhausted", "Could not allocate a room code.")
	default:
		log.Printf("permanent rooms: %v", err)
		jsonError(w, http.StatusInternalServerError, "persist_failed", "Could not save your room.")
	}
}

func handleRegisterUser(w http.ResponseWriter, r *http.Request) {
	var req protocol.JoinRequest
	if !decodeJSONBody(w, r, &req) {
		return
	}
	if err := req.Validate(); err != nil {
		jsonError(w, http.StatusUnprocessableEntity, "validation_error", err.Error())
		return
	}
	room, err := registry.Register(req.UserId, req.DeviceId, req.DisplayName, clock.NowMs(), store.HeldByOther)
	if err != nil {
		writeRegistryError(w, err)
		return
	}
	_, room, err = ensurePermanentParty(req.UserId, room)
	if err != nil {
		writeRegistryError(w, err)
		return
	}
	jsonResponse(w, http.StatusOK, map[string]interface{}{
		"userId":  req.UserId,
		"code":    room.Code,
		"policy":  room.Policy,
		"invited": room.Invited,
	})
}

func handleFriends(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	me := strings.TrimSpace(r.URL.Query().Get("userId"))
	if _, ok := registry.User(me); me == "" || !ok {
		jsonError(w, http.StatusNotFound, "unknown_user", "That user is not registered.")
		return
	}
	friends := make([]map[string]interface{}, 0)
	for _, e := range registry.Entries() {
		if e.UserId == me {
			continue
		}
		var roomWire interface{}
		if e.Room != nil {
			live, memberCount := false, 0
			var listening interface{}
			if p := ownedParty(e.UserId, *e.Room); p != nil {
				p.Lock()
				live = true
				memberCount = len(p.Members)
				if t := p.Playback.Track; t != nil {
					listening = map[string]interface{}{
						"playing": p.Playback.IsPlaying,
						"title":   t.Title,
						"artist":  t.Artist,
					}
				}
				p.Unlock()
			}
			roomWire = map[string]interface{}{
				"code":        e.Room.Code,
				"policy":      e.Room.Policy,
				"invited":     e.Room.IsInvited(me),
				"live":        live,
				"memberCount": memberCount,
				"listening":   listening,
			}
		}
		friends = append(friends, map[string]interface{}{
			"userId":      e.UserId,
			"displayName": e.User.DisplayName,
			"room":        roomWire,
		})
	}
	jsonResponse(w, http.StatusOK, map[string]interface{}{"friends": friends})
}

// roomHost authenticates the bearer token against every live party and
// returns the userId of the member it belongs to, who must be that party's
// host and own a permanent room. It writes the error response itself.
func roomHost(w http.ResponseWriter, r *http.Request) (string, permanent.Room, bool) {
	token := parseBearerToken(r)
	if token == "" {
		jsonError(w, http.StatusUnauthorized, "unauthorized", "Missing bearer token.")
		return "", permanent.Room{}, false
	}
	found, isHost, owner := false, false, ""
	for _, p := range store.All() {
		p.Lock()
		m, err := p.Authenticate(token)
		if err == nil {
			found, isHost, owner = true, m.IsHost, m.UserId
		}
		p.Unlock()
		if found {
			break
		}
	}
	if !found {
		jsonError(w, http.StatusUnauthorized, "bad_token", "This device is not a member of any party.")
		return "", permanent.Room{}, false
	}
	if !isHost {
		jsonError(w, http.StatusForbidden, "host_only", "Only the host can change the room.")
		return "", permanent.Room{}, false
	}
	room, ok := registry.Room(owner)
	if !ok {
		jsonError(w, http.StatusNotFound, "no_room", "You have no permanent room yet.")
		return "", permanent.Room{}, false
	}
	return owner, room, true
}

func handleRoomPolicy(w http.ResponseWriter, r *http.Request) {
	owner, _, ok := roomHost(w, r)
	if !ok {
		return
	}
	var req struct {
		Policy string `json:"policy"`
	}
	if !decodeJSONBody(w, r, &req) {
		return
	}
	if !party.ValidPolicy(req.Policy) {
		jsonError(w, http.StatusUnprocessableEntity, "invalid_policy", "Policy must be public, ask or private.")
		return
	}
	room, err := registry.SetPolicy(owner, req.Policy)
	if err != nil {
		writeRegistryError(w, err)
		return
	}
	if p := ownedParty(owner, room); p != nil {
		p.Lock()
		p.Policy = room.Policy
		p.Unlock()
	}
	jsonResponse(w, http.StatusOK, map[string]interface{}{"policy": room.Policy})
}

// guestFromBody reads the {userId} body of invite and revoke.
func guestFromBody(w http.ResponseWriter, r *http.Request) (string, bool) {
	var req struct {
		UserId string `json:"userId"`
	}
	if !decodeJSONBody(w, r, &req) {
		return "", false
	}
	guest := strings.TrimSpace(req.UserId)
	if guest == "" || len(guest) > 128 {
		jsonError(w, http.StatusUnprocessableEntity, "validation_error", "userId must be between 1 and 128 characters")
		return "", false
	}
	return guest, true
}

func handleRoomInvite(w http.ResponseWriter, r *http.Request) {
	owner, _, ok := roomHost(w, r)
	if !ok {
		return
	}
	guest, ok := guestFromBody(w, r)
	if !ok {
		return
	}
	room, err := registry.Invite(owner, guest)
	if err != nil {
		writeRegistryError(w, err)
		return
	}
	jsonResponse(w, http.StatusOK, map[string]interface{}{"invited": room.Invited})
}

func handleRoomRevoke(w http.ResponseWriter, r *http.Request) {
	owner, _, ok := roomHost(w, r)
	if !ok {
		return
	}
	guest, ok := guestFromBody(w, r)
	if !ok {
		return
	}
	room, err := registry.Revoke(owner, guest)
	if err != nil {
		writeRegistryError(w, err)
		return
	}
	// A revoked guest who is in the room leaves it as a kicked listener does.
	if p := ownedParty(owner, room); p != nil {
		p.Lock()
		kicked := false
		for id, m := range p.Members {
			if m.UserId == guest && !m.IsHost {
				kicked = kickMember(p, id) || kicked
			}
		}
		var members map[string]interface{}
		if kicked {
			members = membersFrame(p)
		}
		p.Unlock()
		if kicked {
			hubInst.Broadcast(p.Code, members, "")
		}
	}
	jsonResponse(w, http.StatusOK, map[string]interface{}{"invited": room.Invited})
}

// knockParty is the live permanent party under [code], brought back first when
// the code is a registered room's and its party is not live.
func knockParty(code string) *party.Party {
	p := store.Find(code)
	if p == nil {
		if owner, room, ok := registry.OwnerOfCode(code); ok {
			if made, _, err := ensurePermanentParty(owner, room); err == nil && made.Code == code {
				p = made
			}
		}
	}
	if p == nil || !p.Permanent {
		return nil
	}
	return p
}

// botUserId is the fixed identity the Discord bot (dj) joins rooms under. It
// is trusted to enter any permanent room directly, whatever its policy, so
// the room's host can summon the bot without inviting it first.
const botUserId = "naz-music"

// joinPolicyDenial decides whether a direct POST /join into [p] must be
// refused by the room's admission policy. Ordinary rooms have no policy and
// are never refused here. Called with [p] locked; [invited] is whether the
// caller is on the room's invite list (read from the registry beforehand).
//
// The policy only gates a join that would create a new membership. A device
// that is already a member goes through Join's rejoin path untouched, which
// admits it only with the token that membership was issued (and refuses it
// with rejoin_denied otherwise), so a member is never locked out by policy.
func joinPolicyDenial(p *party.Party, req *protocol.JoinRequest, invited bool) (code, msg string, denied bool) {
	if !p.Permanent {
		return "", "", false
	}
	for _, m := range p.Members {
		if m.DeviceId == req.DeviceId {
			return "", "", false
		}
	}
	if req.UserId == p.OwnerUserId || req.UserId == botUserId || p.Policy == party.PolicyPublic {
		return "", "", false
	}
	if p.Policy == party.PolicyPrivate {
		if invited {
			return "", "", false
		}
		return "denied", "This room is invite only.", true
	}
	// Ask, and an empty or unknown policy on a permanent room (fail closed).
	return "knock_required", "Knock first: POST /api/parties/" + p.Code + "/knock.", true
}

func admittedWire(status string, p *party.Party, m *party.Member) map[string]interface{} {
	return map[string]interface{}{
		"status": status,
		"code":   p.Code,
		"token":  m.Token,
		"you":    m.ToWire(),
		"party":  p.ToWire(),
	}
}

func handleKnock(w http.ResponseWriter, r *http.Request) {
	code := codes.Normalise(r.PathValue("code"))
	var req protocol.JoinRequest
	if !decodeJSONBody(w, r, &req) {
		return
	}
	if err := req.Validate(); err != nil {
		jsonError(w, http.StatusUnprocessableEntity, "validation_error", err.Error())
		return
	}
	p := knockParty(code)
	if p == nil {
		jsonError(w, http.StatusNotFound, "no_such_party", "No party with that code.")
		return
	}
	invited := false
	if room, ok := registry.Room(p.OwnerUserId); ok {
		invited = room.IsInvited(req.UserId)
	}

	p.Lock()
	alreadyIn := false
	for _, m := range p.Members {
		if m.DeviceId == req.DeviceId {
			alreadyIn = true
		}
	}
	// A device already in the room rejoins with its token, whatever the
	// policy; Join refuses it without the right one.
	admit := alreadyIn || req.UserId == p.OwnerUserId || p.Policy == party.PolicyPublic ||
		(p.Policy == party.PolicyPrivate && invited)
	if admit {
		m, err := p.Join(req.UserId, req.DeviceId, req.DisplayName, req.AvatarUrl, parseBearerToken(r))
		if err != nil {
			p.Unlock()
			writePartyError(w, err)
			return
		}
		p.ForgetKnock(req.UserId)
		out := admittedWire("joined", p, m)
		members := membersFrame(p)
		p.Unlock()
		hubInst.Broadcast(p.Code, members, "")
		jsonResponse(w, http.StatusOK, out)
		return
	}
	if p.Policy == party.PolicyPrivate {
		p.Unlock()
		jsonResponse(w, http.StatusForbidden, map[string]interface{}{"status": "denied", "error": "denied"})
		return
	}
	// Ask (and any policy this server does not know, to fail closed).
	if host := p.Host(); host == nil || !host.Connected {
		p.Unlock()
		jsonResponse(w, http.StatusConflict, map[string]interface{}{"status": "host_offline", "error": "host_offline"})
		return
	}
	now := clock.NowMs()
	if !p.AddKnock(&party.Knock{
		UserId: req.UserId, DeviceId: req.DeviceId, DisplayName: req.DisplayName,
		AvatarUrl: req.AvatarUrl, CreatedMs: now,
	}) {
		p.Unlock()
		jsonError(w, http.StatusTooManyRequests, "too_many_knocks", "Too many people are waiting at this room.")
		return
	}
	p.Unlock()
	hubInst.Broadcast(p.Code, map[string]interface{}{
		"type": FrameKnock, "userId": req.UserId, "displayName": req.DisplayName,
	}, "")
	jsonResponse(w, http.StatusOK, map[string]interface{}{"status": "pending"})
}

func handleKnockStatus(w http.ResponseWriter, r *http.Request) {
	userId := strings.TrimSpace(r.URL.Query().Get("userId"))
	if userId == "" || len(userId) > 128 {
		jsonError(w, http.StatusUnprocessableEntity, "validation_error", "userId must be between 1 and 128 characters")
		return
	}
	p := store.Find(r.PathValue("code"))
	if p == nil || !p.Permanent {
		jsonError(w, http.StatusNotFound, "no_such_party", "No party with that code.")
		return
	}
	p.Lock()
	k := p.KnockOf(userId, clock.NowMs())
	var out map[string]interface{}
	switch {
	case k == nil:
		out = map[string]interface{}{"status": "none"}
	case k.State == party.KnockPending:
		out = map[string]interface{}{"status": "pending"}
	case k.State == party.KnockDenied:
		p.ForgetKnock(userId)
		out = map[string]interface{}{"status": "denied"}
	default:
		p.ForgetKnock(userId)
		if m := p.Members[k.MemberId]; m != nil {
			out = admittedWire("accepted", p, m)
		} else {
			// Admitted, then gone again (removed, or expired before the poll).
			out = map[string]interface{}{"status": "none"}
		}
	}
	p.Unlock()
	jsonResponse(w, http.StatusOK, out)
}

func handleKnockAnswer(w http.ResponseWriter, r *http.Request) {
	token := parseBearerToken(r)
	if token == "" {
		jsonError(w, http.StatusUnauthorized, "unauthorized", "Missing bearer token.")
		return
	}
	p := store.Find(r.PathValue("code"))
	if p == nil || !p.Permanent {
		jsonError(w, http.StatusNotFound, "no_such_party", "No party with that code.")
		return
	}
	var req struct {
		KnockUserId string `json:"knockUserId"`
		Accept      *bool  `json:"accept"`
	}
	if !decodeJSONBody(w, r, &req) {
		return
	}
	req.KnockUserId = strings.TrimSpace(req.KnockUserId)
	if req.KnockUserId == "" || req.Accept == nil {
		jsonError(w, http.StatusUnprocessableEntity, "validation_error", "knockUserId and accept are required.")
		return
	}

	p.Lock()
	host, err := p.Authenticate(token)
	if err != nil {
		p.Unlock()
		writePartyError(w, err)
		return
	}
	if !host.IsHost {
		p.Unlock()
		jsonError(w, http.StatusForbidden, "host_only", "Only the host can answer a knock.")
		return
	}
	now := clock.NowMs()
	k := p.KnockOf(req.KnockUserId, now)
	if k == nil || k.State != party.KnockPending {
		p.Unlock()
		jsonError(w, http.StatusNotFound, "no_knock", "Nobody with that id is knocking.")
		return
	}
	var members map[string]interface{}
	if *req.Accept {
		m, err := p.Join(k.UserId, k.DeviceId, k.DisplayName, k.AvatarUrl, "")
		if err != nil {
			// The knock stays pending, so the host can try again.
			p.Unlock()
			writePartyError(w, err)
			return
		}
		k.State = party.KnockAccepted
		k.MemberId = m.MemberId
		members = membersFrame(p)
	} else {
		k.State = party.KnockDenied
	}
	k.UpdatedMs = now
	p.Unlock()
	if members != nil {
		hubInst.Broadcast(p.Code, members, "")
	}
	jsonResponse(w, http.StatusOK, map[string]interface{}{"ok": true})
}
