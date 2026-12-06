package com.example

import com.example.api.HaAuthRefusedException
import com.example.api.HaNotSignedInException
import com.example.api.HaSession
import com.example.api.HomeAssistantClient
import com.example.api.HomeNetwork
import com.example.api.InMemoryHaTokenStore
import com.example.api.isHaAuthStop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * The app's REST client against a fake Home Assistant (MockWebServer): what reaches the server
 * when the token is refused, missing, or Home Assistant is restarting.
 */
class HaRestRefusalTest {

    private lateinit var server: MockWebServer
    private lateinit var store: InMemoryHaTokenStore

    private fun signedInWith(token: String?) {
        store = InMemoryHaTokenStore(token)
        HaSession.install(store)
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        HomeNetwork.homeWifiForTests = true // the fake server is on localhost
        HomeAssistantClient.initialize(server.url("/").toString())
    }

    @After
    fun tearDown() {
        server.shutdown()
        HomeNetwork.homeWifiForTests = null
    }

    private fun states(): Throwable? = try {
        runBlocking { HomeAssistantClient.service.getStates() }
        null
    } catch (e: Throwable) {
        e
    }

    @Test
    fun `a revoked token is one request, then nothing until a new sign-in`() {
        signedInWith("revoked-token")
        repeat(5) { server.enqueue(MockResponse().setResponseCode(401)) }

        repeat(5) { assertTrue(states() is HaAuthRefusedException) }

        assertEquals(1, server.requestCount)
        assertEquals("Bearer revoked-token", server.takeRequest().getHeader("Authorization"))
        assertTrue(HaSession.isRefused())
        assertFalse(HaSession.canSend())
        assertNull(store.savedToken())
        assertEquals(1, HaSession.refusalLog().size)
        assertTrue(HaSession.refusalLog()[0].contains("401  GET /api/states  (rest)"))
    }

    @Test
    fun `a 403 (a banned address) stops everything the same way`() {
        signedInWith("some-token")
        repeat(3) { server.enqueue(MockResponse().setResponseCode(403)) }
        repeat(3) { assertTrue(states()!!.isHaAuthStop()) }
        assertEquals(1, server.requestCount)
        assertTrue(HaSession.isRefused())
    }

    @Test
    fun `with no token nothing is sent at all`() {
        signedInWith(null)
        server.enqueue(MockResponse().setBody("[]"))
        assertTrue(states() is HaNotSignedInException)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `a revoked token at start-up is one request even when five ask at once`() {
        signedInWith("revoked-token")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) =
                MockResponse().setResponseCode(401).setHeadersDelay(300, TimeUnit.MILLISECONDS)
        }
        val results = runBlocking {
            (1..5).map { async(Dispatchers.IO) { runCatching { HomeAssistantClient.service.getStates() } } }.awaitAll()
        }
        assertTrue(results.all { it.exceptionOrNull()?.isHaAuthStop() == true })
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `once accepted, the token is sent and reads run side by side`() {
        signedInWith("good-token")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody("[]")
        }
        assertNull(states())
        val results = runBlocking {
            (1..3).map { async(Dispatchers.IO) { runCatching { HomeAssistantClient.service.getStates() } } }.awaitAll()
        }
        assertTrue(results.all { it.isSuccess })
        assertEquals(4, server.requestCount)
        assertEquals("Bearer good-token", server.takeRequest().getHeader("Authorization"))
        assertTrue(HaSession.canSend())
    }

    @Test
    fun `Home Assistant restarting (503) is not a refusal`() {
        signedInWith("good-token")
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(502))
        server.enqueue(MockResponse().setBody("[]"))
        val first = states()
        assertTrue(first is retrofit2.HttpException)
        assertFalse(first!!.isHaAuthStop())
        assertFalse(states()!!.isHaAuthStop())
        assertNull(states())
        assertEquals(3, server.requestCount)
        assertTrue(HaSession.canSend())
        assertFalse(HaSession.isRefused())
    }

    @Test
    fun `a dropped connection or a timeout is not a refusal`() {
        signedInWith("good-token")
        repeat(4) { server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)) }
        val e = states()
        assertTrue(e is java.io.IOException)
        assertFalse(e!!.isHaAuthStop())
        assertTrue(HaSession.canSend())
    }

    @Test
    fun `a pasted token that is wrong is one request and stops nothing`() {
        signedInWith(null)
        server.enqueue(MockResponse().setResponseCode(401))
        try {
            runBlocking { HomeAssistantClient.probeStates(server.url("/").toString(), "wrong-token") }
            fail("expected a 401")
        } catch (e: retrofit2.HttpException) {
            assertEquals(401, e.code())
        }
        assertEquals(1, server.requestCount)
        assertFalse(HaSession.isRefused())
    }

    @Test
    fun `signing in again after a refusal sends the new token`() {
        signedInWith("revoked-token")
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setBody("[]"))
        states()
        HaSession.signedIn("new-token")
        assertNull(states())
        server.takeRequest()
        assertEquals("Bearer new-token", server.takeRequest().getHeader("Authorization"))
    }
}
