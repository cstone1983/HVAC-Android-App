package com.example.model

import com.example.api.EntityState
import com.squareup.moshi.JsonClass
import kotlinx.coroutines.CancellationException

/**
 * Autopilot as a choice in the house mode picker (2026-12-26).
 *
 * It is not a fifth value of `input_select.global_hvac_mode`. It is a separate Home Assistant
 * switch beside it, [controlEntityId]; the picker shows the two as one choice. While the switch is
 * on, Autopilot moves the set points and the sequencer follows the house mode as always.
 *
 * Autopilot's server may set the house mode itself (from Off to Heat when it is picked). That is
 * its business: the app only ever turns the switch off when someone taps Heat, Cool, Dry or Off
 * here or on the notification, never because the mode changed in Home Assistant.
 *
 * Every field can be changed over the air. The defaults are here so a device still holding an
 * older layout has the option too. The picker always lists Autopilot (Chris, 2026-12-26); only
 * `"autopilot": null` in the layout takes it out.
 */
@JsonClass(generateAdapter = true)
data class AutopilotConfig(
    /** On = Autopilot is in charge. While this is missing or unavailable a pick only says so. */
    val controlEntityId: String? = "input_boolean.autopilot_control",
    /** Why Autopilot switched itself back off, in its own words. */
    val reasonEntityId: String? = "input_text.autopilot_says",
    val label: String? = "Autopilot",
    val color: String? = "#14B8A6",
    /** The border and star on each zone Autopilot controls. */
    val zoneColor: String? = "#22C55E",
    /**
     * How long the switch has to stay on before a pick counts as taken. Autopilot looks every
     * 4 seconds and switches itself back off when it can't run.
     */
    val startCheckSeconds: Int? = 10,
    /**
     * Autopilot's plan, for the pop-up beside HEAT PUMPS. See [autopilotPlan]. Its other tabs read the
     * same name with `_schedule`, `_rooms` and `_insights` behind it ([detailEntityIds]). This default is the
     * only place the name is written; the layout can override it, and blank takes the button away.
     */
    val planEntityId: String? = "sensor.autopilot_plan"
)

/** What [AutopilotConfig.controlEntityId] says: true or false, or null when it is missing or not reporting. */
fun autopilotSwitch(config: AutopilotConfig?, states: Map<String, EntityState>): Boolean? {
    val id = config?.controlEntityId?.takeIf { it.isNotBlank() } ?: return null
    return when (states[id]?.state?.lowercase()) {
        "on" -> true
        "off" -> false
        else -> null
    }
}

/**
 * Whether Autopilot controls this zone right now, for the green border and star on its card: every
 * zone with its Auto on while Autopilot is on. A manual override doesn't change that: Autopilot turns
 * one on itself to hold a heat pump off (Chris, 2026-12-27), and the shield still says it is there.
 *
 * A zone with Auto off (HOLD) doesn't count. Autopilot leaves those rooms alone.
 */
fun autopilotControls(zone: ClimateZone, autopilotOn: Boolean?): Boolean =
    autopilotOn == true && zone.autoOn

/** Autopilot's reason, or null when it gave none. */
fun autopilotReason(config: AutopilotConfig?, states: Map<String, EntityState>): String? {
    val id = config?.reasonEntityId?.takeIf { it.isNotBlank() } ?: return null
    return states[id]?.state?.trim()?.takeIf { !isNotReporting(it) }
}

/** What a pop-up says when picking Autopilot changed nothing. */
data class AutopilotNotice(val title: String, val message: String)

/**
 * The notice for a pick that can't be made because the switch isn't there, or null when it is.
 * Nothing is sent to Home Assistant in that case, and the message says the house stays as it was.
 */
fun autopilotMissingNotice(config: AutopilotConfig, states: Map<String, EntityState>, houseMode: String?): AutopilotNotice? {
    if (autopilotSwitch(config, states) != null) return null
    val label = config.autopilotLabel
    val exists = config.controlEntityId?.let { it in states } == true
    return AutopilotNotice(
        title = if (exists) "$label isn't available right now" else "$label isn't available yet",
        message = (if (exists) "Its switch in Home Assistant isn't responding." else "Its switch isn't set up in Home Assistant yet.") +
            houseStaysOn(houseMode)
    )
}

/** " The house stays on Heat." */
private fun houseStaysOn(houseMode: String?): String =
    if (houseMode == null || isNotReporting(houseMode)) " Nothing was changed."
    else " The house stays on ${houseMode.lowercase().replaceFirstChar { it.uppercase() }}."

/** The name to show, whatever the layout holds. */
val AutopilotConfig?.autopilotLabel: String
    get() = this?.label?.takeIf { it.isNotBlank() } ?: "Autopilot"

// ---------------------------------------------------------------------------------------------
// Picking a mode
// ---------------------------------------------------------------------------------------------

enum class HouseModeResult { DONE, NOT_ACCEPTED, AUTOPILOT_STILL_ON }

/**
 * Heat, Cool, Dry or Off: Autopilot's switch off first, then the mode. The panel and the
 * notification both come through here.
 *
 * The switch goes off on every pick, even when the mode is already the one picked: Home Assistant
 * sees no change in that case, so the switch is the only thing that tells Autopilot to let go.
 *
 * If the switch won't go off while Autopilot is on, the mode is left alone, or the two would work
 * against each other. If it wasn't on, a failure there doesn't hold up the mode.
 *
 * [autopilotEntityId] is null when there is no Autopilot, and then this is the one call it always
 * was. [call] is one service call (domain, service, payload) and says whether it landed.
 */
suspend fun pickHouseMode(
    mode: String,
    autopilotEntityId: String?,
    autopilotOn: Boolean,
    call: suspend (String, String, Map<String, Any>) -> Boolean
): HouseModeResult {
    if (autopilotEntityId != null) {
        val released = try {
            call("input_boolean", "turn_off", mapOf("entity_id" to autopilotEntityId))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
        if (!released && autopilotOn) return HouseModeResult.AUTOPILOT_STILL_ON
    }
    val landed = call(
        "input_select", "select_option",
        mapOf("entity_id" to "input_select.global_hvac_mode", "option" to mode)
    )
    return if (landed) HouseModeResult.DONE else HouseModeResult.NOT_ACCEPTED
}

/** Follows the switch after Autopilot was picked, to tell "taken" from "switched itself back off". */
class AutopilotStartCheck(private val windowMs: Long) {
    enum class Verdict { WAITING, TAKEN, SWITCHED_BACK_OFF }

    private var seenOn = false

    /** [on] is the switch as Home Assistant last reported it, [elapsedMs] the time since it was turned on. */
    fun judge(on: Boolean?, elapsedMs: Long): Verdict {
        if (on == true) seenOn = true
        return when {
            // "Off" before it was ever seen on is only the old reading.
            seenOn && on != true -> Verdict.SWITCHED_BACK_OFF
            elapsedMs < windowMs -> Verdict.WAITING
            on == true -> Verdict.TAKEN
            else -> Verdict.SWITCHED_BACK_OFF
        }
    }
}

/**
 * What to say beside "Autopilot" while it is on, from the house mode it works in. Null when the
 * mode isn't reporting.
 */
fun houseModeDoing(houseMode: String?): String? = when (houseMode?.lowercase()) {
    "heat" -> "Heating"
    "cool" -> "Cooling"
    "dry" -> "Drying"
    "off" -> "Off"
    else -> null
}
