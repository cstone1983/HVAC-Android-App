package com.example

import androidx.test.core.app.ApplicationProvider
import com.example.api.HaSession
import com.example.api.HomeAssistantWebSocketManager
import com.example.api.HomeNetwork
import com.example.api.InMemoryHaTokenStore
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The WebSocket against a fake Home Assistant: a refused token, and Home Assistant restarting. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class HaWebSocketRefusalTest {

    private lateinit var server: MockWebServer
    private lateinit var ws: HomeAssistantWebSocketManager

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        HomeNetwork.homeWifiForTests = true
        ws = HomeAssistantWebSocketManager.getInstance(ApplicationProvider.getApplicationContext())
    }

    @After
    fun tearDown() {
        ws.disconnect()
        // The fake server's side of a closed socket can outlive the test by a moment.
        try { server.shutdown() } catch (e: java.io.IOException) { }
        HomeNetwork.homeWifiForTests = null
    }

    private fun waitFor(ms: Long, done: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!done() && System.currentTimeMillis() < end) Thread.sleep(50)
    }

    @Test
    fun `a refused token is one login attempt and no reconnect`() {
        HaSession.install(InMemoryHaTokenStore("revoked-token"))
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send("""{"type":"auth_required","ha_version":"2026.12.0"}""")
                }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (text.contains("\"auth\"")) webSocket.send("""{"type":"auth_invalid","message":"Invalid access token or password"}""")
                }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }
            })
        }

        ws.connectWithFailover(server.url("/").toString(), "")
        waitFor(5_000) { HaSession.isRefused() }
        assertTrue(HaSession.isRefused())
        Thread.sleep(4_000)
        assertEquals(1, server.requestCount)

        // Anything that asks for a connection afterwards (resume, the service, Android Auto) gets none.
        ws.connectWithFailover(server.url("/").toString(), "")
        ws.triggerImmediateReconnect()
        Thread.sleep(1_500)
        assertEquals(1, server.requestCount)
        assertTrue(HaSession.refusalLog().last().contains("websocket"))
    }

    @Test
    fun `Home Assistant restarting is retried slowly and is not a refusal`() {
        HaSession.install(InMemoryHaTokenStore("good-token"))
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(503)
        }
        ws.connectWithFailover(server.url("/").toString(), "")
        Thread.sleep(6_500)
        // First try, then one after 2 s (plus up to 1 s); the next would be 5 s after that.
        // The old schedule (1 s doubling to 10 s) made four or five in the same time.
        assertTrue("attempts: ${server.requestCount}", server.requestCount in 1..2)
        assertFalse(HaSession.isRefused())
        assertTrue(HaSession.canSend())
    }

    @Test
    fun `no token means no connection`() {
        HaSession.install(InMemoryHaTokenStore(null))
        ws.connectWithFailover(server.url("/").toString(), "")
        Thread.sleep(1_000)
        assertEquals(0, server.requestCount)
    }
}
