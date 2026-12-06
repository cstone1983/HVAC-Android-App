package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.api.HaSession
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * An app update keeps the app's data (the same "hvac_settings" file) and restarts its process.
 * These start HaSession again on the same file, the way the updated app does, and check what the
 * sign-in looks like afterwards.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class HaSignInKeptOnUpdateTest {

    private lateinit var context: Context
    private val prefs get() = context.getSharedPreferences("hvac_settings", Context.MODE_PRIVATE)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        prefs.edit().clear().commit()
        HaSession.resetForTests()
    }

    @After
    fun tearDown() {
        prefs.edit().clear().commit()
        HaSession.resetForTests()
    }

    /** What an update does to this app: same data, new process. */
    private fun update() {
        HaSession.resetForTests()
        HaSession.init(context)
    }

    @Test
    fun `a sign-in survives app updates`() {
        HaSession.init(context)
        HaSession.signedIn("token-from-sign-in")
        prefs.edit().putString("ha_url", "https://ha.stoneyshome.com/").putString("backup_ha_url", "http://10.10.11.103:8123/").commit()

        repeat(3) {
            update()
            assertEquals("token-from-sign-in", HaSession.currentToken())
            assertTrue(HaSession.canSend())
            assertFalse(HaSession.oldTokenCleared)
        }
        assertEquals("https://ha.stoneyshome.com/", prefs.getString("ha_url", null))
        assertEquals("http://10.10.11.103:8123/", prefs.getString("backup_ha_url", null))
    }

    @Test
    fun `a token from before this version is forgotten once, and later updates forget nothing`() {
        // Saved by an older version: no marker.
        prefs.edit().putString("ha_token", "old-token").putBoolean("logged_in", true).commit()
        update()
        assertEquals("", HaSession.currentToken())
        assertTrue(HaSession.oldTokenCleared)

        HaSession.signedIn("new-token")
        // Even a token with no marker (nothing writes one now) is kept from here on.
        prefs.edit().remove(HaSession.KEY_TOKEN_SOURCE).commit()
        repeat(2) {
            update()
            assertEquals("new-token", HaSession.currentToken())
            assertFalse(HaSession.oldTokenCleared)
        }
    }

    @Test
    fun `a device signed in on the first version with the check keeps its sign-in`() {
        HaSession.init(context)
        HaSession.signedIn("token-from-sign-in")
        // The check had not been recorded yet on that version.
        prefs.edit().remove(HaSession.KEY_OLD_TOKEN_CHECK_DONE).commit()
        update()
        assertEquals("token-from-sign-in", HaSession.currentToken())
        assertFalse(HaSession.oldTokenCleared)
    }

    @Test
    fun `a refused token stays refused after an update`() {
        HaSession.init(context)
        HaSession.signedIn("token-from-sign-in")
        HaSession.reportRefused(401, "GET /api/states", "rest", "token-from-sign-in")
        update()
        assertFalse(HaSession.canSend())
        assertEquals(1, HaSession.refusalLog().size)
    }
}
