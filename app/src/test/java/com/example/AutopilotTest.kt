package com.example

import com.example.api.EntityState
import com.example.model.AutopilotConfig
import com.example.model.AutopilotStartCheck
import com.example.model.AutopilotStartCheck.Verdict
import com.example.model.ClimateZone
import com.example.model.HouseModeResult
import com.example.model.HvacLayoutConfig
import com.example.model.Presets
import com.example.model.autopilotControls
import com.example.model.autopilotMissingNotice
import com.example.model.autopilotReason
import com.example.model.autopilotSwitch
import com.example.model.houseModeDoing
import com.example.model.pickHouseMode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Autopilot beside Heat, Cool, Dry and Off (2026-12-26): when it is offered, and what each pick sends. */
class AutopilotTest {

    private val config = AutopilotConfig()
    private val control = "input_boolean.autopilot_control"
    private val says = "input_text.autopilot_says"

    private fun states(vararg s: Pair<String, String>) =
        s.associate { (id, state) -> id to EntityState(entity_id = id, state = state, attributes = null) }

    // --- is the switch there ----------------------------------------------------------------

    @Test
    fun `no reading until Home Assistant has the switch`() {
        assertNull(autopilotSwitch(config, emptyMap()))
        assertNull(autopilotSwitch(config, states("input_select.global_hvac_mode" to "heat")))
        assertNull(autopilotSwitch(config, states(control to "unavailable")))
        assertNull(autopilotSwitch(config, states(control to "unknown")))
        assertNull(autopilotSwitch(null, states(control to "on")))
        assertNull(autopilotSwitch(AutopilotConfig(controlEntityId = ""), states(control to "on")))
    }

    @Test
    fun `follows the switch once it is there`() {
        assertEquals(true, autopilotSwitch(config, states(control to "on")))
        assertEquals(false, autopilotSwitch(config, states(control to "off")))
    }

    @Test
    fun `picking it without the switch says so and names the mode the house stays on`() {
        val missing = autopilotMissingNotice(config, states("input_select.global_hvac_mode" to "heat"), "heat")!!
        assertEquals("Autopilot isn't available yet", missing.title)
        assertEquals("Its switch isn't set up in Home Assistant yet. The house stays on Heat.", missing.message)

        val down = autopilotMissingNotice(config, states(control to "unavailable"), "unavailable")!!
        assertEquals("Autopilot isn't available right now", down.title)
        assertEquals("Its switch in Home Assistant isn't responding. Nothing was changed.", down.message)

        assertNull(autopilotMissingNotice(config, states(control to "off"), "heat"))
        assertNull(autopilotMissingNotice(config, states(control to "on"), "heat"))
    }

    @Test
    fun `a blank reason is no reason`() {
        assertNull(autopilotReason(config, emptyMap()))
        assertNull(autopilotReason(config, states(says to " ")))
        assertNull(autopilotReason(config, states(says to "unknown")))
        assertEquals("On the generator", autopilotReason(config, states(says to "On the generator")))
    }

    @Test
    fun `heating or cooling comes from the house mode`() {
        assertEquals("Heating", houseModeDoing("heat"))
        assertEquals("Cooling", houseModeDoing("Cool"))
        assertNull(houseModeDoing("unavailable"))
        assertNull(houseModeDoing(null))
    }

    // --- which zones it controls ---------------------------------------------------------------

    private fun zone(auto: Boolean, override: Boolean) = ClimateZone(
        key = "anthony", name = "Anthony", climateEntityId = "climate.hp_anthony",
        autoEntityId = "input_boolean.zone_enable_anthony", overrideEntityId = "input_boolean.override_anthony",
        tiltEntityId = "t", fanEntityId = "f",
        presetsHeat = Presets("a", "b", "c"), presetsCool = Presets("a", "b", "c"),
        autoOn = auto, overrideOn = override
    )

    @Test
    fun `it controls every zone with Auto on, on override too, but not one on HOLD`() {
        assertTrue(autopilotControls(zone(auto = true, override = false), true))
        assertTrue(autopilotControls(zone(auto = true, override = true), true))
        assertFalse(autopilotControls(zone(auto = false, override = false), true))
        assertFalse(autopilotControls(zone(auto = false, override = true), true))
    }

    @Test
    fun `no zone is marked while it is off or its switch is missing`() {
        assertFalse(autopilotControls(zone(auto = true, override = false), false))
        assertFalse(autopilotControls(zone(auto = true, override = false), null))
        assertFalse(autopilotControls(zone(auto = true, override = true), false))
    }

    // --- what a pick sends -------------------------------------------------------------------

    private val sent = mutableListOf<String>()

    private fun pick(mode: String, entity: String?, on: Boolean, answer: (String) -> Boolean = { true }): HouseModeResult =
        runBlocking {
            pickHouseMode(mode, entity, on) { domain, service, payload ->
                sent += "$domain.$service ${payload["entity_id"]} ${payload["option"] ?: ""}".trim()
                answer(service)
            }
        }

    private val off = "input_boolean.turn_off input_boolean.autopilot_control"
    private fun mode(m: String) = "input_select.select_option input_select.global_hvac_mode $m"

    @Test
    fun `without Autopilot a pick is the one call it always was`() {
        assertEquals(HouseModeResult.DONE, pick("heat", null, false))
        assertEquals(listOf(mode("heat")), sent)
    }

    @Test
    fun `every mode turns Autopilot off first, then sets the mode`() {
        for (m in listOf("heat", "cool", "dry", "off")) {
            for (on in listOf(true, false)) {
                sent.clear()
                assertEquals(HouseModeResult.DONE, pick(m, control, on))
                assertEquals(listOf(off, mode(m)), sent)
            }
        }
    }

    @Test
    fun `the mode is left alone while Autopilot won't let go`() {
        assertEquals(HouseModeResult.AUTOPILOT_STILL_ON, pick("cool", control, true) { it != "turn_off" })
        assertEquals(listOf(off), sent)
        sent.clear()
        assertEquals(HouseModeResult.AUTOPILOT_STILL_ON, pick("cool", control, true) { error("no connection") })
        assertEquals(listOf(off), sent)
    }

    @Test
    fun `a switch that was off already never holds up the mode`() {
        assertEquals(HouseModeResult.DONE, pick("off", control, false) { it != "turn_off" })
        assertEquals(listOf(off, mode("off")), sent)
    }

    @Test
    fun `a refused mode is reported`() {
        assertEquals(HouseModeResult.NOT_ACCEPTED, pick("heat", control, true) { it == "turn_off" })
    }

    // --- did it take -------------------------------------------------------------------------

    @Test
    fun `taken when it stays on for the whole window`() {
        val check = AutopilotStartCheck(10_000)
        assertEquals(Verdict.WAITING, check.judge(false, 250)) // the old reading
        assertEquals(Verdict.WAITING, check.judge(true, 500))
        assertEquals(Verdict.WAITING, check.judge(true, 9_900))
        assertEquals(Verdict.TAKEN, check.judge(true, 10_000))
    }

    @Test
    fun `not available as soon as it goes back off`() {
        val check = AutopilotStartCheck(10_000)
        check.judge(true, 500)
        assertEquals(Verdict.SWITCHED_BACK_OFF, check.judge(false, 4_000))
    }

    @Test
    fun `not available when it was never seen on`() {
        val check = AutopilotStartCheck(10_000)
        assertEquals(Verdict.WAITING, check.judge(false, 9_000))
        assertEquals(Verdict.SWITCHED_BACK_OFF, check.judge(false, 10_000))
    }

    @Test
    fun `not available when the switch disappears`() {
        val check = AutopilotStartCheck(10_000)
        check.judge(true, 500)
        assertEquals(Verdict.SWITCHED_BACK_OFF, check.judge(null, 1_000))
    }

    // --- the layout --------------------------------------------------------------------------

    private val adapter = com.squareup.moshi.Moshi.Builder()
        .add(com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory()).build()
        .adapter(HvacLayoutConfig::class.java)

    @Test
    fun `the shipped layout, an older one and one that hides it`() {
        val text = listOf("../layout_config.json", "layout_config.json").map { java.io.File(it) }.first { it.exists() }.readText()
        assertEquals(AutopilotConfig(), adapter.fromJson(text)!!.autopilot)

        val minimal = """{"version":"6.35.0","roomSensors":[],"zones":[],"lights":[],"switches":[],"covers":[]}"""
        assertEquals(AutopilotConfig(), adapter.fromJson(minimal)!!.autopilot)
        assertNull(adapter.fromJson(minimal.dropLast(1) + ""","autopilot":null}""")!!.autopilot)
    }
}
