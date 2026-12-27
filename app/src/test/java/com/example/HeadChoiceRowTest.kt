package com.example

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import com.example.model.AutopilotConfig
import com.example.model.ClimateZone
import com.example.model.HeadChoiceConfig
import com.example.model.Presets
import com.example.ui.HeadChoiceRow
import com.example.ui.autopilotMark
import com.example.ui.theme.MyApplicationTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** "Living room only" on the heat pump settings page: locked and marked while Autopilot controls Main Level. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w1007dp-h601dp-land-tvdpi", sdk = [36])
class HeadChoiceRowTest {

    @get:Rule val compose = createComposeRule()

    private var on by mutableStateOf<Boolean?>(true)
    private var zone by mutableStateOf(
        ClimateZone(
            key = "main_level", name = "Main Level", climateEntityId = "climate.hp_living_room",
            autoEntityId = "a", overrideEntityId = "o", tiltEntityId = "t", fanEntityId = "f",
            presetsHeat = Presets("a", "b", "c"), presetsCool = Presets("a", "b", "c"), autoOn = true,
            headChoice = HeadChoiceConfig(
                entityId = "input_select.main_level_heads", allOption = "Both", switchOption = "Living room only"
            ),
            headChoiceValue = "Both"
        )
    )
    private val asked = mutableListOf<Boolean>()

    private fun says(text: String) = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text)
    private val unmarked = SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)

    private fun show() = compose.setContent {
        MyApplicationTheme {
            HeadChoiceRow(zone, autopilotMark(zone, on, AutopilotConfig())) { asked += it }
        }
    }

    private fun row() = compose.onNodeWithTag("hp_head_choice_main_level")

    @Test
    fun `under Autopilot it is locked and marked, and still shows on or off`() {
        show()
        compose.onNodeWithText("Living room only", useUnmergedTree = true).assertIsDisplayed()
        row().assertIsNotEnabled().assertIsOff().assert(says("Off, Autopilot controls this"))
        row().performTouchInput { click() }
        assertEquals(emptyList<Boolean>(), asked)

        zone = zone.copy(headChoiceValue = "Living room only")
        compose.waitForIdle()
        row().assertIsNotEnabled().assertIsOn().assert(says("On, Autopilot controls this"))
        row().performTouchInput { click() }
        assertEquals(emptyList<Boolean>(), asked)
    }

    @Test
    fun `an override on Main Level keeps it locked`() {
        zone = zone.copy(overrideOn = true)
        show()
        row().assertIsNotEnabled().assert(says("Off, Autopilot controls this"))
    }

    @Test
    fun `Autopilot off, no switch and HOLD all give the row back`() {
        on = false
        show()
        row().assertIsEnabled().assert(unmarked).performClick()
        assertEquals(listOf(true), asked)

        on = null
        compose.waitForIdle()
        row().assertIsEnabled().assert(unmarked)

        on = true
        compose.waitForIdle()
        row().assertIsNotEnabled()

        zone = zone.copy(autoOn = false, headChoiceValue = "Living room only")
        compose.waitForIdle()
        row().assertIsEnabled().assertIsOn().assert(unmarked).performClick()
        assertEquals(listOf(true, false), asked)
    }
}
