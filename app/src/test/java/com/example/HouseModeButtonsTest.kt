package com.example

import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.model.AutopilotConfig
import com.example.ui.HouseModeButtons
import com.example.ui.theme.MyApplicationTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The house mode picker with and without Autopilot's switch, and what its buttons ask for. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w1007dp-h601dp-land-tvdpi", sdk = [36])
class HouseModeButtonsTest {

    @get:Rule val compose = createComposeRule()

    private val picked = mutableListOf<String>()
    private var mode by mutableStateOf("heat")
    private var on by mutableStateOf<Boolean?>(null)
    private var starting by mutableStateOf(false)
    private var config by mutableStateOf<AutopilotConfig?>(AutopilotConfig())

    private val autopilot = "main_hvac_mode_btn_autopilot"

    private fun show() = compose.setContent {
        MyApplicationTheme {
            HouseModeButtons(
                houseMode = mode,
                autopilot = config,
                autopilotOn = on,
                autopilotStarting = starting,
                titleFontSize = 10.sp,
                onMode = { picked += it },
                onAutopilot = { picked += "autopilot" },
                // The narrowest it gets on a wall tablet.
                modifier = Modifier.width(340.dp)
            )
        }
    }

    @Test
    fun `without the switch Autopilot is listed and a tap goes straight to the notice`() {
        show()
        compose.onNodeWithText("AUTOPILOT").assertIsDisplayed()
        compose.onNodeWithTag("autopilot_status").assertDoesNotExist()
        compose.onNodeWithTag(autopilot).performClick()
        // Nothing to turn on, so no "Turn on" question.
        compose.onNodeWithText("Turn on").assertDoesNotExist()
        assertEquals(listOf("autopilot"), picked)
    }

    @Test
    fun `without the switch the other modes work as before`() {
        show()
        for (m in listOf("heat", "cool", "dry")) compose.onNodeWithTag("main_hvac_mode_btn_$m").performClick()
        compose.onNodeWithTag("main_hvac_mode_btn_off").performClick()
        compose.onNodeWithText("Turn off").performClick()
        assertEquals(listOf("heat", "cool", "dry", "off"), picked)
    }

    @Test
    fun `only a layout without Autopilot leaves the button out`() {
        config = null
        show()
        compose.onNodeWithTag(autopilot).assertDoesNotExist()
    }

    @Test
    fun `picking Autopilot asks first`() {
        on = false
        show()
        compose.onNodeWithText("AUTOPILOT").assertIsDisplayed()
        compose.onNodeWithTag("autopilot_status").assertDoesNotExist()
        compose.onNodeWithTag(autopilot).performClick()
        assertEquals(emptyList<String>(), picked)
        compose.onNodeWithText("Turn on").performClick()
        assertEquals(listOf("autopilot"), picked)
    }

    @Test
    fun `on, it says heating or cooling and Heat still takes over`() {
        on = true
        show()
        compose.onNodeWithTag("autopilot_status").assertTextEquals("AUTOPILOT · HEATING")
        // Already in charge: nothing to ask.
        compose.onNodeWithTag(autopilot).performClick()
        compose.onNodeWithText("Turn on").assertDoesNotExist()
        // Heat is already the house mode; the tap still has to go out, to turn Autopilot off.
        compose.onNodeWithTag("main_hvac_mode_btn_heat").performClick()
        assertEquals(listOf("heat"), picked)

        mode = "cool"
        compose.waitForIdle()
        compose.onNodeWithTag("autopilot_status").assertTextEquals("AUTOPILOT · COOLING")
        // The mode changing in Home Assistant is not a pick.
        assertEquals(listOf("heat"), picked)
    }

    @Test
    fun `Off can be picked while Autopilot is on and the mode is off`() {
        on = true
        mode = "off"
        show()
        compose.onNodeWithTag("main_hvac_mode_btn_off").performClick()
        compose.onNodeWithText("Turn off").performClick()
        assertEquals(listOf("off"), picked)
    }

    @Test
    fun `while it starts the button waits`() {
        on = false
        starting = true
        show()
        compose.onNodeWithTag("autopilot_status").assertTextEquals("AUTOPILOT STARTING")
        compose.onNodeWithTag(autopilot).performClick()
        compose.onNodeWithText("Turn on").assertDoesNotExist()
    }
}
