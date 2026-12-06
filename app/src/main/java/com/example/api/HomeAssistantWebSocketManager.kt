package com.example.api

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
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
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * Production-grade Home Assistant WebSocket Manager.
 * 
 * Provides:
 * - Persistent sub-second bidirectional WebSocket connectivity
 * - Automated auth handshake (auth_required -> auth -> auth_ok)
 * - Baseline state retrieval (get_states) & incremental event subscription (subscribe_events)
 * - Thread-safe service call dispatching (call_service)
 * - 15-second ping/pong heartbeat with 5-second zombie connection auto-remediation
 * - Exponential backoff with random jitter on disconnects
 * - Android ConnectivityManager network transitions (Wi-Fi/Cellular) auto-reconnection
 */
class HomeAssistantWebSocketManager private constructor(private val appContext: Context) {

    companion object {
        private const val TAG = "HA_WS_Manager"
        private const val PING_INTERVAL_MS = 15_000L
        private const val PING_TIMEOUT_MS = 5_000L
        private const val HOST_FAILOVER_THRESHOLD = 2
        private const val RECONCILE_INTERVAL_MS = 300_000L

        /**
         * How often a state snapshot is published to collectors.
         *
         * 200 ms caps the downstream rebuild rate at five a second however fast events
         * arrive, and is well under the ~250 ms poll both awaitHeadState loops use, so it
         * costs command confirmation nothing.
         */
        private const val STATE_PUBLISH_INTERVAL_MS = 200L

        @Volatile
        private var instance: HomeAssistantWebSocketManager? = null

        fun getInstance(context: Context): HomeAssistantWebSocketManager {
            return instance ?: synchronized(this) {
                instance ?: HomeAssistantWebSocketManager(context.applicationContext).also { instance = it }
            }
        }
    }

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val moshi = Moshi.Builder()
        .add(KotlinJsonAdapterFactory())
        .build()

    private val entityStateListAdapter = moshi.adapter<List<EntityState>>(
        Types.newParameterizedType(List::class.java, EntityState::class.java)
    )
    private val entityStateAdapter = moshi.adapter(EntityState::class.java)

    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // Indefinite read for persistent stream
        .pingInterval(10, TimeUnit.SECONDS) // Transport-level ping: a dead/half-open socket fails within ~10s instead of hanging
        .retryOnConnectionFailure(true)
        .build()

    // Observable states
    private val _connectionState = MutableStateFlow<HaConnectionState>(HaConnectionState.Disconnected)
    val connectionState: StateFlow<HaConnectionState> = _connectionState.asStateFlow()

    private val _states = MutableStateFlow<Map<String, EntityState>>(emptyMap())
    val states: StateFlow<Map<String, EntityState>> = _states.asStateFlow()

    private val _stateUpdates = MutableSharedFlow<EntityState>(extraBufferCapacity = 64)
    val stateUpdates: SharedFlow<EntityState> = _stateUpdates.asSharedFlow()

    private val _usingBackupUrl = MutableStateFlow(false)
    val usingBackupUrl: StateFlow<Boolean> = _usingBackupUrl.asStateFlow()

    // Active session configuration
    @Volatile private var currentRawUrl: String = ""
    @Volatile private var currentToken: String = ""
    @Volatile private var currentWsUrl: String = ""
    @Volatile private var isExplicitlyDisconnected = false

    /**
     * Set when Home Assistant rejects our token, cleared only when fresh credentials arrive.
     *
     * Without it, `auth_invalid` set `canRetry = false` and closed with 4001 -- and then
     * onClosed, which does not special-case that, overwrote the state with Disconnected and
     * scheduled a reconnect anyway. `canRetry` was written twice and read nowhere. The result
     * was a new socket and a fresh failed login roughly every 10s forever: ~8,600 rejected
     * logins per panel per day against HA's auth endpoint, which will trip ip_ban where it is
     * enabled. Because consecutiveHostFailures increments on each one, it also flapped
     * primary/backup every two attempts. The panel showed a generic "Network error" and never
     * said the token was the problem.
     */
    private val authRejected: Boolean get() = !HaSession.canSend()

    /** The token sent in the last auth message, so a refusal is reported against the right one. */
    @Volatile private var lastTokenSent: String = ""

    /**
     * Whether this socket holds HaSession's one permit for a token Home Assistant has not
     * accepted yet. Released on auth_ok, auth_invalid, or the socket going away.
     */
    private val holdingProbe = java.util.concurrent.atomic.AtomicBoolean(false)
    private var probeWaitJob: Job? = null

    private fun releaseProbe() {
        if (holdingProbe.getAndSet(false)) HaSession.releaseProbe()
    }

    /** A REST request is asking Home Assistant about the token right now: connect once it has an answer. */
    private fun connectWhenTokenChecked() {
        if (probeWaitJob?.isActive == true) return
        probeWaitJob = scope.launch {
            while (isActive) {
                delay(1_000L)
                if (isExplicitlyDisconnected || !HaSession.canSend()) return@launch
                if (HaSession.isConfirmed(HaSession.currentToken()) || HaSession.tryAcquireProbe().also { if (it) HaSession.releaseProbe() }) {
                    connectInternal()
                    return@launch
                }
            }
        }
    }

    // Primary/backup host failover (independent of the ViewModel's own REST-level failover)
    @Volatile private var primaryRawUrl: String = ""
    @Volatile private var backupRawUrl: String = ""
    @Volatile private var usingBackup: Boolean = false
    private var consecutiveHostFailures = 0

    // WebSocket instance & tracking
    @Volatile private var activeWebSocket: WebSocket? = null
    private val messageIdGenerator = AtomicInteger(1)
    private val pendingRequests = ConcurrentHashMap<Int, CompletableDeferred<JSONObject>>()
    
    // Heartbeat & Reconnect Jobs
    private var heartbeatJob: Job? = null
    private var reconnectJob: Job? = null
    private var sessionJob: Job? = null
    private var reconcileJob: Job? = null
    /**
     * Waits between reconnects: 2 s, 5 s, 15 s, 30 s, then every 60 s (2026-12-06). This was 1 s
     * doubling to a 10 s cap, which kept a restarting Home Assistant busy with a new socket every
     * few seconds for as long as it took to come back.
     */
    private val backoff = HaBackoff()
    private var networkCallbackRegistered = false

    // Bumped every time a socket is created or torn down. Each socket's callbacks capture the value
    // they were created with and ignore themselves once it is stale, so a dying old socket can never
    // trigger a reconnect that kills the new, healthy one.
    private val connectionGeneration = AtomicInteger(0)
    @Volatile private var lastConnectStartMs = 0L

    // Entities updated by live events since the last state snapshot was requested.
    private val eventTouchedIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * The authoritative state map, mutated in place.
     *
     * [_states] used to BE the store, rebuilt with `HashMap(currentMap)` on every `state_changed`
     * event. With ~1200 entities that copied the whole map for a single changed value, and every
     * copy also woke three O(all-entities) consumers: the ViewModel rebuilding every zone, the
     * pool, solar and alarm state; the foreground service writing SharedPreferences; and the car
     * screens. Measured on the Tab A9 sitting idle on 15.0: roughly 20 MB of garbage collected
     * every one to three minutes, heap sawtoothing between 23 and 45 MB, forever.
     *
     * Updating this map is now O(1). A snapshot is published on the cadence below instead.
     */
    private val liveStates = ConcurrentHashMap<String, EntityState>()

    /** Set when [liveStates] has changed since the last published snapshot. */
    private val statesDirty = java.util.concurrent.atomic.AtomicBoolean(false)

    private var publishJob: Job? = null

    init {
        HomeNetwork.init(appContext)
        HaSession.init(appContext)
        registerNetworkCallback()
        startStatePublisher()
        // One refusal anywhere (REST, the service's alarm watch, this socket) closes this socket
        // too, and nothing reconnects until a new sign-in.
        scope.launch {
            HaSession.refusal.collect { refusal ->
                if (refusal != null && !isExplicitlyDisconnected) {
                    disconnect()
                    _connectionState.value = HaConnectionState.Error(
                        "Home Assistant refused this device's token. Sign in again.",
                        canRetry = false
                    )
                }
            }
        }
    }

    /** Nothing is sent without a token Home Assistant has not refused (see HaSession). */
    private fun mayConnect(): Boolean {
        if (HaSession.canSend()) return true
        Log.w(TAG, if (HaSession.isRefused()) "Not connecting: Home Assistant refused this device's token" else "Not connecting: not signed in")
        return false
    }

    /**
     * Whether the home (backup) address may be used right now: only on the home Wi-Fi.
     *
     * The ViewModel already only asked for the home address at home, but the background service
     * and Android Auto passed it as the backup with no check, and this class failed over to it on
     * its own after two failures, on any network. The token then went over plain HTTP to whatever
     * answered at the home address. Every switch to it now asks here.
     */
    private fun homeAddressAllowed(): Boolean = try {
        HomeNetwork.onHomeWifi(appContext)
    } catch (e: Exception) {
        false
    }

    /** A LAN address the token may not go to from here. The main address is never one ([resolveMainHaUrl]). */
    private fun blockedHere(rawUrl: String): Boolean =
        ((backupRawUrl.isNotEmpty() && rawUrl == backupRawUrl) || isLocalAddress(rawUrl)) && !homeAddressAllowed()

    /**
     * Publishes a snapshot of [liveStates] at most every [STATE_PUBLISH_INTERVAL_MS], and only
     * when something actually changed.
     *
     * Home Assistant sends one event per changed entity, and this house has power meters that
     * report every few seconds, so events arrive in bursts. Rebuilding the whole UI model for each
     * one in turn is wasted work — every snapshot but the last is already stale by the time it is
     * processed. Coalescing bounds the downstream cost to a handful of rebuilds per second no
     * matter how chatty the source is.
     *
     * The delay this adds is bounded by the interval. Both `awaitHeadState` implementations poll
     * this map every 250 ms against a 15 s deadline, so a fifth of a second costs them nothing,
     * and [stateUpdates] still fires per entity the instant an event lands for anything that needs
     * to react immediately.
     */
    private fun startStatePublisher() {
        publishJob?.cancel()
        publishJob = scope.launch {
            while (isActive) {
                delay(STATE_PUBLISH_INTERVAL_MS)
                if (statesDirty.compareAndSet(true, false)) {
                    _states.value = HashMap(liveStates)
                }
            }
        }
    }

    /** Publishes immediately, for the points where waiting for the next tick would be wrong. */
    private fun publishStatesNow() {
        statesDirty.set(false)
        _states.value = HashMap(liveStates)
    }

    /**
     * Converts standard HTTP/HTTPS Home Assistant base URL to WS/WSS URL
     */
    fun toWebSocketUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return ""

        val withScheme = if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true) &&
            !trimmed.startsWith("ws://", ignoreCase = true) &&
            !trimmed.startsWith("wss://", ignoreCase = true)
        ) {
            "http://$trimmed"
        } else {
            trimmed
        }

        var wsScheme = when {
            withScheme.startsWith("https://", ignoreCase = true) -> withScheme.replaceFirst("https://", "wss://", ignoreCase = true)
            withScheme.startsWith("http://", ignoreCase = true) -> withScheme.replaceFirst("http://", "ws://", ignoreCase = true)
            else -> withScheme
        }

        if (!wsScheme.endsWith("/")) {
            wsScheme += "/"
        }

        return if (wsScheme.endsWith("/api/websocket/")) {
            wsScheme.removeSuffix("/")
        } else if (wsScheme.endsWith("/api/websocket")) {
            wsScheme
        } else {
            "${wsScheme}api/websocket"
        }
    }

    /**
     * Connect or update connection credentials
     */
    @Suppress("UNUSED_PARAMETER")
    fun connect(rawUrl: String, token: String = "") {
        // The token always comes from HaSession; the parameter is kept for the callers' sake.
        if (rawUrl.isBlank() || !mayConnect()) return

        currentRawUrl = rawUrl
        currentToken = HaSession.currentToken()
        currentWsUrl = toWebSocketUrl(rawUrl)
        isExplicitlyDisconnected = false
        backoff.reset()
        reconnectJob?.cancel()

        Log.i(TAG, "Connecting to Home Assistant WebSocket: $currentWsUrl")
        connectInternal()
    }

    /**
     * Connect with awareness of a backup URL: if the currently active host fails to
     * (re)connect [HOST_FAILOVER_THRESHOLD] times in a row, subsequent reconnect attempts
     * automatically swap to the other host instead of retrying a possibly-dead one forever.
     * Pass a blank/identical [backupUrl] to behave exactly like [connect].
     */
    @Suppress("UNUSED_PARAMETER")
    fun connectWithFailover(primaryUrl: String, backupUrl: String, token: String = "", preferBackup: Boolean = false) {
        // The token always comes from HaSession: a refused one is never sent again, and a new
        // sign-in reaches the socket without every caller having to pass it along.
        if (primaryUrl.isBlank() || !mayConnect()) return
        val sessionToken = HaSession.currentToken()

        // The service, the ViewModel and the Android Auto helper all ask for a connection at startup;
        // don't tear down a connection that is already up (or coming up) with identical settings.
        val effectiveBackup = backupUrl.takeIf { it.isNotBlank() && it != primaryUrl } ?: ""
        val state = _connectionState.value
        val alreadyRunning = !isExplicitlyDisconnected && activeWebSocket != null &&
            primaryRawUrl == primaryUrl && backupRawUrl == effectiveBackup && currentToken == sessionToken &&
            (state is HaConnectionState.Connected || state is HaConnectionState.Authenticating || state is HaConnectionState.Connecting)
        if (alreadyRunning) {
            Log.d(TAG, "Already connected/connecting with identical settings; skipping redundant connect")
            return
        }

        primaryRawUrl = primaryUrl
        backupRawUrl = effectiveBackup
        consecutiveHostFailures = 0
        usingBackup = preferBackup && backupRawUrl.isNotEmpty() && homeAddressAllowed()
        _usingBackupUrl.value = usingBackup

        val startRawUrl = if (usingBackup) backupRawUrl else primaryRawUrl
        currentToken = sessionToken
        currentRawUrl = startRawUrl
        currentWsUrl = toWebSocketUrl(startRawUrl)
        isExplicitlyDisconnected = false
        backoff.reset()
        reconnectJob?.cancel()

        Log.i(TAG, "Connecting to Home Assistant WebSocket (${if (usingBackup) "backup" else "primary"}): $currentWsUrl")
        connectInternal()
    }

    /**
     * Disconnects cleanly and stops auto-reconnect
     */
    fun disconnect() {
        isExplicitlyDisconnected = true
        connectionGeneration.incrementAndGet()
        probeWaitJob?.cancel()
        releaseProbe()
        heartbeatJob?.cancel()
        reconcileJob?.cancel()
        sessionJob?.cancel()
        reconnectJob?.cancel()

        activeWebSocket?.close(1000, "Client initiated clean disconnect")
        activeWebSocket = null
        _connectionState.value = HaConnectionState.Disconnected
        Log.i(TAG, "Clean disconnect executed.")
    }

    private fun connectInternal() {
        if (isExplicitlyDisconnected) return
        // Checked on every attempt, reconnects included: a refusal elsewhere, or a sign-out, since
        // the last one means this attempt is never made.
        if (!mayConnect()) return
        currentToken = HaSession.currentToken()
        if (currentWsUrl.isEmpty()) return
        releaseProbe()
        if (!HaSession.isConfirmed(currentToken)) {
            if (!HaSession.tryAcquireProbe()) {
                connectWhenTokenChecked()
                return
            }
            holdingProbe.set(true)
        }

        // Every attempt, the first and each reconnect, checks the network it is about to use. A
        // phone that was home and has just left must not retry the home address on the new one.
        if (blockedHere(currentRawUrl)) {
            val main = primaryRawUrl.takeIf { it.isNotEmpty() && !blockedHere(it) }
            if (main == null) {
                Log.w(TAG, "Not connecting: the home address is only used on the home Wi-Fi, and there is no main address")
                _connectionState.value = HaConnectionState.Error("The home address is only used on the home Wi-Fi")
                return
            }
            Log.i(TAG, "Off the home Wi-Fi: using the main address instead of the home one")
            usingBackup = false
            _usingBackupUrl.value = false
            consecutiveHostFailures = 0
            currentRawUrl = main
            currentWsUrl = toWebSocketUrl(main)
        }

        // Invalidate every callback from any previous socket BEFORE tearing it down.
        val myGen = connectionGeneration.incrementAndGet()
        lastConnectStartMs = System.currentTimeMillis()

        // Clean any existing connection
        heartbeatJob?.cancel()
        reconcileJob?.cancel()
        sessionJob?.cancel()
        activeWebSocket?.cancel()
        activeWebSocket = null

        _connectionState.value = HaConnectionState.Connecting(currentWsUrl)

        val request = try {
            Request.Builder()
                .url(currentWsUrl)
                .build()
        } catch (e: Exception) {
            Log.e(TAG, "Invalid WebSocket URL: $currentWsUrl", e)
            _connectionState.value = HaConnectionState.Error("Invalid WebSocket URL: ${e.message}", canRetry = false)
            return
        }

        activeWebSocket = okHttpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (myGen != connectionGeneration.get()) return
                Log.d(TAG, "WebSocket transport opened. Awaiting auth_required...")
                _connectionState.value = HaConnectionState.Authenticating
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (myGen != connectionGeneration.get()) return
                handleIncomingMessage(webSocket, text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                Log.w(TAG, "WebSocket closing (code $code): $reason")
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (myGen != connectionGeneration.get()) return
                releaseProbe()
                Log.w(TAG, "WebSocket closed (code $code): $reason")
                // authRejected: retrying a token HA has already refused just hammers the
                // auth endpoint. Keep the Error state so the UI keeps saying why.
                if (!isExplicitlyDisconnected && !authRejected) {
                    _connectionState.value = HaConnectionState.Disconnected
                    scheduleReconnect("Socket closed ($code: $reason)")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (myGen != connectionGeneration.get()) return
                releaseProbe()
                Log.e(TAG, "WebSocket failure: ${t.localizedMessage}", t)
                // Home Assistant answered the upgrade with 401 or 403 (a banned address gets 403
                // for everything). That is not a network error to retry.
                val code = response?.code
                if (code == 401 || code == 403) {
                    HaSession.reportRefused(code, "GET ${webSocket.request().url.encodedPath}", "websocket", lastTokenSent)
                    _connectionState.value = HaConnectionState.Error(
                        "Home Assistant refused the connection ($code). Sign in again.",
                        canRetry = false
                    )
                    return
                }
                if (!isExplicitlyDisconnected && !authRejected) {
                    _connectionState.value = HaConnectionState.Error("Network error: ${t.localizedMessage}")
                    scheduleReconnect("Socket failure: ${t.localizedMessage}")
                }
            }
        })
    }

    /**
     * Processes incoming WebSocket JSON messages
     */
    private fun handleIncomingMessage(webSocket: WebSocket, text: String) {
        try {
            val json = JSONObject(text)
            val type = json.optString("type")

            when (type) {
                "auth_required" -> {
                    val haVersion = json.optString("ha_version", "unknown")
                    Log.i(TAG, "Received auth_required (HA version $haVersion). Sending auth token...")
                    _connectionState.value = HaConnectionState.Authenticating
                    
                    val token = HaSession.currentToken()
                    if (token.isEmpty() || HaSession.isRefused()) {
                        // Signed out or refused since this socket opened: send nothing.
                        webSocket.close(1000, "Not signed in")
                        return
                    }
                    lastTokenSent = token
                    val authMsg = JSONObject().apply {
                        put("type", "auth")
                        put("access_token", token)
                    }
                    webSocket.send(authMsg.toString())
                }

                "auth_ok" -> {
                    val haVersion = json.optString("ha_version", null)
                    Log.i(TAG, "Authentication SUCCESS! Connected to Home Assistant $haVersion")
                    _connectionState.value = HaConnectionState.Connected(haVersion)
                    backoff.reset() // Reset backoff on success
                    HaSession.confirm(lastTokenSent)
                    releaseProbe()
                    consecutiveHostFailures = 0 // Current host is healthy again

                    sessionJob?.cancel()
                    sessionJob = scope.launch {
                        // Subscribe FIRST so no change can slip between the snapshot and the subscription,
                        // then load the snapshot and merge it beneath anything already received via events.
                        // If either step fails the connection is useless (connected but frozen), so reconnect.
                        if (!subscribeToStateEvents()) {
                            forceReconnect("subscribe_events failed")
                            return@launch
                        }
                        if (!fetchBaselineStates()) {
                            forceReconnect("get_states failed")
                            return@launch
                        }
                        startHeartbeat()
                        startReconcileLoop()
                    }
                }

                "auth_invalid" -> {
                    val message = json.optString("message", "Invalid access token")
                    Log.e(TAG, "Authentication FAILED: $message")
                    // Stops everything (REST, the service, Android Auto), drops the token and logs
                    // the refusal. This socket is closed below and never reopened with it.
                    HaSession.reportRefused(401, "/api/websocket (auth)", "websocket", lastTokenSent)
                    releaseProbe()
                    _connectionState.value = HaConnectionState.Error(
                        "Home Assistant rejected the access token. Update it in Settings.",
                        canRetry = false
                    )
                    webSocket.close(4001, "Auth Invalid")
                }

                "result" -> {
                    val id = json.optInt("id", -1)
                    if (id != -1) {
                        val deferred = pendingRequests.remove(id)
                        deferred?.complete(json)
                    }
                }

                "event" -> {
                    val eventObj = json.optJSONObject("event")
                    if (eventObj != null && eventObj.optString("event_type") == "state_changed") {
                        val dataObj = eventObj.optJSONObject("data")
                        if (dataObj != null) {
                            handleStateChangeEvent(dataObj)
                        }
                    }
                }

                "pong" -> {
                    val id = json.optInt("id", -1)
                    if (id != -1) {
                        pendingRequests.remove(id)?.complete(json)
                    }
                }

                else -> {
                    Log.v(TAG, "Received unhandled HA message type: $type")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed parsing incoming WebSocket message: $text", e)
        }
    }

    /**
     * Full state snapshot (get_states), merged UNDER anything newer already received via live events,
     * so the snapshot can never overwrite a fresher value. Also used as a periodic self-healing
     * reconcile. Returns false if the snapshot could not be loaded.
     */
    private suspend fun fetchBaselineStates(): Boolean {
        val id = messageIdGenerator.getAndIncrement()
        val request = JSONObject().apply {
            put("id", id)
            put("type", "get_states")
        }

        val deferred = CompletableDeferred<JSONObject>()
        pendingRequests[id] = deferred

        // Events applied from here on may be newer than the snapshot we are about to receive.
        eventTouchedIds.clear()

        if (!sendJson(request)) {
            pendingRequests.remove(id)
            Log.w(TAG, "Failed to request state snapshot: WebSocket inactive.")
            return false
        }

        val response = withTimeoutOrNull(20_000L) { deferred.await() }
        if (response == null || !response.optBoolean("success", false)) {
            pendingRequests.remove(id)
            Log.w(TAG, "Failed to retrieve state snapshot or request timed out.")
            return false
        }

        val resultArray = response.optJSONArray("result") ?: return false
        val baseline = parseEntityStates(resultArray).associateBy { it.entity_id }
        val touched = HashSet(eventTouchedIds)

        // Merge into the live map rather than replacing it, so events that arrived while the
        // snapshot was in flight are not rolled back to older values.
        val merged = HashMap(baseline)
        for ((entityId, cur) in liveStates) {
            val base = baseline[entityId]
            val keepCurrent = if (base == null) {
                // Only in our map: keep it if a live event created it after the snapshot was taken,
                // otherwise it is a leftover from an older connection and has since been removed.
                entityId in touched
            } else {
                // ISO-8601 UTC timestamps compare correctly as strings; ties keep the existing object.
                (cur.last_updated ?: "") >= (base.last_updated ?: "")
            }
            if (keepCurrent) merged[entityId] = cur
        }
        liveStates.keys.retainAll(merged.keys)
        liveStates.putAll(merged)
        // A fresh snapshot is why the socket reconnected or reconciled; publish it rather than
        // leaving the UI a tick behind after a reconnect.
        publishStatesNow()
        Log.i(TAG, "State snapshot merged: ${baseline.size} entities")
        return true
    }

    /**
     * Real-time event subscription (subscribe_events -> state_changed).
     * Returns false if Home Assistant did not confirm the subscription.
     */
    private suspend fun subscribeToStateEvents(): Boolean {
        val id = messageIdGenerator.getAndIncrement()
        val request = JSONObject().apply {
            put("id", id)
            put("type", "subscribe_events")
            put("event_type", "state_changed")
        }

        val deferred = CompletableDeferred<JSONObject>()
        pendingRequests[id] = deferred

        if (!sendJson(request)) {
            pendingRequests.remove(id)
            Log.w(TAG, "Failed to send subscribe_events: WebSocket inactive.")
            return false
        }

        val response = withTimeoutOrNull(10_000L) { deferred.await() }
        return if (response != null && response.optBoolean("success", false)) {
            Log.i(TAG, "Successfully subscribed to state_changed events.")
            true
        } else {
            pendingRequests.remove(id)
            Log.w(TAG, "Failed to subscribe to state_changed events.")
            false
        }
    }

    /**
     * Periodically re-syncs the full state (merged, never overwriting newer live data) so that any
     * event that was somehow missed is healed within minutes instead of staying wrong indefinitely.
     */
    private fun startReconcileLoop() {
        reconcileJob?.cancel()
        reconcileJob = scope.launch {
            var failures = 0
            while (isActive) {
                delay(RECONCILE_INTERVAL_MS)
                if (_connectionState.value !is HaConnectionState.Connected) continue
                if (fetchBaselineStates()) {
                    failures = 0
                } else if (++failures >= 2) {
                    forceReconnect("periodic state reconcile failed twice")
                    break
                }
            }
        }
    }

    /**
     * Drops the current socket and reconnects through the normal backoff path.
     */
    private fun forceReconnect(reason: String) {
        if (isExplicitlyDisconnected) return
        Log.w(TAG, "Forcing reconnect: $reason")
        scheduleReconnect(reason)
        activeWebSocket?.cancel()
    }

    /**
     * Processes incremental state updates
     */
    private fun handleStateChangeEvent(dataObj: JSONObject) {
        val entityId = dataObj.optString("entity_id")
        if (entityId.isEmpty()) return

        val newStateObj = dataObj.optJSONObject("new_state")
        if (newStateObj != null) {
            try {
                val newState = entityStateAdapter.fromJson(newStateObj.toString())
                if (newState != null) {
                    eventTouchedIds.add(entityId)
                    // O(1). The snapshot everyone downstream reads is published on a timer by
                    // startStatePublisher; this used to copy the entire map here instead.
                    liveStates[entityId] = newState
                    statesDirty.set(true)
                    // Per-entity, still immediate: anything waiting on one specific entity gets it
                    // without waiting for the next snapshot.
                    _stateUpdates.tryEmit(newState)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error parsing entity state update for $entityId", e)
            }
        } else {
            // Entity removed
            if (liveStates.remove(entityId) != null) {
                statesDirty.set(true)
            }
        }
    }

    /**
     * Thread-safe service call dispatching over WebSocket
     */
    suspend fun callService(
        domain: String,
        service: String,
        serviceData: Map<String, Any?>? = null,
        target: Map<String, Any?>? = null
    ): Boolean {
        val id = messageIdGenerator.getAndIncrement()
        val request = JSONObject().apply {
            put("id", id)
            put("type", "call_service")
            put("domain", domain)
            put("service", service)
            if (!serviceData.isNullOrEmpty()) {
                put("service_data", JSONObject(serviceData))
            }
            if (!target.isNullOrEmpty()) {
                put("target", JSONObject(target))
            }
        }

        val deferred = CompletableDeferred<JSONObject>()
        pendingRequests[id] = deferred

        // Every exit from here has to drop the pending entry. The timeout and send-failure
        // branches used to return without removing it, so each one stranded a CompletableDeferred
        // in a map nothing ever sweeps. On a wall panel that runs for months behind flaky wifi,
        // that grows without bound. The other request paths already remove on failure.
        return try {
            if (!sendJson(request)) {
                Log.e(TAG, "Failed sending call_service $domain.$service: WebSocket inactive.")
                return false
            }
            val response = withTimeoutOrNull(10_000L) { deferred.await() }
            if (response == null) {
                Log.w(TAG, "call_service $domain.$service timed out after 10s.")
                return false
            }
            val success = response.optBoolean("success", false)
            if (!success) {
                val err = response.optJSONObject("error")
                Log.e(TAG, "call_service $domain.$service returned error: ${err?.optString("message")}")
            }
            success
        } finally {
            pendingRequests.remove(id)
        }
    }

    /**
     * Heartbeat & Zombie Connection Detection (every 15s ping, 5s timeout)
     */
    private fun startHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive) {
                delay(PING_INTERVAL_MS)
                
                val pingId = messageIdGenerator.getAndIncrement()
                val pingRequest = JSONObject().apply {
                    put("id", pingId)
                    put("type", "ping")
                }

                val deferred = CompletableDeferred<JSONObject>()
                pendingRequests[pingId] = deferred

                val sent = sendJson(pingRequest)
                if (sent) {
                    val pong = withTimeoutOrNull(PING_TIMEOUT_MS) { deferred.await() }
                    if (pong == null) {
                        Log.w(TAG, "Ping heartbeat TIMEOUT! Zombie connection detected. Force-closing socket...")
                        pendingRequests.remove(pingId)
                        activeWebSocket?.cancel()
                        scheduleReconnect("Ping heartbeat timeout")
                        break
                    }
                } else {
                    Log.w(TAG, "Failed to send ping heartbeat. Socket inactive.")
                    scheduleReconnect("Failed sending ping")
                    break
                }
            }
        }
    }

    /**
     * Exponential backoff reconnection with random jitter
     */
    private fun scheduleReconnect(reason: String) {
        if (isExplicitlyDisconnected || authRejected) return
        // A reconnect is already pending for this failure (e.g. the socket callback and the heartbeat
        // both report the same dead connection): don't count it twice or reset its delay.
        if (reconnectJob?.isActive == true) return
        heartbeatJob?.cancel()
        reconcileJob?.cancel()
        sessionJob?.cancel()

        consecutiveHostFailures++
        // Back to the main address is always allowed; over to the home one only on the home Wi-Fi.
        if (backupRawUrl.isNotEmpty() && consecutiveHostFailures >= HOST_FAILOVER_THRESHOLD &&
            (usingBackup || homeAddressAllowed())
        ) {
            usingBackup = !usingBackup
            val nextRawUrl = if (usingBackup) backupRawUrl else primaryRawUrl
            currentRawUrl = nextRawUrl
            currentWsUrl = toWebSocketUrl(nextRawUrl)
            _usingBackupUrl.value = usingBackup
            consecutiveHostFailures = 0
            Log.w(TAG, "Repeated failures on previous host; failing over to ${if (usingBackup) "backup" else "primary"} URL: $currentWsUrl")
        }

        val wait = backoff.next()
        reconnectJob = scope.launch {
            val jitter = Random.nextLong(0, 1000)
            val delayDuration = wait + jitter
            Log.i(TAG, "Scheduling reconnect in ${delayDuration}ms due to: $reason")
            delay(delayDuration)
            connectInternal()
        }
    }

    /**
     * Trigger immediate reconnection (e.g. from network callback or UI manual retry)
     */
    fun triggerImmediateReconnect() {
        if (isExplicitlyDisconnected || !HaSession.canSend()) return
        // Network callbacks can fire several times in a burst; don't restart an attempt that just began.
        if (System.currentTimeMillis() - lastConnectStartMs < 1_500L) return
        // A network change is a real reason to try now, but a Home Assistant that is down (still
        // backing off past the first steps) is not hammered by each callback: wait it out.
        if (backoff.failureCount >= 2 && reconnectJob?.isActive == true) return
        Log.i(TAG, "Triggering immediate reconnection...")
        backoff.reset()
        consecutiveHostFailures = 0
        reconnectJob?.cancel()
        connectInternal()
    }

    /**
     * Helper to safely serialize and send JSON
     */
    private fun sendJson(json: JSONObject): Boolean {
        val socket = activeWebSocket ?: return false
        return try {
            socket.send(json.toString())
        } catch (e: Exception) {
            Log.e(TAG, "Socket send exception: ${e.localizedMessage}", e)
            false
        }
    }

    /**
     * Parses a JSONArray into List<EntityState>
     */
    private fun parseEntityStates(jsonArray: JSONArray): List<EntityState> {
        val list = mutableListOf<EntityState>()
        for (i in 0 until jsonArray.length()) {
            val itemObj = jsonArray.optJSONObject(i) ?: continue
            try {
                val parsed = entityStateAdapter.fromJson(itemObj.toString())
                if (parsed != null) {
                    list.add(parsed)
                }
            } catch (e: Exception) {
                // Ignore single malformed entity and continue
            }
        }
        return list
    }

    /**
     * Android ConnectivityManager.NetworkCallback Integration
     */
    private fun registerNetworkCallback() {
        if (networkCallbackRegistered) return
        try {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm != null) {
                val request = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()

                cm.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        Log.i(TAG, "Network became AVAILABLE. Reconnecting if disconnected...")
                        val state = _connectionState.value
                        if (state is HaConnectionState.Disconnected || state is HaConnectionState.Error) {
                            triggerImmediateReconnect()
                        }
                    }

                    override fun onLost(network: Network) {
                        Log.w(TAG, "Network LOST.")
                    }

                    override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                        val hasInternet = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        if (hasInternet) {
                            val state = _connectionState.value
                            if (state is HaConnectionState.Disconnected || state is HaConnectionState.Error) {
                                triggerImmediateReconnect()
                            }
                        }
                    }
                })
                networkCallbackRegistered = true
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed registering NetworkCallback: ${e.message}", e)
        }
    }
}
