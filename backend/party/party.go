package party

import (
	"crypto/rand"
	"crypto/subtle"
	"encoding/hex"
	"fmt"
	"sort"
	"sync"

	"github.com/aarush-io/melo/backend/clock"
	"github.com/aarush-io/melo/backend/codes"
	"github.com/aarush-io/melo/backend/config"
)

// PartyError represents an error with an HTTP status code and wire error code.
type PartyError struct {
	Status  int    `json:"status"`
	Code    string `json:"error"`
	Message string `json:"message"`
}

func (e *PartyError) Error() string {
	return e.Message
}

func NewPartyError(status int, code, message string) *PartyError {
	return &PartyError{Status: status, Code: code, Message: message}
}

// Track represents a song with metadata needed for display and synchronization.
type Track struct {
	VideoId      string  `json:"videoId"`
	Title        string  `json:"title"`
	Artist       string  `json:"artist"`
	Album        string  `json:"album,omitempty"`
	ThumbnailUrl *string `json:"thumbnailUrl,omitempty"`
	DurationMs   *int64  `json:"durationMs,omitempty"`
	FromAutoplay bool    `json:"fromAutoplay"`
	// AddedBy is the name of whoever put the song in the queue. The server
	// sets it; a value sent by a device is ignored.
	AddedBy string `json:"addedBy,omitempty"`
}

func TrackFromWire(raw map[string]interface{}) *Track {
	if raw == nil {
		return nil
	}
	vid, _ := raw["videoId"].(string)
	if vid == "" {
		return nil
	}
	if len(vid) > 128 {
		vid = vid[:128]
	}

	title, _ := raw["title"].(string)
	if len(title) > 300 {
		title = title[:300]
	}

	artist, _ := raw["artist"].(string)
	if len(artist) > 300 {
		artist = artist[:300]
	}

	album, _ := raw["album"].(string)
	if len(album) > 300 {
		album = album[:300]
	}

	var thumbPtr *string
	if t, ok := raw["thumbnailUrl"].(string); ok && t != "" {
		if len(t) > 1000 {
			t = t[:1000]
		}
		thumbPtr = &t
	}

	var durPtr *int64
	if d, ok := raw["durationMs"].(float64); ok && d > 0 {
		dur := int64(d)
		durPtr = &dur
	}

	fromAutoplay, _ := raw["fromAutoplay"].(bool)

	return &Track{
		VideoId:      vid,
		Title:        title,
		Artist:       artist,
		Album:        album,
		ThumbnailUrl: thumbPtr,
		DurationMs:   durPtr,
		FromAutoplay: fromAutoplay,
	}
}

// PlaybackState tracks playhead, playback mode, anchor timestamps, and queue sequencing.
type PlaybackState struct {
	Track           *Track   `json:"track"`
	Queue           []*Track `json:"-"`
	QueueIndex      int      `json:"queueIndex"`
	IsPlaying       bool     `json:"isPlaying"`
	PositionMs      int64    `json:"positionMs"`
	AnchorMs        int64    `json:"anchorMs"`
	Seq             int      `json:"seq"`
	QueueSeq        int      `json:"queueSeq"`
	UpdatedBy       *string  `json:"updatedBy"`
	UpdatedAtMs     int64    `json:"updatedAtMs"`
	StartedBy       *string  `json:"startedBy"`
	StartedByName   *string  `json:"startedByName"`
	AutoplayEnabled bool     `json:"autoplayEnabled"`
}

func NewPlaybackState() *PlaybackState {
	now := clock.NowMs()
	return &PlaybackState{
		Queue:       make([]*Track, 0),
		QueueIndex:  -1,
		AnchorMs:    now,
		UpdatedAtMs: now,
	}
}

func (p *PlaybackState) PositionAt(serverMs int64) int64 {
	if !p.IsPlaying {
		return p.PositionMs
	}
	elapsed := serverMs - p.AnchorMs
	if elapsed < 0 {
		elapsed = 0
	}
	pos := p.PositionMs + elapsed
	if p.Track != nil && p.Track.DurationMs != nil && *p.Track.DurationMs > 0 {
		if pos > *p.Track.DurationMs {
			return *p.Track.DurationMs
		}
	}
	return pos
}

func (p *PlaybackState) touch(memberId *string) {
	p.Seq++
	p.UpdatedBy = memberId
	p.UpdatedAtMs = clock.NowMs()
}

func (p *PlaybackState) touchQueue(memberId *string) {
	p.QueueSeq++
	p.UpdatedBy = memberId
	p.UpdatedAtMs = clock.NowMs()
}

func (p *PlaybackState) Play(memberId *string, positionMs *int64) {
	now := clock.NowMs()
	startAt := p.PositionAt(now)
	if positionMs != nil {
		startAt = *positionMs
	}
	if startAt < 0 {
		startAt = 0
	}
	p.PositionMs = startAt
	p.IsPlaying = true
	p.AnchorMs = now + int64(config.PlayLeadMs)
	p.touch(memberId)
}

func (p *PlaybackState) Pause(memberId *string, positionMs *int64) {
	now := clock.NowMs()
	pauseAt := p.PositionAt(now)
	if positionMs != nil {
		pauseAt = *positionMs
	}
	if pauseAt < 0 {
		pauseAt = 0
	}
	p.PositionMs = pauseAt
	p.IsPlaying = false
	p.AnchorMs = now
	p.touch(memberId)
}

func (p *PlaybackState) Seek(memberId *string, positionMs int64) {
	if positionMs < 0 {
		positionMs = 0
	}
	p.PositionMs = positionMs
	lead := int64(0)
	if p.IsPlaying {
		lead = int64(config.PlayLeadMs)
	}
	p.AnchorMs = clock.NowMs() + lead
	p.touch(memberId)
}

func (p *PlaybackState) SetTrack(
	memberId *string,
	track *Track,
	positionMs int64,
	isPlaying bool,
	queueIndex *int,
	memberName *string,
) {
	p.Track = track
	if positionMs < 0 {
		positionMs = 0
	}
	p.PositionMs = positionMs
	p.IsPlaying = isPlaying && track != nil
	lead := int64(0)
	if p.IsPlaying {
		lead = int64(config.PlayLeadMs)
	}
	p.AnchorMs = clock.NowMs() + lead

	if queueIndex != nil && *queueIndex >= 0 && *queueIndex < len(p.Queue) &&
		track != nil && p.Queue[*queueIndex].VideoId == track.VideoId {
		p.QueueIndex = *queueIndex
	} else if track != nil {
		p.QueueIndex = nearestIndexOf(p.Queue, track.VideoId, p.QueueIndex)
	} else if queueIndex != nil {
		p.QueueIndex = *queueIndex
	}

	p.StartedBy = memberId
	p.StartedByName = memberName
	p.touch(memberId)
}

func (p *PlaybackState) SetQueue(memberId *string, queue []*Track, queueIndex int) {
	// The sender's own index wins when it names the playing track. Searching
	// from the top instead found the copy of that track already in history
	// whenever it had played before, and every device then showed what came
	// after that old copy as still to come.
	if p.Track != nil {
		if queueIndex < 0 || queueIndex >= len(queue) || queue[queueIndex].VideoId != p.Track.VideoId {
			queueIndex = nearestIndexOf(queue, p.Track.VideoId, queueIndex)
		}
	}

	if queueIndex >= 0 && queueIndex < len(queue) {
		pastAndCurrent := queue[:queueIndex+1]
		endUpcoming := queueIndex + 1 + config.MaxUpcomingQueue
		if endUpcoming > len(queue) {
			endUpcoming = len(queue)
		}
		upcoming := queue[queueIndex+1 : endUpcoming]
		newQ := make([]*Track, 0, len(pastAndCurrent)+len(upcoming))
		newQ = append(newQ, pastAndCurrent...)
		newQ = append(newQ, upcoming...)
		p.Queue = newQ
		p.QueueIndex = queueIndex
	} else {
		maxLen := config.MaxQueueLength
		if len(queue) < maxLen {
			maxLen = len(queue)
		}
		p.Queue = queue[:maxLen]
		if queueIndex >= 0 && queueIndex < len(p.Queue) {
			p.QueueIndex = queueIndex
		} else {
			p.QueueIndex = -1
		}
	}
	p.touchQueue(memberId)
}

// nearestIndexOf finds videoId in queue closest to around: the slot right after
// it first (the queue moving on), then the one before it (going back), then
// the nearest copy either way. A queue can hold one track twice, once played
// and once to come, and the first copy from the top is the wrong one as often
// as not.
func nearestIndexOf(queue []*Track, videoId string, around int) int {
	if around+1 >= 0 && around+1 < len(queue) && queue[around+1].VideoId == videoId {
		return around + 1
	}
	if around-1 >= 0 && around-1 < len(queue) && queue[around-1].VideoId == videoId {
		return around - 1
	}
	best := -1
	bestDistance := 0
	for i, item := range queue {
		if item.VideoId != videoId {
			continue
		}
		distance := i - around
		if distance < 0 {
			// Behind the needle costs a little more than ahead of it.
			distance = -distance*2 + 1
		}
		if best == -1 || distance < bestDistance {
			best = i
			bestDistance = distance
		}
	}
	return best
}

// withoutQueuedAutoplay drops AutoPlay suggestions that are already waiting
// after the current track, or repeated within the batch. Two devices can both
// believe they supply AutoPlay for a moment (a host reconnecting), and one can
// retry before its first batch has echoed back; either way the same station
// arrives twice and the queue shows every suggestion twice. Tracks somebody
// queued by hand are never filtered: queueing a song twice is allowed.
func withoutQueuedAutoplay(queue []*Track, queueIndex int, tracks []*Track) []*Track {
	waiting := make(map[string]bool)
	for i := queueIndex + 1; i < len(queue); i++ {
		if i >= 0 {
			waiting[queue[i].VideoId] = true
		}
	}
	out := make([]*Track, 0, len(tracks))
	for _, t := range tracks {
		if t == nil {
			continue
		}
		if t.FromAutoplay {
			if waiting[t.VideoId] {
				continue
			}
			waiting[t.VideoId] = true
		}
		out = append(out, t)
	}
	return out
}

func (p *PlaybackState) AddUpcoming(memberId *string, tracks []*Track, playNext bool) (bool, string) {
	toAdd := withoutQueuedAutoplay(p.Queue, p.QueueIndex, tracks)
	if len(toAdd) == 0 && len(tracks) > 0 {
		// Every suggestion is already waiting in the queue: a second supplier,
		// or the same one retrying before its first batch came back. Nothing to
		// do is not a refusal, so the sender's echo wait still completes.
		return true, ""
	}
	if len(toAdd) == 0 {
		return false, "no_tracks"
	}

	// Songs somebody picked play before filler (the host's album or playlist
	// running on, autoplay): a pick goes after the current song and the picks
	// already waiting, as "Add to queue" does on a phone.
	start := p.QueueIndex + 1
	if start < 0 {
		start = 0
	}
	if start > len(p.Queue) {
		start = len(p.Queue)
	}
	filler := true
	for _, t := range toAdd {
		filler = filler && t.FromAutoplay
	}
	insertAt := start
	if filler {
		// More autoplay simply runs on at the end.
		insertAt = len(p.Queue)
	} else if !playNext {
		for insertAt < len(p.Queue) && !p.Queue[insertAt].FromAutoplay {
			insertAt++
		}
	}

	// A full queue makes room for picks by dropping filler from its end; only
	// a queue full of picks turns a song away.
	upcoming := len(p.Queue) - start
	for !filler && upcoming+len(toAdd) > config.MaxUpcomingQueue {
		last := len(p.Queue) - 1
		if last < insertAt || last < start || !p.Queue[last].FromAutoplay {
			break
		}
		p.Queue = p.Queue[:last]
		upcoming--
	}
	slotsLeft := config.MaxUpcomingQueue - upcoming
	if slotsLeft <= 0 {
		return false, "queue_full"
	}
	if len(toAdd) > slotsLeft {
		toAdd = toAdd[:slotsLeft]
	}
	if insertAt > len(p.Queue) {
		insertAt = len(p.Queue)
	}

	newQ := make([]*Track, 0, len(p.Queue)+len(toAdd))
	newQ = append(newQ, p.Queue[:insertAt]...)
	newQ = append(newQ, toAdd...)
	newQ = append(newQ, p.Queue[insertAt:]...)
	p.Queue = newQ

	p.touchQueue(memberId)
	return true, ""
}

func (p *PlaybackState) RemoveUpcoming(memberId *string, videoId string) bool {
	match := -1
	for i, item := range p.Queue {
		if item.VideoId == videoId {
			match = i
			break
		}
	}
	if match == -1 || match == p.QueueIndex {
		return false
	}

	p.Queue = append(p.Queue[:match], p.Queue[match+1:]...)
	if p.QueueIndex > match {
		p.QueueIndex--
	}
	p.touchQueue(memberId)
	return true
}

func (p *PlaybackState) ClearUpcoming(memberId *string) bool {
	if p.QueueIndex >= 0 {
		if len(p.Queue) <= p.QueueIndex+1 {
			return false
		}
		p.Queue = p.Queue[:p.QueueIndex+1]
	} else {
		if len(p.Queue) == 0 {
			return false
		}
		p.Queue = p.Queue[:0]
	}
	p.touchQueue(memberId)
	return true
}

func (p *PlaybackState) MoveUpcoming(memberId *string, fromIdx, toIdx int, videoId string) bool {
	if videoId != "" {
		match := -1
		for i, item := range p.Queue {
			if item.VideoId == videoId {
				match = i
				break
			}
		}
		if match == -1 {
			return false
		}
		fromIdx = match
	}

	if fromIdx < 0 || fromIdx >= len(p.Queue) || toIdx < 0 || toIdx >= len(p.Queue) {
		return false
	}
	if fromIdx <= p.QueueIndex || toIdx <= p.QueueIndex {
		return false
	}
	if fromIdx == toIdx {
		return true
	}

	item := p.Queue[fromIdx]
	p.Queue = append(p.Queue[:fromIdx], p.Queue[fromIdx+1:]...)
	// Insert at toIdx
	newQ := make([]*Track, 0, len(p.Queue)+1)
	newQ = append(newQ, p.Queue[:toIdx]...)
	newQ = append(newQ, item)
	newQ = append(newQ, p.Queue[toIdx:]...)
	p.Queue = newQ

	p.touchQueue(memberId)
	return true
}

func (p *PlaybackState) Step(memberId *string, delta int, memberName *string) bool {
	target := p.QueueIndex + delta
	if target < 0 || target >= len(p.Queue) {
		return false
	}
	p.SetTrack(memberId, p.Queue[target], 0, true, &target, memberName)
	return true
}

func (p *PlaybackState) ToWire(serverMs int64) map[string]interface{} {
	var trackWire interface{}
	if p.Track != nil {
		trackWire = p.Track
	}

	return map[string]interface{}{
		"seq":                 p.Seq,
		"track":               trackWire,
		"queueSeq":            p.QueueSeq,
		"queueIndex":          p.QueueIndex,
		"queueLength":         len(p.Queue),
		"isPlaying":           p.IsPlaying,
		"positionMs":          p.PositionMs,
		"anchorMs":            p.AnchorMs,
		"effectivePositionMs": p.PositionAt(serverMs),
		"updatedBy":           p.UpdatedBy,
		"startedBy":           p.StartedBy,
		"startedByName":       p.StartedByName,
		"autoplayEnabled":     p.AutoplayEnabled,
		"updatedAtMs":         p.UpdatedAtMs,
	}
}

// SetAutoplay changes the party-wide AutoPlay choice. It belongs to playback
// state so a replacement AutoPlay supplier can continue after the host leaves.
func (p *PlaybackState) SetAutoplay(memberId *string, enabled bool) {
	if p.AutoplayEnabled == enabled {
		return
	}
	p.AutoplayEnabled = enabled
	p.UpdatedBy = memberId
	p.UpdatedAtMs = clock.NowMs()
}

func (p *PlaybackState) QueueToWire() map[string]interface{} {
	return map[string]interface{}{
		"seq":   p.QueueSeq,
		"index": p.QueueIndex,
		"items": p.Queue,
	}
}

// Member represents a joined device.
type Member struct {
	MemberId          string  `json:"memberId"`
	UserId            string  `json:"userId"`
	DeviceId          string  `json:"-"`
	DisplayName       string  `json:"displayName"`
	AvatarUrl         *string `json:"avatarUrl,omitempty"`
	Token             string  `json:"-"`
	IsHost            bool    `json:"isHost"`
	Connected         bool    `json:"connected"`
	JoinedAtMs        int64   `json:"joinedAtMs"`
	LastSeenMs        int64   `json:"lastSeenMs"`
	ControlBudget     float64 `json:"-"`
	ControlBudgetAtMs int64   `json:"-"`
	FrameBudget       float64 `json:"-"`
	FrameBudgetAtMs   int64   `json:"-"`
}

func (m *Member) ToWire() map[string]interface{} {
	return map[string]interface{}{
		"memberId":    m.MemberId,
		"userId":      m.UserId,
		"displayName": m.DisplayName,
		"avatarUrl":   m.AvatarUrl,
		"isHost":      m.IsHost,
		"connected":   m.Connected,
		"joinedAtMs":  m.JoinedAtMs,
		"lastSeenMs":  m.LastSeenMs,
	}
}

// Party holds members and playback state for a single room code.
type Party struct {
	mu         sync.Mutex
	Code       string
	Members    map[string]*Member
	Playback   *PlaybackState
	MaxMembers int
	// HostOnlyControl restricts every playback and queue action to the host.
	//
	// Deliberately on Party rather than on PlaybackState: it changes rarely and
	// PlaybackState.ToWire rides the heartbeat to every device every few
	// seconds. It travels with MaxMembers on the members frame instead, which
	// is only sent when something about the membership actually changes.
	HostOnlyControl bool
	// GuestsCanQueue lets members other than the host add songs while
	// HostOnlyControl holds everything else.
	GuestsCanQueue bool
	// Name is the room's title, shown to members and in the discoverable list.
	Name string
	// Discoverable rooms are listed by GET /api/parties; the rest are reached
	// only through their code.
	Discoverable bool
	CreatedAtMs  int64
	TouchedAtMs  int64
	EmptySinceMs *int64
	// OwnerUserId and Permanent are set when a permanent room is created and
	// never change afterwards, so they may be read without the party lock.
	OwnerUserId string
	// Permanent rooms never expire; their idle members still do.
	Permanent bool
	// Policy is the admission policy of a permanent room: PolicyPublic,
	// PolicyAsk or PolicyPrivate. Empty for an ordinary room.
	Policy string
	// Knocks are the knock requests on a permanent room, by userId.
	Knocks map[string]*Knock
	// PendingKickTarget/Frame queued under lock, flushed after unlock by main.
	PendingKickTarget string
	PendingKickFrame  map[string]interface{}
}

// BotUserId is fixed bot identity never host.
const BotUserId = "naz-music"

// Admission policies of a permanent room.
const (
	PolicyPublic  = "public"
	PolicyAsk     = "ask"
	PolicyPrivate = "private"
)

// ValidPolicy reports whether [policy] is one a permanent room can have.
func ValidPolicy(policy string) bool {
	return policy == PolicyPublic || policy == PolicyAsk || policy == PolicyPrivate
}

// Knock states.
const (
	KnockPending  = "pending"
	KnockAccepted = "accepted"
	KnockDenied   = "denied"
)

// KnockTTLMs is how long a knock is kept, whatever its state, before it is
// forgotten.
const KnockTTLMs = int64(10 * 60 * 1000)

// MaxKnocks caps the knocks a party holds at once, so knocks under ever new
// userIds cannot grow it without bound.
const MaxKnocks = 50

// Knock is somebody asking to enter an "ask" room.
type Knock struct {
	UserId      string
	DeviceId    string
	DisplayName string
	AvatarUrl   *string
	CreatedMs   int64
	// UpdatedMs is when the knock was made or last answered; the TTL runs
	// from it, so an answer gives the knocker the full TTL to collect it.
	UpdatedMs int64
	State     string
	// MemberId is the member the accept created; its token answers the
	// knocker's status poll.
	MemberId string
	// Secret is knockSecret issued to knocker, checked on status poll.
	Secret string `json:"-"`
}

// PruneKnocks forgets knocks older than KnockTTLMs.
func (p *Party) PruneKnocks(now int64) {
	for id, k := range p.Knocks {
		if now-k.UpdatedMs > KnockTTLMs {
			delete(p.Knocks, id)
		}
	}
}

// AddKnock records a pending knock, replacing any earlier one by the same
// user. False when the party already holds MaxKnocks other knocks.
func (p *Party) AddKnock(k *Knock) bool {
	k.UpdatedMs = k.CreatedMs
	p.PruneKnocks(k.CreatedMs)
	if p.Knocks == nil {
		p.Knocks = make(map[string]*Knock)
	}
	if _, again := p.Knocks[k.UserId]; !again && len(p.Knocks) >= MaxKnocks {
		return false
	}
	k.State = KnockPending
	p.Knocks[k.UserId] = k
	return true
}

// KnockOf is the live knock of [userId], or nil.
func (p *Party) KnockOf(userId string, now int64) *Knock {
	p.PruneKnocks(now)
	return p.Knocks[userId]
}

// ForgetKnock drops the knock of [userId].
func (p *Party) ForgetKnock(userId string) {
	delete(p.Knocks, userId)
}

func NewParty(code string) *Party {
	return NewPartyWithMaxMembers(code, config.MaxMembers)
}

func NewPartyWithMaxMembers(code string, maxMembers int) *Party {
	if maxMembers < 2 || maxMembers > 10 {
		maxMembers = 5
	}
	now := clock.NowMs()
	empty := now
	return &Party{
		Code:         code,
		Members:      make(map[string]*Member),
		Playback:     NewPlaybackState(),
		MaxMembers:   maxMembers,
		CreatedAtMs:  now,
		TouchedAtMs:  now,
		EmptySinceMs: &empty,
	}
}

func (p *Party) Lock()   { p.mu.Lock() }
func (p *Party) Unlock() { p.mu.Unlock() }

// ResetForEnd clears members and playback for permanent endParty reuse.
func (p *Party) ResetForEnd() {
	p.Members = make(map[string]*Member)
	p.Playback = NewPlaybackState()
	p.Knocks = make(map[string]*Knock)
	p.refreshEmptiness()
	p.Touch()
}

func (p *Party) Touch() {
	p.TouchedAtMs = clock.NowMs()
}

func (p *Party) Host() *Member {
	for _, m := range p.Members {
		if m.IsHost {
			return m
		}
	}
	return nil
}

// Join creates a member, or returns the existing one when the device is
// already in the party.
//
// Rejoining has to prove it is the same device session, because the device id
// is derived from the install and is not a secret: anyone who learns it would
// otherwise be handed that member's token — host included. [rejoinToken] is the
// token issued when the membership was created, and a rejoin without a matching
// one is refused rather than quietly creating a second member or taking over the
// first.
//
// The token is deliberately *not* rotated on a successful rejoin. Rotating it
// would make a retry after a lost response fail with the token the client still
// holds, leaving that device locked out until its stale member expires; keeping
// it makes rejoin idempotent, and it is replaced only when the membership itself
// goes away.
func (p *Party) Join(userId, deviceId, displayName string, avatarUrl *string, rejoinToken string) (*Member, error) {
	now := clock.NowMs()
	// Rejoining device check
	for _, m := range p.Members {
		if m.DeviceId == deviceId {
			if subtle.ConstantTimeCompare([]byte(m.Token), []byte(rejoinToken)) != 1 {
				// Nothing is mutated on this path: a wrong or missing credential
				// must leave the membership exactly as it was.
				return nil, NewPartyError(401, "rejoin_denied", "This device is already in that party. Rejoin from the app it was joined from.")
			}
			m.DisplayName = displayName
			m.AvatarUrl = avatarUrl
			// Freeze UserId on rejoin: never rewrite to different userId.
			m.LastSeenMs = now
			p.reclaimHost(m)
			p.Touch()
			return m, nil
		}
	}

	if len(p.Members) >= p.MaxMembers {
		return nil, NewPartyError(409, "party_full", fmt.Sprintf("This party is full (%d devices).", p.MaxMembers))
	}

	m := &Member{
		MemberId:          randomHex(8),
		UserId:            userId,
		DeviceId:          deviceId,
		DisplayName:       displayName,
		AvatarUrl:         avatarUrl,
		Token:             randomToken(24),
		IsHost:            len(p.Members) == 0 && !p.Permanent && userId != BotUserId,
		Connected:         false,
		JoinedAtMs:        now,
		LastSeenMs:        now,
		ControlBudget:     config.ControlRatePerSecond,
		ControlBudgetAtMs: now,
		FrameBudget:       config.FrameRatePerSecond,
		FrameBudgetAtMs:   now,
	}
	p.Members[m.MemberId] = m
	p.reclaimHost(m)
	p.Touch()
	return m, nil
}

// reclaimHost makes the owner of a permanent room its host when the room has
// none. Only the owner is ever made host of a permanent room implicitly: a
// listener arriving first does not take it, and the host leaving promotes
// nobody (see Remove).
func (p *Party) reclaimHost(m *Member) {
	if m.UserId == BotUserId {
		return
	}
	if p.Permanent {
		if m.UserId == p.OwnerUserId {
			if h := p.Host(); h != nil && h != m {
				h.IsHost = false
			}
			m.IsHost = true
		}
		return
	}
	// If no non-bot host exists and m is non-bot, promote earliest non-bot member.
	if p.Host() == nil {
		// earliest non-bot (including possibly m if it's earliest)
		var earliest *Member
		for _, cand := range p.Members {
			if cand.UserId == BotUserId {
				continue
			}
			if earliest == nil || cand.JoinedAtMs < earliest.JoinedAtMs {
				earliest = cand
			}
		}
		if earliest != nil {
			earliest.IsHost = true
		}
	}
}

func (p *Party) SetMaxMembers(member *Member, maxMembers int) error {
	if !member.IsHost {
		return NewPartyError(403, "host_only", "Only the host can change the party size.")
	}
	if maxMembers < 2 || maxMembers > 10 {
		return NewPartyError(422, "invalid_capacity", "Party size must be between 2 and 10.")
	}
	if maxMembers < len(p.Members) {
		return NewPartyError(409, "party_too_small", "Party size cannot be smaller than the current member count.")
	}
	p.MaxMembers = maxMembers
	p.Touch()
	return nil
}

// SetHostOnlyControl restricts the music to the host, or hands it back to
// everyone. Host-only, like SetMaxMembers: a listener who could turn this off
// is not restricted by it.
func (p *Party) SetHostOnlyControl(member *Member, enabled bool) error {
	if !member.IsHost {
		return NewPartyError(403, "host_only", "Only the host can change who controls the music.")
	}
	if p.HostOnlyControl == enabled {
		return nil
	}
	p.HostOnlyControl = enabled
	p.Touch()
	return nil
}

// MayControl reports whether this member is allowed to drive playback and the
// queue right now.
//
// The host always may. Everyone else may until the host says otherwise — which
// is the behaviour this feature shipped with and stays the default for a party
// that never touches the setting.
func (p *Party) MayControl(member *Member) bool {
	return !p.HostOnlyControl || member.IsHost
}

// MayControlAction is [MayControl] for one action: adding songs stays open to
// everyone while GuestsCanQueue is on.
func (p *Party) MayControlAction(member *Member, action string) bool {
	if p.MayControl(member) {
		return true
	}
	return p.GuestsCanQueue && action == "queueAdd"
}

// ListingWire is the room as the discoverable list shows it.
func (p *Party) ListingWire() map[string]interface{} {
	hostName := ""
	if host := p.Host(); host != nil {
		hostName = host.DisplayName
	}
	listing := map[string]interface{}{
		"code":        p.Code,
		"name":        p.Name,
		"hostName":    hostName,
		"memberCount": len(p.Members),
		"maxMembers":  p.MaxMembers,
		"isPlaying":   p.Playback.IsPlaying,
	}
	if p.Playback.Track != nil {
		listing["trackTitle"] = p.Playback.Track.Title
		listing["trackArtist"] = p.Playback.Track.Artist
		listing["thumbnailUrl"] = p.Playback.Track.ThumbnailUrl
	}
	return listing
}

func (p *Party) Authenticate(token string) (*Member, error) {
	for _, m := range p.Members {
		if subtle.ConstantTimeCompare([]byte(m.Token), []byte(token)) == 1 {
			return m, nil
		}
	}
	return nil, NewPartyError(401, "bad_token", "This device is not a member of that party.")
}

func (p *Party) Remove(memberId string) *Member {
	m, ok := p.Members[memberId]
	if !ok {
		return nil
	}
	delete(p.Members, memberId)
	if m.IsHost && len(p.Members) > 0 && !p.Permanent {
		var earliest *Member
		for _, next := range p.Members {
			if next.UserId == BotUserId {
				continue
			}
			if earliest == nil || next.JoinedAtMs < earliest.JoinedAtMs {
				earliest = next
			}
		}
		if earliest != nil {
			earliest.IsHost = true
		}
	}
	p.Touch()
	p.refreshEmptiness()
	return m
}

func (p *Party) SpendControlBudget(member *Member) bool {
	now := clock.NowMs()
	elapsedS := float64(now-member.ControlBudgetAtMs) / 1000.0
	if elapsedS < 0 {
		elapsedS = 0
	}
	member.ControlBudget = member.ControlBudget + elapsedS*config.ControlRatePerSecond
	if member.ControlBudget > config.ControlRatePerSecond {
		member.ControlBudget = config.ControlRatePerSecond
	}
	member.ControlBudgetAtMs = now
	if member.ControlBudget < 1.0 {
		return false
	}
	member.ControlBudget -= 1.0
	return true
}

// SpendFrameBudget limits every received WebSocket frame, not just controls.
// This prevents ping/sync frames from bypassing the control rate limit.
func (p *Party) SpendFrameBudget(member *Member) bool {
	now := clock.NowMs()
	elapsedS := float64(now-member.FrameBudgetAtMs) / 1000.0
	if elapsedS < 0 {
		elapsedS = 0
	}
	member.FrameBudget += elapsedS * config.FrameRatePerSecond
	if member.FrameBudget > config.FrameRatePerSecond {
		member.FrameBudget = config.FrameRatePerSecond
	}
	member.FrameBudgetAtMs = now
	if member.FrameBudget < 1.0 {
		return false
	}
	member.FrameBudget -= 1.0
	return true
}

func (p *Party) MarkConnected(member *Member, connected bool) {
	member.Connected = connected
	member.LastSeenMs = clock.NowMs()
	p.Touch()
	p.refreshEmptiness()
}

func (p *Party) refreshEmptiness() {
	anyConn := false
	for _, m := range p.Members {
		if m.Connected {
			anyConn = true
			break
		}
	}
	if anyConn {
		p.EmptySinceMs = nil
	} else if p.EmptySinceMs == nil {
		now := clock.NowMs()
		p.EmptySinceMs = &now
	}
}

func (p *Party) ExpiredMembers(now int64) []*Member {
	var expired []*Member
	for _, m := range p.Members {
		if !m.Connected && now-m.LastSeenMs > config.DisconnectGraceMs {
			expired = append(expired, m)
		}
	}
	return expired
}

func (p *Party) IsExpired(now int64) bool {
	if p.Permanent {
		return false
	}
	if now-p.CreatedAtMs > config.PartyMaxAgeMs {
		return true
	}
	if p.EmptySinceMs != nil {
		return now-*p.EmptySinceMs > config.EmptyPartyTTLMs
	}
	return false
}

func (p *Party) ToWire() map[string]interface{} {
	now := clock.NowMs()
	membersList := make([]*Member, 0, len(p.Members))
	for _, m := range p.Members {
		membersList = append(membersList, m)
	}
	sort.Slice(membersList, func(i, j int) bool {
		return membersList[i].JoinedAtMs < membersList[j].JoinedAtMs
	})

	membersWire := make([]map[string]interface{}, 0, len(membersList))
	for _, m := range membersList {
		membersWire = append(membersWire, m.ToWire())
	}

	return map[string]interface{}{
		"code":            p.Code,
		"permanent":       p.Permanent,
		"createdAtMs":     p.CreatedAtMs,
		"maxMembers":      p.MaxMembers,
		"hostOnlyControl": p.HostOnlyControl,
		"guestsCanQueue":  p.GuestsCanQueue,
		"name":            p.Name,
		"discoverable":    p.Discoverable,
		"members":         membersWire,
		"playback":        p.Playback.ToWire(now),
		"queue":           p.Playback.QueueToWire(),
		"serverMs":        now,
	}
}

// PartyStore holds all live parties in process memory.
type PartyStore struct {
	mu               sync.RWMutex
	parties          map[string]*Party
	LastSweepExpired map[string][]string
	// RegistryCodeOwner, if set, reports whether code is owned in registry.
	// Set by main to avoid import cycle. Called without store lock? We call
	// before acquiring store lock in CreateWithCode to respect lock order
	// registry -> store (brief). So check is done pre-lock.
	RegistryCodeOwner func(code string) bool
}

func NewPartyStore() *PartyStore {
	return &PartyStore{
		parties: make(map[string]*Party),
	}
}

func (s *PartyStore) Len() int {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return len(s.parties)
}

// MemberCount is the number of members across every live party. Parties are
// copied out first so no party lock is ever taken under the store lock.
func (s *PartyStore) MemberCount() int {
	s.mu.RLock()
	parties := make([]*Party, 0, len(s.parties))
	for _, p := range s.parties {
		parties = append(parties, p)
	}
	s.mu.RUnlock()
	total := 0
	for _, p := range parties {
		p.mu.Lock()
		total += len(p.Members)
		p.mu.Unlock()
	}
	return total
}

func (s *PartyStore) Create() (*Party, error) {
	return s.CreateWithLimit(0)
}

// CreateWithLimit atomically rejects creation once the service-wide room limit
// is reached. A non-positive limit means unlimited (used by unit tests).
func (s *PartyStore) CreateWithLimit(maxParties int) (*Party, error) {
	return s.CreateWithLimits(maxParties, config.MaxMembers)
}

func (s *PartyStore) CreateWithLimits(maxParties, maxMembers int) (*Party, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if maxParties > 0 && s.ephemeralCount() >= maxParties {
		return nil, NewPartyError(503, "server_full", "The party server is busy. Please try again in a few minutes.")
	}

	for i := 0; i < 12; i++ {
		code := codes.NewCode()
		if _, exists := s.parties[code]; !exists {
			p := NewPartyWithMaxMembers(code, maxMembers)
			s.parties[code] = p
			return p, nil
		}
	}
	return nil, NewPartyError(503, "code_exhausted", "Could not allocate a party code.")
}

// CreateWithCode makes a room under a code its host asks for, which is how a
// host brings its room back after the server restarted and forgot it: the
// listeners are still looking for that code. A code in use is refused.
func (s *PartyStore) CreateWithCode(maxParties, maxMembers int, want string) (*Party, error) {
	code := codes.Normalise(want)
	if !codes.IsValid(code) {
		return nil, NewPartyError(422, "invalid_code", "That is not a room code.")
	}
	if s.RegistryCodeOwner != nil && s.RegistryCodeOwner(code) {
		return nil, NewPartyError(409, "code_taken", "That room code is in use.")
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if maxParties > 0 && s.ephemeralCount() >= maxParties {
		return nil, NewPartyError(503, "server_full", "The party server is busy. Please try again in a few minutes.")
	}
	if _, exists := s.parties[code]; exists {
		return nil, NewPartyError(409, "code_taken", "That room code is in use.")
	}
	p := NewPartyWithMaxMembers(code, maxMembers)
	s.parties[code] = p
	return p, nil
}

// ephemeralCount is the number of ordinary rooms. Permanent rooms are kept
// out of the service-wide room limit: there is one per registered user, and
// counting them would let registrations lock everybody out of creating a
// room. Called with s.mu held.
func (s *PartyStore) ephemeralCount() int {
	n := 0
	for _, p := range s.parties {
		if !p.Permanent {
			n++
		}
	}
	return n
}

// EnsurePermanent returns the permanent room of [owner] under [code],
// creating it with an empty playback and [policy] when no room has that
// code. A code held by any other room is refused with code_taken.
func (s *PartyStore) EnsurePermanent(code, owner, policy string) (*Party, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if p, ok := s.parties[code]; ok {
		if p.Permanent && p.OwnerUserId == owner {
			return p, nil
		}
		return nil, NewPartyError(409, "code_taken", "That room code is in use.")
	}
	p := NewParty(code)
	p.OwnerUserId = owner
	p.Permanent = true
	p.Policy = policy
	// As a created room: the owner moves the music, everyone may add songs.
	p.HostOnlyControl = true
	p.GuestsCanQueue = true
	s.parties[code] = p
	return p, nil
}

// HeldByOther reports whether [code] is the code of a live room that is not
// [owner]'s permanent room.
func (s *PartyStore) HeldByOther(code, owner string) bool {
	s.mu.RLock()
	defer s.mu.RUnlock()
	p, ok := s.parties[code]
	return ok && !(p.Permanent && p.OwnerUserId == owner)
}

// HandOver makes [to] the host in [from]'s place. False when [to] is not
// another member of this room.
func (p *Party) HandOver(from *Member, to string) bool {
	next, ok := p.Members[to]
	if !ok || next == from || !from.IsHost || next.UserId == BotUserId {
		return false
	}
	from.IsHost = false
	next.IsHost = true
	p.Touch()
	return true
}

// NameAdditions marks who put each song of a new queue there: a song already
// in the room keeps its name, and one the sender picked (not filler) is the
// sender's.
func (p *PlaybackState) NameAdditions(tracks []*Track, sender string) {
	known := make(map[string]string, len(p.Queue))
	for _, t := range p.Queue {
		if t.AddedBy != "" {
			known[t.VideoId] = t.AddedBy
		}
	}
	for _, t := range tracks {
		if name, ok := known[t.VideoId]; ok {
			t.AddedBy = name
		} else if !t.FromAutoplay {
			t.AddedBy = sender
		} else {
			t.AddedBy = ""
		}
	}
}

func (s *PartyStore) Get(code string) (*Party, error) {
	norm := codes.Normalise(code)
	s.mu.RLock()
	p, ok := s.parties[norm]
	s.mu.RUnlock()
	if !ok {
		return nil, NewPartyError(404, "no_such_party", "No party with that code.")
	}
	return p, nil
}

func (s *PartyStore) Find(code string) *Party {
	norm := codes.Normalise(code)
	s.mu.RLock()
	defer s.mu.RUnlock()
	return s.parties[norm]
}

func (s *PartyStore) Drop(code string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	delete(s.parties, code)
}

func (s *PartyStore) All() []*Party {
	s.mu.RLock()
	defer s.mu.RUnlock()
	res := make([]*Party, 0, len(s.parties))
	for _, p := range s.parties {
		res = append(res, p)
	}
	return res
}

func (s *PartyStore) Sweep(now int64) []*Party {
	s.mu.Lock()
	defer s.mu.Unlock()

	var changed []*Party
	expiredMap := make(map[string][]string)
	for code, party := range s.parties {
		party.Lock()
		gone := party.ExpiredMembers(now)
		for _, m := range gone {
			party.Remove(m.MemberId)
			expiredMap[code] = append(expiredMap[code], m.MemberId)
		}
		expired := party.IsExpired(now)
		party.Unlock()

		if expired {
			delete(s.parties, code)
			continue
		}
		if len(gone) > 0 {
			changed = append(changed, party)
		}
	}
	s.LastSweepExpired = expiredMap
	return changed
}

func randomHex(n int) string {
	b := make([]byte, n)
	rand.Read(b)
	return hex.EncodeToString(b)
}

func randomToken(n int) string {
	b := make([]byte, n)
	rand.Read(b)
	return hex.EncodeToString(b)
}
