package com.example.api

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

/** What one read of the states came to. */
enum class PollResult {
    /** Home Assistant answered. */
    OK,
    /** A connection error, a timeout or a 5xx: try again later, after a back-off. */
    FAILED,
    /** Home Assistant refused the token, or there is none: stop until the next sign-in. */
    STOPPED,
    /** Not sent: a read was already on its way, or the back-off has not run out yet. */
    SKIPPED
}

/**
 * The REST fallback poll of `/api/states`, while the WebSocket is down (2026-12-06).
 *
 * What it replaced: a `while (true)` loop in the ViewModel that ran whether or not the device had
 * a token, sent three tries 2 seconds apart on every failure (then three more at the other
 * address), and never stopped on a 401. Screen resume and the refresh buttons called the same
 * fetch on top of it, so two or three reads could be in flight at once. Home Assistant counted
 * each refused one as a failed login and banned the house's address twice in one afternoon.
 *
 * The rules now:
 * - One loop per app process. Starting a second poller (a second activity, a recreated
 *   ViewModel) stops the first, and starting one that runs already does nothing.
 * - One read at a time. A read asked for while another is on its way is skipped, not queued.
 * - No token or a refused one ([canSend] false, or a read that comes back [PollResult.STOPPED])
 *   ends the loop. Only [start] after a new sign-in begins it again.
 * - A connection error, a timeout or a 5xx is not a refusal: the next read waits 2 s, 5 s, 15 s,
 *   30 s, then 60 s ([HaBackoff]), and a success resets that.
 * - Otherwise every [offlineIntervalMs] while the WebSocket is down, and only a check every
 *   [liveIntervalMs] while it is up (the socket carries every change then).
 */
class StatePoller(
    private val scope: CoroutineScope,
    private val fetch: suspend () -> PollResult,
    private val isLive: () -> Boolean,
    private val canSend: () -> Boolean = HaSession::canSend,
    private val now: () -> Long = System::currentTimeMillis,
    private val liveIntervalMs: Long = 30_000L,
    private val offlineIntervalMs: Long = 8_000L,
    private val backoff: HaBackoff = HaBackoff()
) {
    private val inFlight = Mutex()
    @Volatile private var job: Job? = null
    @Volatile private var notBefore = 0L

    val isRunning: Boolean get() = job?.isActive == true

    /** Starts the loop, first read straight away (or when the back-off allows). Idempotent. */
    fun start() {
        synchronized(lock) {
            val previous = active
            if (previous != null && previous !== this) previous.stopLocked()
            active = this
            if (job?.isActive == true) return
            if (!canSend()) return
            job = scope.launch { loop() }
        }
    }

    /** Stops the loop. A read already on its way finishes, but nothing new is sent. */
    fun stop() {
        synchronized(lock) { stopLocked() }
    }

    private fun stopLocked() {
        job?.cancel()
        job = null
        if (active === this) active = null
    }

    /**
     * One read now, for a screen resume or a refresh button ([userAsked]). Skipped when one is
     * already on its way. A read the app asks for on its own also waits out the back-off; one the
     * user asked for does not, but it is still only one.
     */
    suspend fun fetchNow(userAsked: Boolean = false): PollResult = runOnce(userAsked)

    private suspend fun runOnce(userAsked: Boolean): PollResult {
        if (!canSend()) return PollResult.STOPPED
        if (!userAsked && now() < notBefore) return PollResult.SKIPPED
        if (!inFlight.tryLock()) return PollResult.SKIPPED
        try {
            val result = try { fetch() } catch (e: Throwable) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (e.isHaAuthStop()) PollResult.STOPPED else PollResult.FAILED
            }
            when (result) {
                PollResult.OK -> { backoff.reset(); notBefore = 0L }
                PollResult.FAILED -> notBefore = now() + backoff.next()
                else -> {}
            }
            return result
        } finally {
            inFlight.unlock()
        }
    }

    private suspend fun loop() {
        var first = true
        while (true) {
            if (!canSend()) break
            val result = if (first || !isLive()) runOnce(userAsked = false) else PollResult.SKIPPED
            first = false
            if (result == PollResult.STOPPED || !canSend()) break
            val untilAllowed = (notBefore - now()).coerceAtLeast(0L)
            val wait = when {
                result == PollResult.FAILED -> untilAllowed
                untilAllowed > 0 -> untilAllowed
                isLive() -> liveIntervalMs
                else -> offlineIntervalMs
            }
            delay(wait.coerceAtLeast(MIN_WAIT_MS))
        }
        synchronized(lock) {
            if (active === this) active = null
            job = null
        }
    }

    companion object {
        private val lock = Any()
        private const val MIN_WAIT_MS = 500L

        @Volatile private var active: StatePoller? = null

        /** Whether some poller in this process is running (the background service then skips its own). */
        fun anyRunning(): Boolean = active?.isRunning == true

        private val polled = MutableSharedFlow<Map<String, EntityState>>(extraBufferCapacity = 1)

        /** Every successful poll's states, for the background service's alarm watch. */
        val polledStates: SharedFlow<Map<String, EntityState>> = polled.asSharedFlow()

        fun publish(states: Map<String, EntityState>) {
            polled.tryEmit(states)
        }
    }
}
