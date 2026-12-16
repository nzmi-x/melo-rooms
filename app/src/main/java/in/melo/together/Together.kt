/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.together

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.edit
import `in`.melo.BuildConfig
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID
import kotlin.random.Random

/**
 * The client half of Melo Together: membership, the socket, the clock, and the room's state.
 *
 * Rooms are the host's. The host's player is the truth and [TogetherSync] publishes it; every other
 * device follows the state that comes back. The server enforces the same rule, so a listener's
 * device that sends a control anyway is refused rather than obeyed.
 *
 * The socket is a loop, not a connection with error handling: a backgrounded music app loses its
 * socket over and over (a sleeping radio, a Wi-Fi handover, the server restarting) and has to heal
 * every time without anyone opening the app. The membership itself is kept on disk, so a device
 * whose process died comes back into the same room on its next start.
 */
object Together {

    enum class Connection { OFFLINE, CONNECTING, LIVE }

    /** Why this device is no longer in a room, for the screen to say once. */
    enum class EndReason { ENDED, REMOVED, GONE }

    data class State(
        val code: String? = null,
        val server: String? = null,
        val name: String = "",
        val discoverable: Boolean = false,
        val you: RoomMember? = null,
        val members: List<RoomMember> = emptyList(),
        val maxMembers: Int = 5,
        val hostOnlyControl: Boolean = true,
        val guestsCanQueue: Boolean = true,
        val playback: RoomPlayback = RoomPlayback(),
        /** Held apart from [playback] because it arrives apart. */
        val queue: RoomQueue = RoomQueue(),
        val connection: Connection = Connection.OFFLINE,
        /** False until the first round trip; the playhead is a guess until then. */
        val clockSynced: Boolean = false,
        val roundTripMs: Long = 0,
        val error: String? = null,
        /** A permanent room, entered by knocking: it is brought back by knocking again, never made anew. */
        val permanent: Boolean = false,
    ) {
        val inRoom: Boolean get() = code != null
        val isHost: Boolean get() = you?.isHost == true
        /** A listener in a room: the host drives this device's player. */
        val following: Boolean get() = inRoom && !isHost
        val host: RoomMember? get() = members.firstOrNull(RoomMember::isHost)
        val canQueue: Boolean get() = isHost || guestsCanQueue
    }

    /** A line for the person using this phone: a string resource and what fills it in. */
    data class Notice(val message: Int, val args: List<Any> = emptyList())

    /** A refusal from the server, with its machine-readable code. */
    class TogetherException(val code: String, message: String, val status: Int? = null) : Exception(message)

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false; explicitNulls = false }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val membershipMutex = Mutex()
    private val http by lazy {
        HttpClient(OkHttp) {
            expectSuccess = false
            install(WebSockets)
            install(HttpTimeout) { connectTimeoutMillis = 15_000; requestTimeoutMillis = 30_000; socketTimeoutMillis = 40_000 }
        }
    }
    private val clock = ServerClock { SystemClock.elapsedRealtime() }

    private val mutableState = MutableStateFlow(State())
    val state: StateFlow<State> = mutableState.asStateFlow()

    private val mutableEnded = MutableSharedFlow<EndReason>(extraBufferCapacity = 1)
    /** Fires once each time this device is put out of a room it did not leave itself. */
    val ended: SharedFlow<EndReason> = mutableEnded.asSharedFlow()

    private val mutableMyRoom = MutableStateFlow<MyRoom?>(null)
    /** This install's permanent room, once the server has registered it; null before then. */
    val myRoom: StateFlow<MyRoom?> = mutableMyRoom.asStateFlow()

    private val mutableKnocks = MutableStateFlow<List<Knock>>(emptyList())
    /** Who is asking to come into the room this device is in. Only the host can answer them. */
    val pendingKnocks: StateFlow<List<Knock>> = mutableKnocks.asStateFlow()

    private val mutableKnocking = MutableStateFlow<String?>(null)
    /** The code of the room this device is waiting at, its knock not answered yet. */
    val knocking: StateFlow<String?> = mutableKnocking.asStateFlow()
    private var knockPollJob: Job? = null
    private val knockLock = Any()
    private var pollGeneration = 0L
    @Volatile private var knockSecretStored: String? = null
    @Volatile private var registerFailed = false

    /** Secrets are per-server: one global key meant switching A→B→A destroyed A's secret for good. */
    private fun secretKey(server: String) = KEY_USER_SECRET + ":" + server.trim().trimEnd('/')

    private fun storedUserSecret(): String? = storedUserSecret(server())

    private fun storedUserSecret(server: String): String? {
        prefs.getString(secretKey(server), null)?.takeIf(String::isNotBlank)?.let { return it }
        // Legacy global key, only trusted for the server it installs on today; migrate it there.
        if (server == server()) {
            val legacy = prefs.getString(KEY_USER_SECRET, null)?.takeIf(String::isNotBlank) ?: return null
            prefs.edit { putString(secretKey(server), legacy) }
            return legacy
        }
        return null
    }

    private fun storeUserSecret(server: String, secret: String?) {
        if (secret.isNullOrBlank()) return
        prefs.edit { putString(secretKey(server), secret); putString(KEY_USER_SECRET, secret) }
    }
    private fun currentPollGeneration(): Long = synchronized(knockLock) { pollGeneration }
    private fun bumpPollGeneration(): Long = synchronized(knockLock) { ++pollGeneration }
    /** Starts [job] as the current poll, cancelling any previous poll under the same lock. */
    private fun assignPollJob(job: Job) = synchronized(knockLock) {
        knockPollJob?.cancel(); knockPollJob = job
    }

    @Volatile private var session: DefaultClientWebSocketSession? = null
    private var socketJob: Job? = null
    @Volatile private var token: String? = null
    private lateinit var prefs: SharedPreferences
    @Volatile private var profile: Pair<String?, String?> = null to null

    /** The server a new room is made on: the one set in the Together screen, else the build's. */
    val defaultServer: String get() = TogetherInvite.sanitizeServer(BuildConfig.TOGETHER_SERVER).orEmpty()

    fun init(context: Context) {
        if (::prefs.isInitialized) return
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        restoreMembership()
        // Registration never stands in the way of anything else: a failure is said once and left.
        if (server().isNotBlank()) scope.launch { register(notify = true) }
        // A knock wait survives process death: resume polling where it left off.
        val waitingCode = prefs.getString(KEY_KNOCK_CODE, null)?.takeIf(String::isNotBlank)
        val waitingSecret = prefs.getString(KEY_KNOCK_SECRET, null)?.takeIf(String::isNotBlank)
        if (waitingCode != null && waitingSecret != null && mutableState.value.code != waitingCode.uppercase()) {
            knockSecretStored = waitingSecret
            val generation = bumpPollGeneration()
            scope.launch { startKnockPoll(server(), waitingCode.uppercase(), generation) }
        }
    }

    fun server(): String = prefs.getString(KEY_SERVER, null)?.takeIf(String::isNotBlank) ?: defaultServer

    /** Sets the server rooms are made on; blank goes back to the build's. False when it is not an address. */
    fun setServer(value: String): Boolean {
        // Park the legacy global secret under the server it belongs to before switching away.
        val legacy = prefs.getString(KEY_USER_SECRET, null)?.takeIf(String::isNotBlank)
        val old = server()
        if (legacy != null && old.isNotBlank()) prefs.edit { putString(secretKey(old), legacy) }
        if (value.isBlank()) {
            prefs.edit { remove(KEY_SERVER) }
            onServerChanged(); return true
        }
        val clean = TogetherInvite.sanitizeServer(value) ?: return false
        prefs.edit { putString(KEY_SERVER, clean) }
        onServerChanged()
        return true
    }

    /** A server change drops this install's permanent room and any knock wait, then re-registers. */
    private fun onServerChanged() {
        cancelKnock()
        mutableMyRoom.value = null
        registerFailed = false
        if (server().isNotBlank()) scope.launch { register(notify = true) }
    }

    /** The name the others see; blank falls back to the account's name, then the device's. */
    fun nickname(): String = prefs.getString(KEY_NICKNAME, null).orEmpty()

    fun setNickname(value: String) {
        prefs.edit { putString(KEY_NICKNAME, value.trim().take(MAX_NAME)) }
        if (value.isNotBlank()) scheduleNameRefresh()
    }

    /** The account's own name and picture, offered to the room when no nickname is set. */
    fun setProfile(displayName: String?, avatarUrl: String?) {
        profile = displayName?.trim()?.takeIf(String::isNotEmpty) to avatarUrl?.takeIf { it.startsWith("https://") }
        // The profile often lands after the init-time registration already sent the device model:
        // push the real name to the roster instead of leaving the model there all session.
        if (nickname().isBlank() && !displayName.isNullOrBlank()) scheduleNameRefresh()
    }

    /** The signed-in YouTube account's name/picture: name source after Spotify, before the device model. */
    @Volatile private var youTubeProfile: Pair<String?, String?> = null to null

    fun setYouTubeProfile(name: String?, photoUrl: String?) {
        youTubeProfile = name?.trim()?.takeIf(String::isNotEmpty) to photoUrl?.takeIf { it.startsWith("https://") }
        if (nickname().isBlank() && profile.first == null && !name.isNullOrBlank()) scheduleNameRefresh()
    }

    /** What the roster was last told this install is called; null until a register lands. */
    @Volatile private var lastRegisteredName: String? = null
    private var nameRefreshJob: Job? = null

    /** Re-register (debounced) when the effective display name moved away from what the server holds. */
    private fun scheduleNameRefresh() {
        nameRefreshJob?.cancel()
        nameRefreshJob = scope.launch {
            delay(NAME_REFRESH_DEBOUNCE_MS)
            if (displayName() != lastRegisteredName && server().isNotBlank()) register()
        }
    }

    /** No name of their own yet: the others would see the phone's model. */
    fun needsName(): Boolean = nickname().isBlank() && profile.first == null && youTubeProfile.first == null

    fun displayName(): String = nickname().ifBlank {
        profile.first ?: youTubeProfile.first ?: Build.MODEL.orEmpty().ifBlank { "Melo" }
    }.take(MAX_NAME)

    // ----------------------------------------------------------------------------- membership --

    suspend fun create(name: String, discoverable: Boolean, guestsCanQueue: Boolean, maxMembers: Int = DEFAULT_SIZE): Result<String> = membershipMutex.withLock {
        cancelKnock()
        runCatching {
            if (mutableState.value.inRoom) leaveQuietly()
            val server = server().ifBlank { throw TogetherException("no_server", "Set a Together server first.") }
            val request = request().copy(
                name = name.trim().take(MAX_ROOM_NAME), discoverable = discoverable, guestsCanQueue = guestsCanQueue,
                maxMembers = maxMembers.coerceIn(MIN_SIZE, MAX_SIZE),
            )
            enter(server, post("$server/api/parties", json.encodeToString(JoinRequest.serializer(), request), null))
        }.onFailure(::remember)
    }

    suspend fun join(invite: RoomInvite): Result<String> = membershipMutex.withLock {
        cancelKnock()
        val joinCode = invite.code.uppercase()
        runCatching {
            val server = invite.server ?: server().ifBlank { throw TogetherException("no_server", "Set a Together server first.") }
            val code = invite.code.uppercase()
            val current = mutableState.value
            if (current.code == code && current.server == server) return@runCatching code
            if (current.inRoom) leaveQuietly()
            val held = storedToken(code, server)
            enter(server, post("$server/api/parties/$code/join", json.encodeToString(JoinRequest.serializer(), request()), held, userSecret = storedUserSecret(server)))
        }.recoverCatching { failure ->
            val ex = failure as? TogetherException
            when (ex?.code) {
                "knock_required" -> {
                    // Permanent ASK room: knock instead of failing; return knock's outcome.
                    // On the invite's own server, not this device's: links cross servers.
                    val result = knock(joinCode, invite.server)
                    result.getOrThrow()
                    joinCode
                }
                "denied" -> {
                    notice(`in`.melo.R.string.together_knock_denied)
                    throw failure
                }
                else -> throw failure
            }
        }.onFailure(::remember)
    }

    /** Who is in a room, without taking a place in it. */
    suspend fun preview(invite: RoomInvite): Result<RoomPreview> = runCatching {
        val server = invite.server ?: server()
        val response = http.get("$server/api/parties/${invite.code.uppercase()}/preview")
        if (!response.status.isSuccess()) throw response.failure()
        json.decodeFromString(RoomPreview.serializer(), response.bodyAsText())
    }

    /** The rooms their hosts made discoverable on this device's server. */
    suspend fun discoverable(): Result<List<RoomListing>> = runCatching {
        val server = server().ifBlank { return@runCatching emptyList() }
        val response = http.get("$server/api/parties")
        if (!response.status.isSuccess()) throw response.failure()
        json.decodeFromString(RoomListingPage.serializer(), response.bodyAsText()).rooms
    }

    /**
     * Gives up this device's place. A host leaving ends the room for everyone, unless [handTo] names
     * the member who takes the room on.
     */
    suspend fun leave(handTo: String? = null) = membershipMutex.withLock { cancelKnock(); leaveQuietly(handTo) }

    private suspend fun leaveQuietly(handTo: String? = null) {
        val current = mutableState.value
        val code = current.code ?: return
        val server = current.server
        val held = token
        dropMembership()
        if (server != null && held != null) {
            val query = handTo?.takeIf { current.isHost }?.let { "?handTo=${java.net.URLEncoder.encode(it, "UTF-8")}" }.orEmpty()
            withContext(NonCancellable) {
                runCatching { http.post("$server/api/parties/$code/leave$query") { header("Authorization", "Bearer $held") } }
                    .onFailure { Log.i(TAG, "leave left to the server's grace period") }
            }
        }
    }

    private suspend fun enter(server: String, membership: RoomMembership, permanent: Boolean = membership.party.permanent): String {
        withContext(NonCancellable) {
            token = membership.token
            prefs.edit {
                putString(KEY_CODE, membership.code); putString(KEY_ROOM_SERVER, server)
                putString(KEY_TOKEN, membership.token); putLong(KEY_JOINED_AT, System.currentTimeMillis())
                putBoolean(KEY_PERMANENT, permanent)
            }
            clock.reset()
            mutableKnocks.value = emptyList()
            mutableState.value = State(
                code = membership.code, server = server, name = membership.party.name,
                discoverable = membership.party.discoverable, you = membership.you, members = membership.party.members,
                maxMembers = membership.party.maxMembers, hostOnlyControl = membership.party.hostOnlyControl,
                guestsCanQueue = membership.party.guestsCanQueue, playback = membership.party.playback,
                queue = membership.party.queue, connection = Connection.CONNECTING, permanent = permanent,
            )
        }
        connect()
        return membership.code
    }

    private fun restoreMembership() {
        val code = prefs.getString(KEY_CODE, null) ?: return
        val server = prefs.getString(KEY_ROOM_SERVER, null)
        val held = prefs.getString(KEY_TOKEN, null)
        val age = System.currentTimeMillis() - prefs.getLong(KEY_JOINED_AT, 0)
        if (server == null || held == null || age > RESTORE_WINDOW_MS) { forget(); return }
        token = held
        mutableState.value = State(code = code, server = server, connection = Connection.CONNECTING, permanent = prefs.getBoolean(KEY_PERMANENT, false))
        connect()
    }

    private fun dropMembership() {
        cancelKnock()
        socketJob?.cancel(); socketJob = null
        session = null
        token = null
        forget()
        clock.reset()
        mutableKnocks.value = emptyList()
        mutableState.value = State()
    }

    private fun forget() = prefs.edit { remove(KEY_CODE); remove(KEY_ROOM_SERVER); remove(KEY_TOKEN); remove(KEY_JOINED_AT); remove(KEY_PERMANENT) }

    private fun storedToken(code: String, server: String): String? =
        prefs.getString(KEY_TOKEN, null)?.takeIf { prefs.getString(KEY_CODE, null) == code && prefs.getString(KEY_ROOM_SERVER, null) == server }

    private fun endedBy(reason: EndReason) {
        val current = mutableState.value
        if (!current.inRoom) return
        dropMembership()
        // The host who ended the room needs no telling.
        if (!(current.isHost && reason == EndReason.ENDED)) mutableEnded.tryEmit(reason)
    }

    private fun request() = JoinRequest(userId = deviceId(), deviceId = deviceId(), displayName = displayName(), avatarUrl = profile.second ?: youTubeProfile.second)

    private fun deviceId(): String = prefs.getString(KEY_DEVICE, null) ?: UUID.randomUUID().toString().also { id ->
        prefs.edit { putString(KEY_DEVICE, id) }
    }

    private val mutableNotices = MutableSharedFlow<Notice>(extraBufferCapacity = 8)
    /** One-line notices for the app to show. */
    val notices: SharedFlow<Notice> = mutableNotices.asSharedFlow()

    /**
     * Sends a listener's "add to queue" (or pick) to the room. True when this device follows a
     * room, so the caller leaves its own queue alone; the host's player takes the songs from there.
     */
    /** Songs this listener sent to the room's queue that the room has not shown yet. */
    @Volatile private var awaitingAdd: Set<String> = emptySet()

    /** Tells the person using this phone something about the room, through the app's message line. */
    fun notice(message: Int, vararg args: Any) { mutableNotices.tryEmit(Notice(message, args.toList())) }

    fun queueFromListener(tracks: List<`in`.melo.data.Music>, playNext: Boolean): Boolean {
        val room = mutableState.value
        if (!room.following) return false
        val shared = tracks.filter { TogetherSync.shareableId(it.id) }.map { TogetherSync.roomTrack(it) }
        when {
            !room.guestsCanQueue -> notice(`in`.melo.R.string.together_host_controls)
            shared.isEmpty() -> notice(`in`.melo.R.string.together_not_shareable)
            else -> {
                val picks = shared.take(TogetherSync.MAX_QUEUE - 1)
                // Said once the room's queue shows them, so a refusal is never preceded by "added".
                awaitingAdd = picks.mapTo(HashSet(), RoomTrack::videoId)
                queueAdd(picks, playNext)
            }
        }
        return true
    }

    // --------------------------------------------------------------- permanent rooms and friends --

    /**
     * Registers this install with the server, which answers with its permanent room. Idempotent: the
     * same install always gets the same code back. [notify] says a failure on the app's message line.
     */
    suspend fun register(notify: Boolean = false): Result<MyRoom> = runCatching {
        val server = server().ifBlank { throw TogetherException("no_server", "Set a Together server first.") }
        val nameUsed = displayName()
        val (status, body) = call(registerRequest(server, request(), storedUserSecret(server)))
        parseMyRoom(status, body).also {
            if (it.secret.isNotBlank()) storeUserSecret(server, it.secret)
            mutableMyRoom.value = it
            registerFailed = false
            lastRegisteredName = nameUsed
        }
    }.onFailure {
        if (it is CancellationException) throw it
        registerFailed = true
        Log.w(TAG, "register failed: ${(it as? TogetherException)?.code ?: it.javaClass.simpleName}")
        if (notify) notice(`in`.melo.R.string.together_register_failed)
    }

    /** Reads this install's room again; registration is idempotent, so this is the same call. */
    suspend fun refreshMyRoom(): Result<MyRoom> = register()

    /** Every other registered user, with their room and what it plays. */
    suspend fun friends(): Result<List<Friend>> = runCatching {
        val server = server().ifBlank { return@runCatching emptyList() }
        val (status, body) = call(friendsRequest(server, deviceId(), storedUserSecret(server)))
        parseFriends(status, body)
    }

    /**
     * Asks to come into the permanent room [code]. Joined enters it at once; Pending waits for the
     * host's answer, polled every few seconds in the background until it comes ([knocking] says
     * where). Denied and HostOffline are the room's answers; anything else is thrown.
     */
    suspend fun knock(code: String, serverOverride: String? = null): Result<KnockResult> {
        val server = (serverOverride ?: server()).ifBlank {
            val failure = TogetherException("no_server", "Set a Together server first.")
            remember(failure)
            return Result.failure<KnockResult>(failure)
        }
        val upper = code.uppercase()
        val generation = bumpPollGeneration()
        // Knocking state goes up BEFORE the HTTP call returns: no tappable window.
        mutableKnocking.value = upper
        knockPollJob?.cancel(); knockPollJob = null
        return runCatching {
            val answer = membershipMutex.withLock {
                // A newer knock/cancel/join/create/leave/server-change owns the poll now.
                if (currentPollGeneration() != generation) throw CancellationException("knock superseded")
                val current = mutableState.value
                if (current.code == upper && current.server == server) return@withLock KnockResult.Joined(
                    RoomMembership(upper, token.orEmpty(), current.you ?: RoomMember(""), RoomSnapshot(code = upper, permanent = current.permanent)),
                )
                val answer = knockCall(server, upper, storedToken(upper, server))
                if (answer is KnockResult.Joined) {
                    if (current.inRoom) leaveQuietly()
                    enter(server, answer.membership, permanent = true)
                }
                answer
            }
            when (answer) {
                is KnockResult.Pending -> {
                    if (answer.knockSecret.isNotBlank()) {
                        knockSecretStored = answer.knockSecret
                        prefs.edit { putString(KEY_KNOCK_SECRET, answer.knockSecret); putString(KEY_KNOCK_CODE, mutableKnocking.value) }
                    }
                    startKnockPoll(server, upper, generation)
                }
                else -> {
                    if (currentPollGeneration() == generation) mutableKnocking.value = null
                }
            }
            answer
        }.onFailure { failure ->
            if (failure !is CancellationException) remember(failure)
            if (currentPollGeneration() == generation) mutableKnocking.value = null
        }
    }

    /** Launches the poll for [code]; assigning it cancels the old poll under [knockLock]. Caller held/bumped [generation]. */
    private fun startKnockPoll(server: String, code: String, generation: Long) {
        if (currentPollGeneration() != generation) return
        mutableKnocking.value = code
        assignPollJob(scope.launch { pollKnock(server, code, generation) })
    }

    /** Where this device's knock at [code] stands; an acceptance enters the room. */
    suspend fun knockStatus(code: String, serverOverride: String? = null): Result<KnockStatus> = runCatching {
        val server = (serverOverride ?: server()).ifBlank { throw TogetherException("no_server", "Set a Together server first.") }
        val upper = code.uppercase()
        val generation = currentPollGeneration()
        val knockSecret = knockSecretStored ?: prefs.getString(KEY_KNOCK_SECRET, null)
        val (status, body) = call(knockStatusRequest(server, upper, deviceId(), knockSecret))
        val answer = parseKnockStatus(status, body)
        if (answer is KnockStatus.Accepted) membershipMutex.withLock {
            if (currentPollGeneration() != generation) return@withLock
            if (mutableState.value.inRoom) leaveQuietly()
            enter(server, answer.membership, permanent = true)
        }
        answer
    }

    private fun clearStoredKnock() {
        knockSecretStored = null
        prefs.edit { remove(KEY_KNOCK_SECRET); remove(KEY_KNOCK_CODE) }
    }

    /** Stops waiting at a room. Local only: the server lets the knock lapse on its own. */
    fun cancelKnock() {
        bumpPollGeneration()
        synchronized(knockLock) { knockPollJob?.cancel(); knockPollJob = null }
        mutableKnocking.value = null
        clearStoredKnock()
    }

    private suspend fun pollKnock(server: String, code: String, generation: Long = currentPollGeneration()) {
        try {
            while (currentCoroutineContext().isActive) {
                delay(KNOCK_POLL_MS)
                if (currentPollGeneration() != generation) return
                // No server() check: a cross-server knock polls its invite's server; a server
                // switch bumps the generation via cancelKnock, which stops this poll.
                val result = knockStatus(code, server)
                if (currentPollGeneration() != generation) return
                val failure = result.exceptionOrNull()
                if (failure != null) {
                    if (failure is CancellationException) throw failure
                    Log.w(TAG, "knock status failed: ${(failure as? TogetherException)?.code ?: failure.javaClass.simpleName}")
                    val ex = failure as? TogetherException
                    if (ex?.code == "bad_secret") {
                        // The knock secret was lost (process death between volatile and prefs):
                        // re-knock; the server re-issues the same secret for this device.
                        val again = runCatching { knockCall(server, code, storedToken(code, server)) }.getOrNull()
                        if (again is KnockResult.Pending && again.knockSecret.isNotBlank()) {
                            knockSecretStored = again.knockSecret
                            prefs.edit { putString(KEY_KNOCK_SECRET, again.knockSecret); putString(KEY_KNOCK_CODE, code) }
                        }
                        continue
                    }
                    // Only a vanished room ends the wait as lapsed; other 4xx may be transient.
                    if (ex != null && ex.status == 404) { notice(`in`.melo.R.string.together_knock_lapsed); clearStoredKnock(); return }
                    continue
                }
                when (result.getOrThrow()) {
                    KnockStatus.Pending -> continue
                    is KnockStatus.Accepted -> { clearStoredKnock(); notice(`in`.melo.R.string.together_knock_accepted) }
                    KnockStatus.Denied -> { clearStoredKnock(); notice(`in`.melo.R.string.together_knock_denied) }
                    KnockStatus.None -> { clearStoredKnock(); notice(`in`.melo.R.string.together_knock_lapsed) }
                }
                return
            }
        } finally {
            if (currentPollGeneration() == generation && mutableKnocking.value == code) mutableKnocking.value = null
        }
    }

    private suspend fun knockCall(server: String, code: String, rejoin: String?): KnockResult {
        val (status, body) = call(knockRequest(server, code, request(), rejoin, storedUserSecret(server)))
        return parseKnock(status, body)
    }

    /** Changes who may come into this install's room. The room is always there: the owner's secret suffices, no live party needed. */
    suspend fun setPolicy(policy: String): Result<String> = roomCall {
        val srv = currentServer(); val myCode = mutableMyRoom.value?.code
        val (status, body) = call(policyRequest(srv, heldOwnToken(), policy, userSecret = storedUserSecret(srv)))
        parsePolicy(status, body).also { set ->
            mutableMyRoom.update { cur -> if (cur != null && cur.code == myCode) cur.copy(policy = set) else cur }
        }
    }

    suspend fun invite(userId: String): Result<List<String>> = roomCall {
        val srv = currentServer(); val myCode = mutableMyRoom.value?.code
        val (status, body) = call(inviteRequest(srv, heldOwnToken(), userId, userSecret = storedUserSecret(srv)))
        parseInvited(status, body).also { list ->
            mutableMyRoom.update { cur -> if (cur != null && cur.code == myCode) cur.copy(invited = list) else cur }
        }
    }

    suspend fun revoke(userId: String): Result<List<String>> = roomCall {
        val srv = currentServer(); val myCode = mutableMyRoom.value?.code
        val (status, body) = call(revokeRequest(srv, heldOwnToken(), userId, userSecret = storedUserSecret(srv)))
        parseInvited(status, body).also { list ->
            mutableMyRoom.update { cur -> if (cur != null && cur.code == myCode) cur.copy(invited = list) else cur }
        }
    }

    private fun currentServer(): String = mutableState.value.server ?: server()

    /** The bearer token only counts while hosting the permanent room it belongs to; the secret path needs none. */
    private fun heldOwnToken(): String? =
        if (mutableState.value.permanent && mutableState.value.isHost) token else null

    private suspend fun <T> roomCall(block: suspend () -> T): Result<T> {
        var result = runCatching { block() }
        val failure = result.exceptionOrNull() as? TogetherException
        // Registration may simply not have landed yet when the user tapped: register once and retry.
        if (registerFailed && (failure?.code == "bad_secret" || failure?.code == "unauthorized")) {
            register()
            result = runCatching { block() }
        }
        return result.onFailure {
            if (it is CancellationException) throw it
            Log.w(TAG, "room call failed: ${(it as? TogetherException)?.code ?: it.javaClass.simpleName}")
        }
    }

    /** Lets [knockUserId] into the room this device hosts, or turns them away. The card goes only on success/no_knock. */
    suspend fun knockAnswer(code: String, knockUserId: String, accept: Boolean): Result<Unit> {
        return hostCall { server, held ->
            val (status, body) = call(knockAnswerRequest(server, code, held, knockUserId, accept))
            if (status !in 200..299) throw roomFailure(status, body)
        }.also { result ->
            val failure = result.exceptionOrNull()
            val noKnock = (failure as? TogetherException)?.code == "no_knock"
            if (failure == null || noKnock) mutableKnocks.update { list -> list.filter { it.userId != knockUserId } }
        }
    }

    /** Runs [block] with the server and token of the room this device is in, refusing at once when it is in none. */
    private suspend fun <T> hostCall(block: suspend (server: String, token: String) -> T): Result<T> = runCatching {
        val current = mutableState.value
        val server = current.server
        val held = token
        if (server == null || held == null) throw TogetherException("not_hosting", "Not hosting a room.")
        block(server, held)
    }.onFailure {
        if (it is CancellationException) throw it
        Log.w(TAG, "room call failed: ${(it as? TogetherException)?.code ?: it.javaClass.simpleName}")
    }

    /** One room API call: the status and the body, whatever the status. */
    private suspend fun call(request: RoomRequest): Pair<Int, String> {
        val response = if (request.body == null) {
            http.get(request.url) { request.headers().forEach { (name, value) -> header(name, value) } }
        } else {
            http.post(request.url) {
                contentType(ContentType.Application.Json)
                request.headers().forEach { (name, value) -> header(name, value) }
                setBody(request.body)
            }
        }
        return response.status.value to runCatching { response.bodyAsText() }.getOrDefault("")
    }

    // -------------------------------------------------------------------------------- controls --

    /*
     * The host's controls carry the server instant their position was true at ([anchorMs]), read
     * off the measured clock. The host's speakers are already there, so the room is pinned to them
     * rather than to a start scheduled ahead.
     */
    fun play(positionMs: Long, anchorMs: Long?) = control("play") { put("positionMs", positionMs); anchorMs?.let { put("anchorMs", it) } }
    fun pause(positionMs: Long) = control("pause") { put("positionMs", positionMs) }
    fun seek(positionMs: Long, anchorMs: Long?) = control("seek") { put("positionMs", positionMs); anchorMs?.let { put("anchorMs", it) } }

    fun setTrack(track: RoomTrack, positionMs: Long, isPlaying: Boolean, queueIndex: Int?, anchorMs: Long?) = control("setTrack") {
        put("track", json.encodeToJsonElement(RoomTrack.serializer(), track))
        put("positionMs", positionMs); put("isPlaying", isPlaying)
        queueIndex?.let { put("queueIndex", it) }
        anchorMs?.let { put("anchorMs", it) }
    }

    fun setQueue(queue: List<RoomTrack>, index: Int) = control("setQueue") {
        put("queue", buildJsonArray { queue.forEach { add(json.encodeToJsonElement(RoomTrack.serializer(), it)) } })
        put("queueIndex", index)
    }

    fun queueAdd(tracks: List<RoomTrack>, playNext: Boolean) = control("queueAdd") {
        put("tracks", buildJsonArray { tracks.forEach { add(json.encodeToJsonElement(RoomTrack.serializer(), it)) } })
        put("playNext", playNext)
    }

    fun queueRemove(id: String) = control("queueRemove") { put("videoId", id) }
    fun queueMove(fromIndex: Int, toIndex: Int, id: String) = control("queueMove") {
        put("fromIndex", fromIndex); put("toIndex", toIndex); put("videoId", id)
    }
    fun kick(memberId: String) = control("kick") { put("memberId", memberId) }
    fun setGuestsCanQueue(enabled: Boolean) = control("setGuestsCanQueue") { put("enabled", enabled) }
    fun setMaxMembers(size: Int) = control("setMaxMembers") { put("maxMembers", size.coerceIn(MIN_SIZE, MAX_SIZE)) }
    /** Makes another member the host; this device follows from then on. */
    fun setHost(memberId: String) = control("setHost") { put("memberId", memberId) }

    /** Ends the room for everyone. The host only; the server says so to anyone else. */
    fun end() {
        val capturedCode = mutableState.value.code
        val capturedServer = mutableState.value.server
        control("end") {}
        scope.launch {
            delay(END_GRACE_MS)
            membershipMutex.withLock {
                val now = mutableState.value
                if (now.inRoom && now.code == capturedCode && now.server == capturedServer) leaveQuietly()
            }
        }
    }

    private fun control(action: String, body: JsonObjectBuilder.() -> Unit) = send(buildJsonObject {
        put("type", "control"); put("action", action); body()
    })

    // ------------------------------------------------------------------------- the Discord bot --

    /** True when this build knows where the bot's control API is (BOT_CONTROL_URL and its token in local.properties). */
    val botControlConfigured: Boolean get() = botConfigured(BuildConfig.BOT_CONTROL_URL, BuildConfig.BOT_CONTROL_TOKEN)

    /** Makes the bot follow party [code] in its configured voice channel. Reaches the bot directly, so it works before the bot is in the party. */
    suspend fun botHttpStart(code: String): Result<Unit> = botCall("start", botStartBody(code))
    /** Silences the bot; it stays in the party and in voice. */
    suspend fun botHttpStop(): Result<Unit> = botCall("stop", botStopBody())
    suspend fun botHttpVolume(percent: Int): Result<Unit> = botCall("volume", botVolumeBody(percent))
    suspend fun botHttpMute(muted: Boolean): Result<Unit> = botCall("mute", botMuteBody(muted))
    /** Bot's current volume/mute from GET /state, to seed the sheet on appear. */
    suspend fun botHttpState(): Result<BotState> {
        val request = botRequest(BuildConfig.BOT_CONTROL_URL, BuildConfig.BOT_CONTROL_TOKEN, "state", buildJsonObject {})
            ?: return Result.failure(TogetherException(BOT_NOT_CONFIGURED, "The bot's control address is not set in this build."))
        return runCatching {
            val response = http.get(request.url) { request.headers.forEach { (name, value) -> header(name, value) } }
            val body = runCatching { response.bodyAsText() }.getOrDefault("")
            botFailure(response.status.value, body)?.let { throw it }
            parseBotState(body)
        }.onFailure {
            if (it is CancellationException) throw it
            Log.w(TAG, "bot state failed: ${(it as? TogetherException)?.code ?: it.javaClass.simpleName}")
        }
    }

    private suspend fun botCall(path: String, body: JsonObject): Result<Unit> {
        val request = botRequest(BuildConfig.BOT_CONTROL_URL, BuildConfig.BOT_CONTROL_TOKEN, path, body)
            ?: return Result.failure(TogetherException(BOT_NOT_CONFIGURED, "The bot's control address is not set in this build."))
        return runCatching {
            val response = http.post(request.url) {
                contentType(ContentType.Application.Json)
                request.headers.forEach { (name, value) -> header(name, value) }
                setBody(request.body)
            }
            botFailure(response.status.value, runCatching { response.bodyAsText() }.getOrDefault(""))?.let { throw it }
            Unit
        }.onFailure {
            if (it is CancellationException) throw it
            Log.w(TAG, "bot $path failed: ${(it as? TogetherException)?.code ?: it.javaClass.simpleName}")
        }
    }

    private fun send(frame: JsonObject) {
        val live = session ?: return
        scope.launch { runCatching { live.send(Frame.Text(frame.toString())) }.onFailure { Log.w(TAG, "frame not sent") } }
    }

    // ---------------------------------------------------------------------------- the playhead --

    /** Where this device should be in the room's track right now; null with nothing playing. */
    fun roomPositionMs(): Long? = roomPositionAt(mutableState.value.playback, clock.serverNowMs())

    /** The server's clock read from here, or null before the first round trip. */
    fun serverNowMs(): Long? = clock.serverNowMs()

    /** How long until a scheduled resume, so a follower starts on the same instant as the others. */
    fun msUntilStart(): Long {
        val playback = mutableState.value.playback
        if (!playback.isPlaying) return 0
        val serverNow = clock.serverNowMs() ?: return 0
        return (playback.anchorMs - serverNow).coerceAtLeast(0)
    }

    // ---------------------------------------------------------------------------------- socket --

    private fun connect() {
        socketJob?.cancel()
        socketJob = scope.launch { runSocketLoop() }
    }

    private suspend fun runSocketLoop() {
        var backoffMs = 1_000L
        var refusals = 0
        while (currentCoroutineContext().isActive) {
            val current = mutableState.value
            val code = current.code ?: return
            val server = current.server ?: return
            val held = token ?: return
            var mySession: DefaultClientWebSocketSession? = null
            try {
                mutableState.update { it.copy(connection = Connection.CONNECTING) }
                http.webSocket(urlString = "${wsBase(server)}/ws/parties/$code", request = { header("Authorization", "Bearer $held") }) {
                    mySession = this
                    session = this
                    backoffMs = 1_000L
                    refusals = 0
                    mutableState.update { it.copy(connection = Connection.LIVE, error = null) }
                    if (registerFailed) launch { register() }
                    launch { pingLoop() }
                    launch { reportLoop() }
                    for (frame in incoming) if (frame is Frame.Text) onFrame(frame.readText())
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w(TAG, "room socket dropped: ${failure.javaClass.simpleName}")
                // A refused handshake may be a room that no longer exists (the server restarted, or
                // the room ended while this device was away). Asked directly, the server says which.
                if (failure.message.orEmpty().let { "401" in it || "404" in it } && ++refusals >= 2 && roomIsGone(server, code, held)) {
                    // A server that restarted forgot every room. The host brings its room back
                    // under the same code and the listeners find it there.
                    val before = mutableState.value
                    scope.launch { revive(server, code, before) }
                    return
                }
            } finally {
                if (session === mySession) session = null
            }
            if (!currentCoroutineContext().isActive || !mutableState.value.inRoom) return
            // The offset is not carried across a gap: it has not been measured since.
            clock.reset()
            mutableState.update { it.copy(connection = Connection.CONNECTING, clockSynced = false) }
            // Jittered, so every device that lost the same server does not retry on the same instant.
            delay(backoffMs / 2 + Random.nextLong(backoffMs + 1))
            backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
        }
    }

    /**
     * Brings a room the server forgot back: the host makes it again under its code, with its name
     * and settings, and republishes what it plays; a listener joins it again once it is there.
     * Gives up after [REVIVE_WINDOW_MS], or at once when the server says no for good.
     */
    private suspend fun revive(server: String, code: String, before: State) {
        var pendingPoll = false
        val deadline = SystemClock.elapsedRealtime() + REVIVE_WINDOW_MS
        while (true) {
            val result = runCatching {
                membershipMutex.withLock {
                    // Left or moved to another room meanwhile: nothing to bring back.
                    if (mutableState.value.code != code) return
                    if (before.permanent) {
                        // A permanent room outlives the server; only this device's place in it was lost.
                        when (val answer = knockCall(server, code, null)) {
                            is KnockResult.Joined -> enter(server, answer.membership, permanent = true)
                            is KnockResult.Pending -> {
                                if (answer.knockSecret.isNotBlank()) {
                                    knockSecretStored = answer.knockSecret
                                    prefs.edit { putString(KEY_KNOCK_SECRET, answer.knockSecret); putString(KEY_KNOCK_CODE, mutableKnocking.value) }
                                }
                                val gen = bumpPollGeneration()
                                mutableKnocking.value = code
                                pendingPoll = true
                                startKnockPoll(server, code, gen)
                            }
                            KnockResult.HostOffline -> throw TogetherException("host_offline", "The host is offline.")
                            else -> throw TogetherException("denied", "The room did not let this device back in.")
                        }
                    } else if (before.isHost) {
                        val request = request().copy(
                            name = before.name, discoverable = before.discoverable,
                            guestsCanQueue = before.guestsCanQueue, maxMembers = before.maxMembers, code = code,
                        )
                        enter(server, post("$server/api/parties", json.encodeToString(JoinRequest.serializer(), request), null))
                    } else {
                        enter(server, post("$server/api/parties/$code/join", json.encodeToString(JoinRequest.serializer(), request()), null))
                    }
                }
            }
            if (pendingPoll) return
            val failure = result.exceptionOrNull() ?: run { notice(`in`.melo.R.string.together_room_back); return }
            if (failure is CancellationException) throw failure
            val reason = (failure as? TogetherException)?.code
            val worthRetrying = failure !is TogetherException || reason in RETRY_REVIVE
            if (!worthRetrying || SystemClock.elapsedRealtime() > deadline) {
                Log.i(TAG, "room not brought back: ${reason ?: failure.javaClass.simpleName}")
                membershipMutex.withLock { if (mutableState.value.code == code) endedBy(EndReason.GONE) }
                return
            }
            delay(REVIVE_RETRY_MS)
        }
    }

    private suspend fun roomIsGone(server: String, code: String, held: String): Boolean = runCatching {
        val status = http.get("$server/api/parties/$code") { header("Authorization", "Bearer $held") }.status.value
        status == 401 || status == 404
    }.getOrDefault(false)

    /** A burst on arrival for an accurate first offset, then a slow trickle to follow drift. */
    private suspend fun DefaultClientWebSocketSession.pingLoop() {
        repeat(4) { ping(); delay(300) }
        while (true) { delay(PING_INTERVAL_MS); ping() }
    }

    private suspend fun DefaultClientWebSocketSession.ping() {
        runCatching { send(Frame.Text(buildJsonObject { put("type", "ping"); put("clientMs", clock.nowMs()) }.toString())) }
    }

    /** Tells the server where this device is. It decides nothing; it keeps the place alive and makes drift visible. */
    private suspend fun DefaultClientWebSocketSession.reportLoop() {
        while (true) {
            delay(REPORT_INTERVAL_MS)
            val position = roomPositionMs() ?: continue
            runCatching {
                send(Frame.Text(buildJsonObject {
                    put("type", "report"); put("positionMs", position); put("isPlaying", mutableState.value.playback.isPlaying)
                }.toString()))
            }
        }
    }

    private fun onFrame(text: String) {
        val received = clock.nowMs()
        val frame = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
        when (frame["type"]?.jsonPrimitive?.content) {
            "welcome" -> {
                val party = frame["party"]?.let { runCatching { json.decodeFromJsonElement(RoomSnapshot.serializer(), it) }.getOrNull() } ?: return
                val you = frame["you"]?.let { runCatching { json.decodeFromJsonElement(RoomMember.serializer(), it) }.getOrNull() }
                val seeded = knocksFromFrame(frame)
                if (seeded.isNotEmpty()) mutableKnocks.update { seedKnocks(seeded) }
                mutableState.update { it.copy(
                    code = party.code, name = party.name, discoverable = party.discoverable, you = you ?: it.you,
                    members = party.members, maxMembers = party.maxMembers, hostOnlyControl = party.hostOnlyControl,
                    guestsCanQueue = party.guestsCanQueue, playback = party.playback, queue = party.queue,
                    connection = Connection.LIVE, error = null, permanent = party.permanent,
                ) }
                if (registerFailed) scope.launch { register() }
            }
            "pong" -> {
                val sentAt = frame["clientMs"]?.jsonPrimitive?.content?.toLongOrNull() ?: return
                val serverMs = frame["serverMs"]?.jsonPrimitive?.content?.toLongOrNull() ?: return
                clock.record(sentAt, serverMs, received)
                mutableState.update { it.copy(clockSynced = clock.synced, roundTripMs = clock.roundTripMs) }
            }
            "state" -> {
                val playback = frame["playback"]?.let { runCatching { json.decodeFromJsonElement(RoomPlayback.serializer(), it) }.getOrNull() } ?: return
                // Older than what is applied: it says nothing.
                if (playback.seq < mutableState.value.playback.seq) return
                mutableState.update { it.copy(playback = playback) }
                // Only the queue's version rides on the state; a mismatch means a queue frame was missed.
                if (playback.queueSeq != mutableState.value.queue.seq) send(buildJsonObject { put("type", "syncQueue") })
            }
            "queue" -> {
                val queue = frame["queue"]?.let { runCatching { json.decodeFromJsonElement(RoomQueue.serializer(), it) }.getOrNull() } ?: return
                if (queue.seq < mutableState.value.queue.seq) return
                mutableState.update { it.copy(queue = queue) }
                if (awaitingAdd.isNotEmpty() && queue.items.any { it.videoId in awaitingAdd }) {
                    awaitingAdd = emptySet()
                    notice(`in`.melo.R.string.together_added_to_room)
                }
            }
            "activity" -> {
                val byId = frame["byId"]?.jsonPrimitive?.content
                if (byId == null || byId == mutableState.value.you?.memberId) return
                val by = frame["by"]?.jsonPrimitive?.content.orEmpty()
                val title = frame["trackTitle"]?.jsonPrimitive?.content.orEmpty()
                if (frame["action"]?.jsonPrimitive?.content == "queueAdd" && title.isNotBlank()) {
                    val more = (frame["trackCount"]?.jsonPrimitive?.content?.toIntOrNull() ?: 1) - 1
                    if (more > 0) notice(`in`.melo.R.string.together_activity_added_more, by, title, more)
                    else notice(`in`.melo.R.string.together_activity_added, by, title)
                }
            }
            "knock" -> {
                mutableKnocks.update { addKnock(it, frame) }
                val who = frame["displayName"]?.jsonPrimitive?.content?.takeIf(String::isNotBlank)
                    ?: frame["userId"]?.jsonPrimitive?.content?.take(8).orEmpty()
                if (who.isNotBlank()) notice(`in`.melo.R.string.together_knock_wants_in, who)
            }
            "members" -> {
                val members = frame["members"]?.let {
                    runCatching { json.decodeFromJsonElement(ListSerializer(RoomMember.serializer()), it) }.getOrNull()
                } ?: return
                announceChanges(mutableState.value, members)
                mutableKnocks.update { pruneKnocks(it, members) }
                mutableState.update { current -> current.copy(
                    members = members.sortedBy(RoomMember::joinedAtMs),
                    maxMembers = frame["maxMembers"]?.jsonPrimitive?.content?.toIntOrNull() ?: current.maxMembers,
                    hostOnlyControl = frame["hostOnlyControl"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: current.hostOnlyControl,
                    guestsCanQueue = frame["guestsCanQueue"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: current.guestsCanQueue,
                    you = current.you?.let { mine -> members.firstOrNull { it.memberId == mine.memberId } } ?: current.you,
                ) }
            }
            "error" -> {
                val reason = frame["error"]?.jsonPrimitive?.content
                Log.w(TAG, "room refused a frame: $reason")
                mutableState.update { it.copy(error = frame["message"]?.jsonPrimitive?.content) }
                if (reason == "queue_full" || reason == "host_only") awaitingAdd = emptySet()
                when (reason) {
                    "queue_full" -> notice(`in`.melo.R.string.together_queue_full)
                    "host_only" -> notice(`in`.melo.R.string.together_host_controls)
                }
                if (reason == "bad_token" || reason == "no_such_party") {
                    val capCode = mutableState.value.code; val capServer = mutableState.value.server
                    scope.launch {
                        val now = mutableState.value
                        if (now.code == capCode && now.server == capServer) endedBy(EndReason.GONE)
                    }
                }
            }
            "bye" -> {
                val reason = when (frame["reason"]?.jsonPrimitive?.content) {
                    "kicked" -> EndReason.REMOVED
                    "left" -> null
                    else -> EndReason.ENDED
                }
                val capCode = mutableState.value.code; val capServer = mutableState.value.server
                scope.launch {
                    val now = mutableState.value
                    if (now.code == capCode && now.server == capServer) {
                        if (reason != null) endedBy(reason) else dropMembership()
                    }
                }
            }
        }
    }

    /** Says who came, who went and who holds the room now, leaving out what this device did itself. */
    private fun announceChanges(before: State, members: List<RoomMember>) {
        val mine = before.you?.memberId ?: return
        if (before.members.isEmpty()) return
        val had = before.members.associateBy(RoomMember::memberId)
        val now = members.associateBy(RoomMember::memberId)
        members.filter { it.memberId !in had && it.memberId != mine }
            .forEach { notice(`in`.melo.R.string.together_activity_joined, it.displayName) }
        before.members.filter { it.memberId !in now && it.memberId != mine }
            .forEach { notice(`in`.melo.R.string.together_activity_left, it.displayName) }
        val newHost = members.firstOrNull(RoomMember::isHost) ?: return
        if (newHost.memberId == before.host?.memberId) return
        if (newHost.memberId == mine) notice(`in`.melo.R.string.together_you_are_host)
        else notice(`in`.melo.R.string.together_new_host, newHost.displayName)
    }

    // -------------------------------------------------------------------------------- plumbing --

    private suspend fun post(url: String, body: String, bearer: String?, userSecret: String? = null): RoomMembership {
        val response = http.post(url) {
            contentType(ContentType.Application.Json)
            bearer?.let { header("Authorization", "Bearer $it") }
            userSecret?.takeIf(String::isNotBlank)?.let { header(USER_SECRET_HEADER, it) }
            setBody(body)
        }
        if (!response.status.isSuccess()) throw response.failure()
        return json.decodeFromString(RoomMembership.serializer(), response.bodyAsText())
    }

    private suspend fun HttpResponse.failure(): TogetherException {
        val error = runCatching { json.decodeFromString(ApiError.serializer(), bodyAsText()) }.getOrNull()
        return TogetherException(error?.code ?: "http_${status.value}", error?.message?.takeIf(String::isNotBlank) ?: "The Together server said ${status.value}.", status.value)
    }

    private fun remember(failure: Throwable) {
        if (failure is CancellationException) return
        Log.w(TAG, "room request failed: ${failure.javaClass.simpleName}")
        mutableState.update { it.copy(error = failure.message) }
    }

    private fun wsBase(server: String) = server.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://")

    private const val TAG = "MeloTogether"
    private const val PREFS = "melo_together"
    private const val KEY_SERVER = "server"
    private const val KEY_NICKNAME = "nickname"
    private const val KEY_DEVICE = "device_id"
    private const val KEY_CODE = "room_code"
    private const val KEY_ROOM_SERVER = "room_server"
    private const val KEY_TOKEN = "room_token"
    private const val KEY_JOINED_AT = "room_joined_at"
    private const val KEY_PERMANENT = "room_permanent"
    private const val KEY_USER_SECRET = "user_secret"
    private const val KEY_KNOCK_SECRET = "knock_secret"
    private const val KEY_KNOCK_CODE = "knock_code"
    private const val KNOCK_POLL_MS = 3_000L
    private const val NAME_REFRESH_DEBOUNCE_MS = 800L
    private const val MAX_NAME = 40
    const val MAX_ROOM_NAME = 48
    /** How many phones a room holds: the server's own bounds, and its default. */
    const val MIN_SIZE = 2
    const val MAX_SIZE = 10
    const val DEFAULT_SIZE = 5
    /** How long a room the server forgot is looked for again before it counts as gone. */
    private const val REVIVE_WINDOW_MS = 3L * 60 * 1000
    private const val REVIVE_RETRY_MS = 4_000L
    /** Refusals that may pass: the room is not back yet, or the server is still starting. */
    private val RETRY_REVIVE = setOf("no_such_party", "host_offline", "create_rate_limited", "server_full", "http_502", "http_503", "http_504")
    private const val PING_INTERVAL_MS = 15_000L
    private const val REPORT_INTERVAL_MS = 10_000L
    private const val END_GRACE_MS = 1_500L
    /** A room outlives a process for at most this long; the server ends every room after 12 hours. */
    private const val RESTORE_WINDOW_MS = 12L * 60 * 60 * 1000
}

// ---------------------------------------------------------------- bot control API: pure seams --

/** The header the bot's control API reads its token from. */
internal const val BOT_TOKEN_HEADER = "X-Bot-Token"
internal const val BOT_NOT_CONFIGURED = "bot_not_configured"

/** One call to the bot's control API, fully built before anything touches the network. */
internal data class BotRequest(val url: String, val headers: Map<String, String>, val body: String)

internal fun botConfigured(baseUrl: String, token: String): Boolean = baseUrl.isNotBlank() && token.isNotBlank()

/** `{base}/{path}` with the token header, or null when the build has no address or token (then nothing is sent). */
internal fun botRequest(baseUrl: String, token: String, path: String, body: JsonObject): BotRequest? {
    if (!botConfigured(baseUrl, token)) return null
    return BotRequest("${baseUrl.trim().trimEnd('/')}/${path.trimStart('/')}", mapOf(BOT_TOKEN_HEADER to token.trim()), body.toString())
}

internal fun botStartBody(code: String): JsonObject = buildJsonObject { put("code", code.trim().uppercase()) }
internal fun botStopBody(): JsonObject = buildJsonObject { }
/** The bot's volume, held to its 0..100. */
internal fun botVolumeBody(percent: Int): JsonObject = buildJsonObject { put("percent", percent.coerceIn(0, 100)) }
internal fun botMuteBody(muted: Boolean): JsonObject = buildJsonObject { put("muted", muted) }

/** Bot volume/mute and whether it is following a room, as GET /state answers it. */
data class BotState(
    val volume: Int = 80, val muted: Boolean = false,
    val following: Boolean = false, val connected: Boolean = false, val channelName: String = "",
)

internal fun parseBotState(body: String): BotState {
    val obj = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return BotState()
    val vol = obj["volume"]?.jsonPrimitive?.content?.toIntOrNull() ?: obj["percent"]?.jsonPrimitive?.content?.toIntOrNull() ?: 80
    val muted = obj["muted"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
    val following = obj["following"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
    val connected = obj["connected"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
    val channel = obj["channelName"]?.jsonPrimitive?.content.orEmpty()
    return BotState(vol.coerceIn(0, 100), muted, following, connected, channel)
}

/** Null for a 2xx; otherwise the refusal, with the API's `{"error": ...}` as its message when it sent one. */
internal fun botFailure(status: Int, body: String): Together.TogetherException? {
    if (status in 200..299) return null
    val said = runCatching { Json.parseToJsonElement(body).jsonObject["error"]?.jsonPrimitive?.content }.getOrNull()
        ?.takeIf(String::isNotBlank)?.take(200)
    val code = if (status == 401) "bot_unauthorized" else "bot_http_$status"
    return Together.TogetherException(code, "The bot said $status${said?.let { ": $it" }.orEmpty()}.", status)
}
