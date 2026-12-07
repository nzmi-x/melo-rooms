/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.rooms

import android.content.Context
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Keeps the one room the listener is in alive across screens: the screen only reads
 * [ui] and calls these functions. Nothing here throws.
 */
object RoomSessionHost {
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, e ->
            android.util.Log.w("RoomSessionHost", "room task failed", e)
        },
    )
    private val _ui = MutableStateFlow(RoomUiState())
    val ui: StateFlow<RoomUiState> = _ui.asStateFlow()

    /**
     * The sockets live here: application lifetime, off the main thread, tied to no screen or
     * ViewModel. Only [leave] ends them (by stopping the client, which closes its socket).
     */
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _botFailures = MutableSharedFlow<BotFailure>(extraBufferCapacity = 8)
    /** Refusals of bot commands, for a snackbar. */
    val botFailures: SharedFlow<BotFailure> = _botFailures.asSharedFlow()

    private val _link = MutableStateFlow<LinkStatus>(LinkStatus.Connecting)
    /** Whether this phone reached the app's playback session; the room screen shows it. */
    val playerLink: StateFlow<LinkStatus> = _link.asStateFlow()
    private val _mirror = MutableStateFlow(MirrorStats())
    /** The playback mirror's counters, for the debug line. */
    val mirrorStats: StateFlow<MirrorStats> = _mirror.asStateFlow()
    private var linkJobs: List<Job> = emptyList()

    private val _trackRejections = MutableSharedFlow<String>(extraBufferCapacity = 8)
    /** A track the server refused, for a snackbar. */
    val trackRejections: SharedFlow<String> = _trackRejections.asSharedFlow()

    private val _appMuted = MutableStateFlow(false)
    /** This phone's own output is silenced (the room keeps playing); scoped to the room joined, never the bot's mute. */
    val appMuted: StateFlow<Boolean> = _appMuted.asStateFlow()

    private var engine: RoomPlaybackEngine? = null
    private var botJob: Job? = null
    private var volume: BotVolumeCoalescer? = null
    private var player: MediaControllerRoomPlayer? = null
    private var mirror: Job? = null

    /**
     * Joins by room code: an internal fallback (the bot's rooms), never offered in the UI.
     * Does nothing until a name exists (the screen asks for one).
     */
    fun join(context: Context, code: String, admitToken: String? = null) = start(context, code.trim().uppercase(), null, admitToken)

    /** Joins [ownerId]'s own room (`owner=<userId>`), which is how every room is reached; the listener's own id opens their own room. */
    fun joinOwner(context: Context, ownerId: String, admitToken: String? = null) = start(context, ownerId.trim(), ownerId.trim(), admitToken)

    private fun start(context: Context, room: String, owner: String?, admitToken: String?) {
        val app = context.applicationContext
        val name = RoomIdentity.current(app) ?: return
        if (room.isEmpty()) return
        leave()
        // Before the room player loads its first track, so every track of the session is negotiated as PCM.
        `in`.melo.playback.audio.LocalOutputMute.arm(true)
        `in`.melo.data.settings.MixSettings.bind(app)
        `in`.melo.data.settings.MixSettings.setRoomOwnsTiming(true)
        val prefs = RoomPrefs.get(app)
        prefs.lastRoom = room
        val roomPlayer = runCatching { MediaControllerRoomPlayer(app) }.getOrNull()
        player = roomPlayer
        val identity = `in`.melo.data.friends.FriendsStore.get(app).identity
        val client = RoomClient(
            ioScope, RoomEndpoint.wsBase(), room, name, prefs.seat(room),
            userId = identity?.userId, deviceToken = identity?.deviceToken,
            admit = admitToken, onSeat = { prefs.setSeat(room, it) }, owner = owner,
        )
        val created = RoomPlaybackEngine(
            scope, client, roomPlayer ?: NoPlayer, AddonRoomTrackResolver(app),
            initialNudgeMs = prefs.nudgeMs(room),
            onNudgeChanged = { prefs.setNudgeMs(room, it) },
            matcher = CachingKeyMatcher(
                ioScope,
                HttpRoomKeyMatcher(`in`.melo.data.addons.AddonHttpTransport(), `in`.melo.data.addons.AddonPresets.ORIGIN_URL),
            ),
            warn = { android.util.Log.w("RoomSessionHost", it) },
        )
        engine = created
        selection.clear(); _selected.value = null
        mirror = scope.launch {
            created.ui.collect {
                _ui.value = it
                if (_appMuted.value && AppMute.mustClear(it)) setAppMuted(false)
                // A refreshed list keeps the pick while that channel is still on it.
                selection.reconcile(it.bot?.channels.orEmpty()); _selected.value = selection.selectedId
            }
        }
        linkJobs = listOf(
            scope.launch { created.playerLink.collect { _link.value = it } },
            scope.launch { created.mirrorStats.collect { _mirror.value = it } },
            scope.launch { created.trackRejections.collect { _trackRejections.tryEmit(it) } },
        )
        botJob = scope.launch { created.botFailures.collect { _botFailures.tryEmit(it) } }
        volume = BotVolumeCoalescer(scope, { created.transport(BotVolume(it)) })
        created.start()
    }

    /** Creates a room on the server and joins it. */
    suspend fun create(context: Context): Result<String> =
        RoomEndpoint.create().onSuccess { join(context, it) }

    fun leave() {
        setAppMuted(false)
        `in`.melo.playback.audio.LocalOutputMute.arm(false)
        if (engine != null) `in`.melo.data.settings.MixSettings.setRoomOwnsTiming(false)
        engine?.leave()
        mirror?.cancel(); mirror = null
        linkJobs.forEach { it.cancel() }; linkJobs = emptyList()
        _link.value = LinkStatus.Connecting; _mirror.value = MirrorStats()
        botJob?.cancel(); botJob = null; volume = null
        engine = null
        runCatching { player?.close() }; player = null
        _ui.value = RoomUiState()
    }

    /** Host-only on the server; a guest's attempt comes back through [botFailures]. */
    fun botStart() { engine?.transport(BotStart(selection.startChannelId())) }
    fun botRefresh() { engine?.botRefresh() }

    /** The channel the host picked for the next Start; kept here so it outlives the card's composition. */
    private val selection = BotChannelSelection()
    private val _selected = MutableStateFlow<String?>(null)
    val selectedChannel: StateFlow<String?> = _selected.asStateFlow()
    fun selectChannel(id: String) {
        if (selection.select(id, _ui.value.bot?.channels.orEmpty())) _selected.value = selection.selectedId
    }
    fun botStop() { engine?.transport(BotStop) }
    /** Local only: sends nothing to the room or the bot. Ignored (and off) unless the bot follows this room. */
    fun setAppMuted(muted: Boolean) {
        val on = AppMute.effective(muted, engine != null, _ui.value.bot)
        _appMuted.value = on
        `in`.melo.playback.audio.LocalOutputMute.set(on)
    }
    fun botMute(muted: Boolean) { engine?.transport(BotMute(muted)) }
    /** Call when the slider is released; rapid releases collapse into the last. */
    fun botVolume(percent: Int) { volume?.submit(percent) }

    fun setNudge(ms: Long) { engine?.controller?.setNudge(ms) }

    /** A transport action: sent to the room, and acted on here at once only by the host. */
    fun send(message: ClientMessage) { engine?.transport(message) }

    /**
     * Answers a friend's knock. "Always allow" saves that friend's policy first, then admits.
     */
    fun answerKnock(context: Context, userId: String, allow: Boolean, always: Boolean = false) {
        val room = engine?.controller ?: return
        if (allow && always) {
            // Policy first, then the admit, so a refused save is not hidden behind a let-in.
            scope.launch {
                `in`.melo.data.friends.FriendsHost.get(context).repository.setPolicy(userId, `in`.melo.data.friends.FriendPolicy.Always)
                room.answerKnock(userId, allow = true, once = false)
            }
        } else {
            room.answerKnock(userId, allow, once = true)
        }
    }

    private object NoPlayer : RoomMediaPlayer {
        override fun currentPositionMs(): Long? = null
        override fun isBuffering(): Boolean = false
        override fun seekToMs(positionMs: Long) = Unit
        override fun setSpeed(speed: Float) = Unit
        override fun load(track: ResolvedTrack, startMs: Long, play: Boolean) = Unit
        override fun setPlaying(playing: Boolean) = Unit
        override fun isPlaying(): Boolean = false
        override fun currentMediaId(): String? = null
    }
}
