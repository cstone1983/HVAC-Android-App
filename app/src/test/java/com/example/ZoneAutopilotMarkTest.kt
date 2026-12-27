package com.example

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.example.model.AutopilotConfig
import com.example.model.ClimateZone
import com.example.model.Presets
import com.example.ui.CommandZoneCard
import com.example.ui.autopilotMark
import com.example.ui.theme.MyApplicationTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The mark on a zone's card while Autopilot controls it, and that the card itself stays as it was. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w1007dp-h601dp-land-tvdpi", sdk = [36])
class ZoneAutopilotMarkTest {

    @get:Rule val compose = createComposeRule()

    private var on by mutableStateOf<Boolean?>(true)
    private var zone by mutableStateOf(
        ClimateZone(
            key = "anthony", name = "Anthony", climateEntityId = "climate.hp_anthony",
            autoEntityId = "a", overrideEntityId = "o", tiltEntityId = "t", fanEntityId = "f",
            presetsHeat = Presets("a", "b", "c"), presetsCool = Presets("a", "b", "c"),
            currentHvacMode = "heat", currentTemp = 66.0, targetTemp = 66.0, headTemp = 66.0, autoOn = true
        )
    )
    private var clicks = 0

    private val marked = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Autopilot controls this zone")
    private val unmarked = SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)

    private fun show() = compose.setContent {
        MyApplicationTheme {
            CommandZoneCard(
                zone = zone,
                autopilot = autopilotMark(zone, on, AutopilotConfig()),
                onClick = { clicks++ },
                modifier = Modifier.size(230.dp, 130.dp)
            )
        }
    }

    private fun card() = compose.onNodeWithTag("cc_zone_anthony")

    @Test
    fun `marked while Autopilot controls it, and still opens on a tap`() {
        show()
        card().assert(marked)
        compose.onNodeWithText("Anthony").assertIsDisplayed()
        compose.onNodeWithText("SET 66°").assertIsDisplayed()
        card().performClick()
        assertEquals(1, clicks)
    }

    @Test
    fun `an override keeps the mark and its own shield`() {
        zone = zone.copy(overrideOn = true)
        show()
        card().assert(marked)
        compose.onNodeWithContentDescription("Override active", useUnmergedTree = true).assertIsDisplayed()

        on = false
        compose.waitForIdle()
        card().assert(unmarked)
        compose.onNodeWithContentDescription("Override active", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun `HOLD, Autopilot off and no switch all leave it unmarked`() {
        show()
        zone = zone.copy(autoOn = false)
        compose.waitForIdle()
        card().assert(unmarked)

        zone = zone.copy(autoOn = true)
        compose.waitForIdle()
        card().assert(marked)

        on = false
        compose.waitForIdle()
        card().assert(unmarked)

        on = null
        compose.waitForIdle()
        card().assert(unmarked)
    }
}
