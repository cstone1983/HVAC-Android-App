package com.example.api

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The one place the Home Assistant token comes from, and the one switch that stops every request
 * when Home Assistant refuses it (2026-12-06).
 *
 * Home Assistant bans an address after a few failed logins (`ip_ban`, five here), and a request
 * with a refused token, or with no token at all, counts as one. On 2026-12-06 the house's public
 * address was banned twice in one afternoon: the app polled `/api/states` every 8 seconds, three
 * tries 2 seconds apart, and the background service asked for the alarm every 10 seconds, all
 * with a token Home Assistant would not take (or none), and nothing stopped on a 401.
 *
 * The rules now:
 * - Every request reads the token from here at the moment it is sent ([currentToken]). Nothing
 *   keeps a copy of its own, so a new sign-in replaces the old token everywhere at once.
 * - No token, no request. The REST client and the WebSocket check [canSend] first.
 * - The first 401 or 403 stops everything: the token is dropped, remembered as refused so it is
 *   never sent again (a token built in from `.env` included), the refusal is written to a local
 *   log, and [refusal] tells the app to show the sign-in screen. One refusal is one failed
 *   attempt, not five.
 * - Until Home Assistant has accepted a token once, only one request at a time may carry it
 *   ([acquireProbe]). Otherwise a revoked token at start-up went out on the state poll, the
 *   WebSocket and the history reads at once, and each came back as its own failed login before
 *   the first refusal could stop the rest.
 * - Signing in again ([signedIn]) is the only way back.
 *
 * The app never uses refresh tokens: sign-in ends in a long-lived token (see HaSignIn.kt), so
 * there is nothing to refresh and a 401 always means "sign in again".
 */
data class HaRefusal(val atMillis: Long, val code: Int, val endpoint: String, val source: String) {
    /** One line of the local refusal log. */
    fun logLine(): String = "${formatTime(atMillis)}  $code  $endpoint  ($source)"

    companion object {
        fun formatTime(millis: Long): String =
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(millis))
    }
}

/** Home Assistant refused the token; the request was not (or will not be) repeated. */
class HaAuthRefusedException(message: String) : java.io.IOException(message)

/** There is no token to send, so nothing was sent. */
class HaNotSignedInException(message: String) : java.io.IOException(message)

/** Whether an exception means "stop, the token is the problem" rather than "try later". */
fun Throwable.isHaAuthStop(): Boolean {
    var e: Throwable? = this
    var depth = 0
    while (e != null && depth < 6) {
        if (e is HaAuthRefusedException || e is HaNotSignedInException) return true
        if (e is retrofit2.HttpException && (e.code() == 401 || e.code() == 403)) return true
        e = e.cause
        depth++
    }
    return false
}

/** Where the token and the refusal record are kept. SharedPreferences on a device. */
interface HaTokenStore {
    fun savedToken(): String?
    fun saveToken(token: String)
    fun clearToken()
    fun refusedHashes(): Set<String>
    fun setRefusedHashes(hashes: Set<String>)
    fun refusalLog(): List<String>
    fun setRefusalLog(lines: List<String>)
}

class InMemoryHaTokenStore(token: String? = null) : HaTokenStore {
    @Volatile private var token: String? = token
    @Volatile private var hashes: Set<String> = emptySet()
    @Volatile private var log: List<String> = emptyList()
    override fun savedToken() = token
    override fun saveToken(token: String) { this.token = token }
    override fun clearToken() { token = null }
    override fun refusedHashes() = hashes
    override fun setRefusedHashes(hashes: Set<String>) { this.hashes = hashes }
    override fun refusalLog() = log
    override fun setRefusalLog(lines: List<String>) { log = lines }
}

/**
 * The rules above, with no Android in them, so they are unit tested. [buildToken] is only for
 * tests: on a device the gate is given none, so the sign-in screen's token is the only one.
 */
class HaAuthGate(
    private val store: HaTokenStore,
    private val buildToken: () -> String = { "" },
    private val clock: () -> Long = System::currentTimeMillis,
    private val refusalState: MutableStateFlow<HaRefusal?> = MutableStateFlow(null)
) {
    private val lock = Any()
    private val probe = java.util.concurrent.Semaphore(1)
    @Volatile private var confirmedHash: String? = null

    /** Whether Home Assistant has accepted [token] since this app started (or since it was signed in). */
    fun isConfirmed(token: String): Boolean = token.isNotEmpty() && confirmedHash == tokenHash(token)

    /** Home Assistant answered a request sent with [token] with something other than a refusal. */
    fun confirm(token: String) {
        if (token.isNotEmpty() && refusalState.value == null) confirmedHash = tokenHash(token)
    }

    /** The one request allowed out with a token not yet accepted. Waits up to [timeoutMs]. */
    fun acquireProbe(timeoutMs: Long): Boolean =
        probe.tryAcquire(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)

    fun tryAcquireProbe(): Boolean = probe.tryAcquire()

    fun releaseProbe() {
        // Never more than one permit, even if a socket from before a new sign-in lets go late.
        synchronized(probe) { if (probe.availablePermits() == 0) probe.release() }
    }

    /** Set from the first refusal until the next sign-in. */
    val refusal: StateFlow<HaRefusal?> = refusalState.asStateFlow()

    /** The token to send right now, or "" when there is none or it has been refused. */
    fun currentToken(): String {
        // The sign-in screen's token first: a new sign-in replaces whatever was used before,
        // including a token built in from `.env` (development builds only).
        val refused = store.refusedHashes()
        val saved = store.savedToken()?.trim().orEmpty()
        if (saved.isNotEmpty() && tokenHash(saved) !in refused) return saved
        val build = buildToken().trim()
        if (build.isNotEmpty() && build != PLACEHOLDER_HA_TOKEN && tokenHash(build) !in refused) return build
        return ""
    }

    /** Whether anything may be sent to Home Assistant at all. */
    fun canSend(): Boolean = refusalState.value == null && currentToken().isNotEmpty()

    /**
     * Home Assistant answered [code] (401 or 403) to [endpoint], sent with [tokenUsed]. Returns
     * true when this refusal stopped the app, false when it was already stopped or the token has
     * since been replaced by a new sign-in (that refusal is still logged).
     */
    fun reportRefused(code: Int, endpoint: String, source: String, tokenUsed: String): Boolean {
        val entry = HaRefusal(clock(), code, endpoint, source)
        synchronized(lock) {
            appendLog(entry)
            val used = tokenUsed.trim()
            // A request that was already on its way with the old token, answered after a new
            // sign-in: the new token has not been refused.
            if (used.isNotEmpty() && used != currentToken() && refusalState.value == null) return false
            if (refusalState.value != null) return false
            if (used.isNotEmpty()) {
                store.setRefusedHashes((store.refusedHashes() + tokenHash(used)).toList().takeLast(MAX_REFUSED).toSet())
                if (store.savedToken()?.trim() == used) store.clearToken()
            }
            confirmedHash = null
            refusalState.value = entry
        }
        safeLog { Log.w(TAG, "Home Assistant refused this device's token: ${entry.logLine()}. Stopped all requests.") }
        return true
    }

    /** A new token from the sign-in screen. Clears the stop; the old token stays refused. */
    fun signedIn(token: String) {
        val clean = token.trim()
        synchronized(lock) {
            store.saveToken(clean)
            store.setRefusedHashes(store.refusedHashes() - tokenHash(clean))
            confirmedHash = null
            refusalState.value = null
        }
    }

    /** Clear sessions: forget the token without counting it as refused. */
    fun signOut() {
        synchronized(lock) { store.clearToken() }
    }

    /** The local refusal log, newest last. */
    fun refusalLog(): List<String> = store.refusalLog()

    private fun appendLog(entry: HaRefusal) {
        store.setRefusalLog((store.refusalLog() + entry.logLine()).takeLast(MAX_LOG))
    }

    companion object {
        const val TAG = "HaAuth"
        const val MAX_LOG = 50
        private const val MAX_REFUSED = 20

        /** Enough of a SHA-256 to recognise a token again without keeping the token. */
        fun tokenHash(token: String): String =
            MessageDigest.getInstance("SHA-256").digest(token.trim().toByteArray())
                .joinToString("") { "%02x".format(it) }.take(24)
    }
}

/** android.util.Log is not there in plain unit tests. */
internal inline fun safeLog(block: () -> Unit) {
    try { block() } catch (e: Throwable) { /* no logger */ }
}

/**
 * The app's one [HaAuthGate], on the app's SharedPreferences ("hvac_settings": `ha_token`,
 * `logged_in`, `ha_refused_tokens`, `ha_refusal_log`). Everything that talks to Home Assistant
 * (the ViewModel, the background service, Android Auto, the WebSocket, the REST client) goes
 * through here.
 */
object HaSession {
    const val KEY_TOKEN = "ha_token"
    const val KEY_LOGGED_IN = "logged_in"
    const val KEY_REFUSED = "ha_refused_tokens"
    const val KEY_REFUSAL_LOG = "ha_refusal_log"
    /** Set with every token the sign-in screen stores from this version on. */
    const val KEY_TOKEN_SOURCE = "ha_token_source"
    const val TOKEN_SOURCE_SIGN_IN = "sign_in"
    /**
     * Set once the check for a token saved by an older version has run. From then on nothing at
     * start-up ever forgets a saved token, so app updates keep the sign-in.
     */
    const val KEY_OLD_TOKEN_CHECK_DONE = "ha_old_token_check_done"

    /**
     * True when this start found a token saved by an older version and forgot it (2026-12-06).
     * The sign-in screen says why it is showing.
     */
    @Volatile var oldTokenCleared = false
        private set

    private val refusalState = MutableStateFlow<HaRefusal?>(null)

    @Volatile private var gate: HaAuthGate = HaAuthGate(InMemoryHaTokenStore(), refusalState = refusalState)
    @Volatile private var onDevice = false

    /** Stays the same object for the life of the process, whichever gate is installed. */
    val refusal: StateFlow<HaRefusal?> = refusalState.asStateFlow()

    fun init(context: Context) {
        if (onDevice) return
        synchronized(this) {
            if (onDevice) return
            val prefs = context.applicationContext.getSharedPreferences(HomeNetwork.PREFS, Context.MODE_PRIVATE)
            // The only token the app sends is one Home Assistant made when this device signed in
            // with a username and password (the owner's rule, 2026-12-06). A token saved by an
            // older version (pasted in, or from before) is forgotten once, here, and the device
            // signs in again. No token built in from `.env` is used either.
            //
            // This runs once per install, ever: the first start of the first version that has it.
            // Later updates keep the token they find (the owner's ask, 2026-12-06: "future updates
            // retain the login credentials"). The only things that forget it after that are
            // Clear sessions and Home Assistant refusing it.
            if (!prefs.getBoolean(KEY_OLD_TOKEN_CHECK_DONE, false)) {
                val edit = prefs.edit().putBoolean(KEY_OLD_TOKEN_CHECK_DONE, true)
                if (!prefs.getString(KEY_TOKEN, null).isNullOrBlank() &&
                    prefs.getString(KEY_TOKEN_SOURCE, null) != TOKEN_SOURCE_SIGN_IN
                ) {
                    edit.remove(KEY_TOKEN).putBoolean(KEY_LOGGED_IN, false)
                    oldTokenCleared = true
                    safeLog { Log.w(HaAuthGate.TAG, "Forgot a token saved by an older version; sign in again") }
                }
                edit.commit()
            }
            gate = HaAuthGate(PrefsStore(prefs), refusalState = refusalState)
            onDevice = true
        }
    }

    /** For tests: as if the app process had just started (an app update restarts it). */
    internal fun resetForTests() {
        synchronized(this) {
            onDevice = false
            oldTokenCleared = false
            refusalState.value = null
            gate = HaAuthGate(InMemoryHaTokenStore(), refusalState = refusalState)
        }
    }

    /** For tests: a gate on a store of the test's own. */
    fun install(store: HaTokenStore, buildToken: () -> String = { "" }) {
        synchronized(this) {
            refusalState.value = null
            gate = HaAuthGate(store, buildToken, refusalState = refusalState)
            onDevice = false
        }
    }

    fun currentToken(): String = gate.currentToken()
    fun canSend(): Boolean = gate.canSend()
    fun isRefused(): Boolean = refusalState.value != null
    fun reportRefused(code: Int, endpoint: String, source: String, tokenUsed: String): Boolean =
        gate.reportRefused(code, endpoint, source, tokenUsed)
    fun signedIn(token: String) = gate.signedIn(token)
    fun signOut() = gate.signOut()
    fun refusalLog(): List<String> = gate.refusalLog()
    fun isConfirmed(token: String): Boolean = gate.isConfirmed(token)
    fun confirm(token: String) = gate.confirm(token)
    fun acquireProbe(timeoutMs: Long): Boolean = gate.acquireProbe(timeoutMs)
    fun tryAcquireProbe(): Boolean = gate.tryAcquireProbe()
    fun releaseProbe() = gate.releaseProbe()

    private class PrefsStore(private val prefs: android.content.SharedPreferences) : HaTokenStore {
        override fun savedToken(): String? = prefs.getString(KEY_TOKEN, null)
        override fun saveToken(token: String) {
            prefs.edit().putString(KEY_TOKEN, token).putString(KEY_TOKEN_SOURCE, TOKEN_SOURCE_SIGN_IN)
                .putBoolean(KEY_LOGGED_IN, true).commit()
        }
        override fun clearToken() {
            prefs.edit().remove(KEY_TOKEN).remove(KEY_TOKEN_SOURCE).putBoolean(KEY_LOGGED_IN, false).commit()
        }
        override fun refusedHashes(): Set<String> = prefs.getStringSet(KEY_REFUSED, null)?.toSet().orEmpty()
        override fun setRefusedHashes(hashes: Set<String>) {
            prefs.edit().putStringSet(KEY_REFUSED, HashSet(hashes)).commit()
        }
        override fun refusalLog(): List<String> =
            prefs.getString(KEY_REFUSAL_LOG, null).orEmpty().lines().filter { it.isNotBlank() }
        override fun setRefusalLog(lines: List<String>) {
            prefs.edit().putString(KEY_REFUSAL_LOG, lines.joinToString("\n")).commit()
        }
    }
}

/**
 * How long to wait before the next try after a connection error, a timeout or a 5xx (Home
 * Assistant restarting, the tunnel down): 2 s, 5 s, 15 s, 30 s, then every 60 s. None of these
 * is a refused token, so none of them stops anything; they just stop the app from hammering.
 */
class HaBackoff(private val stepsMs: LongArray = DEFAULT_STEPS_MS) {
    private var failures = 0

    /** The wait after one more failure. */
    @Synchronized
    fun next(): Long {
        val d = stepsMs[failures.coerceAtMost(stepsMs.size - 1)]
        failures++
        return d
    }

    @Synchronized
    fun reset() { failures = 0 }

    @get:Synchronized
    val failureCount: Int get() = failures

    companion object {
        val DEFAULT_STEPS_MS = longArrayOf(2_000L, 5_000L, 15_000L, 30_000L, 60_000L)
    }
}
