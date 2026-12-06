package com.example

import com.example.api.HaAuthGate
import com.example.api.HaBackoff
import com.example.api.InMemoryHaTokenStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The token rules every request goes through (HaSession), without Android. */
class HaAuthGateTest {

    private var clock = 1_765_000_000_000L
    private fun gate(store: InMemoryHaTokenStore, build: String = "") = HaAuthGate(store, { build }, { clock })

    @Test
    fun `no token means nothing may be sent`() {
        val g = gate(InMemoryHaTokenStore())
        assertEquals("", g.currentToken())
        assertFalse(g.canSend())
    }

    @Test
    fun `the token from the sign-in screen is the one sent`() {
        val g = gate(InMemoryHaTokenStore("signed-in-token"))
        assertEquals("signed-in-token", g.currentToken())
        assertTrue(g.canSend())
    }

    @Test
    fun `a sign-in replaces a token built in from env`() {
        val store = InMemoryHaTokenStore()
        val g = gate(store, build = "old-built-in-token")
        g.signedIn("new-token")
        assertEquals("new-token", g.currentToken())
    }

    @Test
    fun `one refusal stops everything, drops the token and logs it`() {
        val store = InMemoryHaTokenStore("bad-token")
        val g = gate(store)
        assertTrue(g.reportRefused(401, "GET /api/states", "rest", "bad-token"))
        assertFalse(g.canSend())
        assertEquals("", g.currentToken())
        assertNull(store.savedToken())
        assertNotNull(g.refusal.value)
        assertEquals(1, g.refusalLog().size)
        assertTrue(g.refusalLog()[0].contains("401  GET /api/states  (rest)"))
    }

    @Test
    fun `a second refusal does not stop again but is still logged`() {
        val g = gate(InMemoryHaTokenStore("bad-token"))
        assertTrue(g.reportRefused(401, "GET /api/states", "rest", "bad-token"))
        assertFalse(g.reportRefused(401, "/api/websocket (auth)", "websocket", "bad-token"))
        assertEquals(2, g.refusalLog().size)
    }

    @Test
    fun `a refused built-in token is never sent again`() {
        val store = InMemoryHaTokenStore()
        val g = gate(store, build = "built-in-token")
        assertEquals("built-in-token", g.currentToken())
        g.reportRefused(401, "GET /api/states", "rest", "built-in-token")
        // Even after a restart (a new gate on the same store).
        val again = gate(store, build = "built-in-token")
        assertEquals("", again.currentToken())
        assertFalse(again.canSend())
    }

    @Test
    fun `an answer to the old token after a new sign-in does not stop the new one`() {
        val store = InMemoryHaTokenStore("old-token")
        val g = gate(store)
        g.signedIn("new-token")
        assertFalse(g.reportRefused(401, "GET /api/states", "rest", "old-token"))
        assertTrue(g.canSend())
        assertEquals("new-token", g.currentToken())
    }

    @Test
    fun `signing in again lifts the stop`() {
        val store = InMemoryHaTokenStore("bad-token")
        val g = gate(store)
        g.reportRefused(403, "GET /api/states", "rest", "bad-token")
        g.signedIn("good-token")
        assertTrue(g.canSend())
        assertNull(g.refusal.value)
        assertEquals("good-token", g.currentToken())
    }

    @Test
    fun `the log keeps the newest fifty`() {
        val g = gate(InMemoryHaTokenStore("t"))
        repeat(60) { g.reportRefused(401, "GET /api/states/$it", "rest", "t") }
        assertEquals(HaAuthGate.MAX_LOG, g.refusalLog().size)
        assertTrue(g.refusalLog().last().contains("/api/states/59"))
    }

    @Test
    fun `only one request may carry a token not yet accepted`() {
        val g = gate(InMemoryHaTokenStore("t"))
        assertFalse(g.isConfirmed("t"))
        assertTrue(g.tryAcquireProbe())
        assertFalse(g.tryAcquireProbe())
        g.confirm("t")
        g.releaseProbe()
        g.releaseProbe() // a late second release never makes room for two
        assertTrue(g.isConfirmed("t"))
        assertTrue(g.tryAcquireProbe())
        assertFalse(g.tryAcquireProbe())
    }

    @Test
    fun `backoff goes 2, 5, 15, 30, then every 60 seconds, and resets`() {
        val b = HaBackoff()
        assertEquals(listOf(2_000L, 5_000L, 15_000L, 30_000L, 60_000L, 60_000L, 60_000L), List(7) { b.next() })
        b.reset()
        assertEquals(2_000L, b.next())
    }
}
