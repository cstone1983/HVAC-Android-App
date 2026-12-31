package com.example

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.example.model.ClimateZone
import com.example.model.HeadChoiceConfig
import com.example.model.PendingSetpoint
import com.example.model.Presets
import com.example.model.SetpointStatus
import com.example.ui.CommandZoneCard
import com.example.ui.LocalPendingSetpoints
import com.example.ui.ReadingAndTarget
import com.example.ui.ScheduleBlock
import com.example.ui.theme.MyApplicationTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A head that is off keeps the number it went off with (Anthony's said "head set to 64°" beside a
 * Day target of 66, 2026-12-31). It isn't shown until the head is on again.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w1007dp-h601dp-land-tvdpi", sdk = [36])
class OffZoneTargetTest {

    @get:Rule val compose = createComposeRule()

    private val anthony = ClimateZone(
        key = "anthony", name = "Anthony", climateEntityId = "climate.hp_anthony",
        autoEntityId = "a", overrideEntityId = "o", tiltEntityId = "t", fanEntityId = "f",
        presetsHeat = Presets("a", "b", "c"), presetsCool = Presets("a", "b", "c"),
        currentHvacMode = "off", currentTemp = 67.0, targetTemp = 64.0, headTemp = 67.0, roomTemp = 66.9, autoOn = true
    )

    private fun main(living: String, dining: String?, choice: String = "Both") = anthony.copy(
        key = "main_level", climateEntityId = "climate.living", currentHvacMode = living, targetTemp = 64.0,
        secondaryClimateEntityId = "climate.dining", secondaryHvacMode = dining, secondaryTargetTemp = 70.0,
        headChoice = HeadChoiceConfig(
            entityId = "h", switchOption = "Living room only",
            pausedHeads = mapOf("Living room only" to listOf("climate.dining"), "Dining room only" to listOf("climate.living"))
        ),
        headChoiceValue = choice
    )

    @Test
    fun `one head shows its number only while it is on`() {
        assertTrue(anthony.isOff)
        assertNull(anthony.liveTarget)
        assertEquals("", anthony.setLabel)
        for (mode in listOf("heat", "cool", "dry")) {
            val z = anthony.copy(currentHvacMode = mode)
            assertFalse(z.isOff)
            assertEquals("SET 64°", z.setLabel)
        }
    }

    @Test
    fun `a head that isn't reporting is not off`() {
        assertFalse(anthony.copy(currentHvacMode = "unavailable").isOff)
        assertEquals("SET 64°", anthony.copy(currentHvacMode = "unavailable").setLabel)
        assertEquals("SET --°", anthony.copy(currentHvacMode = "unavailable", targetTemp = null).setLabel)
    }

    @Test
    fun `two heads are off only when none in use is on`() {
        assertEquals("", main("off", "off").setLabel)
        assertEquals("SET 64°", main("heat", "off").setLabel)
        assertEquals("the one that is on", "SET 70°", main("off", "heat").setLabel)
        assertEquals("", main("off", "unavailable").setLabel)
        assertEquals("", main("off", null).setLabel)
    }

    @Test
    fun `a paused head doesn't count`() {
        assertEquals("", main("off", "heat", "Living room only").setLabel)
        assertEquals("SET 64°", main("heat", "off", "Living room only").setLabel)
        assertEquals("", main("heat", "off", "Dining room only").setLabel)
        assertEquals("SET 70°", main("off", "heat", "Dining room only").setLabel)
    }

    private var zone by mutableStateOf(anthony)
    private var pending by mutableStateOf<Map<String, PendingSetpoint>>(emptyMap())

    private fun show() = compose.setContent {
        MyApplicationTheme {
            CompositionLocalProvider(LocalPendingSetpoints provides pending) {
                Column {
                    CommandZoneCard(zone, autopilot = null, onClick = {}, modifier = Modifier.size(230.dp, 130.dp))
                    ReadingAndTarget(zone, ScheduleBlock("Day", "d", 66.0, true), Color.White, "Heat") {}
                }
            }
        }
    }

    private fun count(text: String, n: Int) = compose.onAllNodesWithText(text, substring = true, useUnmergedTree = true).assertCountEquals(n)

    @Test
    fun `the card and the pop-up leave the old number out while off, and bring it back`() {
        show()
        count("64", 0)
        count("head set to", 0)
        compose.onNodeWithText("Day target").assertIsDisplayed()
        compose.onNodeWithText("66°").assertIsDisplayed()
        compose.onNodeWithText("Heat schedule").assertIsDisplayed()

        zone = anthony.copy(currentHvacMode = "heat")
        compose.waitForIdle()
        count("SET 64°", 1)
        count("head set to 64°", 1)

        zone = anthony.copy(currentHvacMode = "heat", targetTemp = 66.0)
        compose.waitForIdle()
        count("SET 66°", 1)
        count("head set to", 0)
    }

    @Test
    fun `a change just made still shows while off`() {
        pending = mapOf("anthony" to PendingSetpoint(66.0, SetpointStatus.UPDATING, 0L, listOf("d"), emptyMap()))
        show()
        count("Updating 66°", 2)
        count("64", 0)
    }

    @Test
    fun `Boost and other conditions keep their name without the old number`() {
        zone = anthony.copy(boostDegrees = 3.0, conditionLabel = "BOOST")
        show()
        count("BOOST", 1)
        count("Boost: head is off", 1)
        count("64", 0)

        zone = zone.copy(currentHvacMode = "heat", targetTemp = 69.0)
        compose.waitForIdle()
        count("SET 69° BOOST", 1)
        count("Boost: head set to 69°", 1)
    }
}
