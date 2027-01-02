package com.example.model

import com.example.api.EntityState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.SimpleTimeZone
import kotlin.math.abs

/**
 * Autopilot's plan, for the pop-up beside HEAT PUMPS (Chris, 2027-01-01). Its server publishes it in
 * the attributes of one Home Assistant sensor, [AutopilotConfig.planEntityId] (format 1):
 *
 * ```
 * on:      false while Autopilot isn't running the heat
 * version: which Autopilot runs the heat
 * now:     {title, why, downstairs, next, next_at}
 * days:    [{date, blocks: [{starts, ends, kind, title, downstairs, by}]}], today and the next two
 * off:     [{room, why}]
 * note:    one sentence for the bottom, or empty
 * updated: when it was written
 * ```
 *
 * A block stands under the day it starts, with its real end, so a night runs past midnight. Today begins
 * with the block that is running, and a day when nothing changes repeats the block that runs through it. A block whose `by` isn't `version` is only expected.
 * Fields and kinds this app doesn't know are left out. Times are ISO with an offset, and are shown on
 * the house's clock, which is the offset the blocks carry.
 *
 * Display only. Anyone in the house can read the tablets, so nothing here says where a person is.
 */
sealed interface AutopilotPlanState {
    /** Autopilot isn't running the heat, so whatever the sensor holds isn't in force. */
    data object NotRunning : AutopilotPlanState

    /** No sensor, or nothing in it to show. */
    data object NoPlan : AutopilotPlanState

    /** A plan too old to trust: only when it was written, never the plan itself. */
    data class Old(val written: String) : AutopilotPlanState

    data class Plan(
        val now: PlanNow?,
        val days: List<PlanDay>,
        val off: List<PlanRoomOff>,
        val note: String? = null,
        /** Which Autopilot runs the heat: 1 or 2. */
        val version: Int? = null
    ) : AutopilotPlanState
}

/** [next] is ready to show: "Night at 8:00 PM". */
data class PlanNow(val title: String, val why: String?, val next: String?, val downstairs: Int? = null)
data class PlanDay(val label: String, val date: String?, val blocks: List<PlanBlock>)
data class PlanBlock(
    val kind: PlanKind,
    val title: String,
    val time: String,
    val downstairs: Int?,
    val current: Boolean,
    /** Not planned by the Autopilot that runs the heat, only expected. */
    val expected: Boolean = false
)
data class PlanRoomOff(val room: String, val why: String?)

enum class PlanKind(val key: String, val word: String) {
    ASLEEP("asleep", "Asleep"), WARMING("warming", "Warming up"), HOME("home", "Home"), EMPTY("empty", "Empty")
}

/** A plan written longer ago than this isn't shown. */
const val PLAN_MAX_AGE_MS = 40 * 60_000L
private const val PLAN_DAYS = 3
private const val DAY_MS = 86_400_000L

/** What the pop-up shows at [nowMs]. [zoneNames] is the app's own name for each zone key. */
fun autopilotPlan(
    config: AutopilotConfig?,
    states: Map<String, EntityState>,
    nowMs: Long,
    zoneNames: Map<String, String> = emptyMap()
): AutopilotPlanState {
    // The switch answers at once; the sensor follows a little later.
    if (autopilotSwitch(config, states) == false) return AutopilotPlanState.NotRunning
    val sensor = config?.planEntityId?.takeIf { it.isNotBlank() }?.let { states[it] } ?: return AutopilotPlanState.NoPlan
    val plan = sensor.attributes.orEmpty()
    val updated = houseTime(plan["updated"])
    if (isNotReporting(sensor.state) || updated == null) return AutopilotPlanState.NoPlan

    val planDays = plan.maps("days")
    val version = plan.number("version")
    val blocks = planDays.associate { day -> day.text("date") to day.maps("blocks").mapNotNull { readBlock(it, version) } }
    // "updated" may be written in UTC, so the blocks say what the house's clock is.
    val offsetMs = blocks.values.flatten().firstOrNull()?.starts?.offsetMs ?: updated.offsetMs
    val today = HouseTime(nowMs, offsetMs)
    // Either way round: a time well ahead of this device's clock can't be trusted for "now" either.
    if (abs(nowMs - updated.ms) > PLAN_MAX_AGE_MS) return AutopilotPlanState.Old(updated.copy(offsetMs = offsetMs).at(today))
    if (plan["on"] == false || sensor.state.equals("off", ignoreCase = true)) return AutopilotPlanState.NotRunning

    val now = (plan["now"] as? Map<*, *>)?.let { n ->
        val title = n.text("title") ?: return@let null
        val at = houseTime(n["next_at"])?.copy(offsetMs = offsetMs)
        val next = n.text("next")?.takeIf { at == null || at.ms > nowMs }
        PlanNow(title, n.text("why"), next?.let { it + (at?.let { t -> " ${t.at(today)}" } ?: "") }, n.degrees("downstairs"))
    }
    val days = blocks.entries.mapNotNull { (date, all) ->
        // Just after midnight the night that is running still stands under yesterday.
        val midnight = date?.let { dayStart(maxOf(it, today.date()), offsetMs) } ?: return@mapNotNull null
        val left = all.filter { it.ends.ms > nowMs }
        if (left.isEmpty()) null else midnight to left
    }.groupBy({ it.first }, { it.second }).entries.sortedBy { it.key.ms }.take(PLAN_DAYS).map { (midnight, lists) ->
        val isToday = midnight.date() == today.date()
        val shown = lists.flatten().distinct().sortedBy { it.starts.ms }.map { it.show(midnight, running = isToday && it.starts.ms <= nowMs) }
        PlanDay(midnight.dayLabel(today), midnight.format("EEE, MMM d"), shown)
    }
    val off = plan.maps("off").mapNotNull { r -> r.text("room")?.let { PlanRoomOff(roomName(it, zoneNames), r.text("why")) } }
    return if (now == null && days.isEmpty()) AutopilotPlanState.NoPlan else AutopilotPlanState.Plan(now, days, off, plan.text("note"), version?.toInt())
}

/**
 * Autopilot says "Anthony's Room" and "Bedroom 1" for the zones `anthony` and `bedroom_1`, which this
 * app calls Anthony and Master 1. A room that is no zone keeps the name it came with.
 */
internal fun roomName(room: String, zoneNames: Map<String, String>): String {
    val owner = room.replace('\u2019', '\'').removeSuffix("'s Room").removeSuffix("'s room")
    return zoneNames[owner.lowercase().replace(Regex("[\\s-]+"), "_")] ?: room
}

private data class RawBlock(
    val starts: HouseTime,
    val ends: HouseTime,
    val kind: PlanKind,
    val title: String,
    val downstairs: Int?,
    val expected: Boolean
) {
    /** As it stands under the day that begins at [midnight]. */
    fun show(midnight: HouseTime, running: Boolean): PlanBlock {
        // This evening and the morning after need no day; a later end does.
        val until = if (ends.ms < midnight.ms + DAY_MS + DAY_MS / 2) ends.clock() else "${ends.format("EEE")} ${ends.clock()}"
        val fromBefore = starts.ms <= midnight.ms
        val time = when {
            // When it began no longer matters once it is running.
            running -> "until $until"
            fromBefore && ends.ms >= midnight.ms + DAY_MS -> "all day"
            fromBefore && starts.ms < midnight.ms -> "until $until"
            starts.date() == ends.date() && starts.format("a") == ends.format("a") -> "${starts.format("h:mm")} to $until"
            else -> "${starts.clock()} to $until"
        }
        return PlanBlock(kind, title, time, downstairs, running, expected)
    }
}

/** One block, or null for one that can't be read or is of a kind this app doesn't know. */
private fun readBlock(b: Map<*, *>, version: Double?): RawBlock? {
    val starts = houseTime(b["starts"]) ?: return null
    val ends = houseTime(b["ends"])?.takeIf { it.ms > starts.ms } ?: return null
    val kind = PlanKind.entries.firstOrNull { it.key == b.text("kind")?.lowercase() } ?: return null
    val by = b.number("by")
    return RawBlock(
        starts, ends, kind, b.text("title") ?: kind.word, b.degrees("downstairs"),
        expected = by != null && version != null && by != version
    )
}

internal fun Map<*, *>.text(key: String): String? = (this[key] as? String)?.trim()?.takeIf { it.isNotEmpty() }
internal fun Map<*, *>.maps(key: String): List<Map<*, *>> = (this[key] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>()
internal fun Map<*, *>.number(key: String): Double? = when (val v = this[key]) {
    is Number -> v.toDouble()
    is String -> v.trim().toDoubleOrNull()
    else -> null
}?.takeIf { it.isFinite() }
internal fun Map<*, *>.degrees(key: String): Int? = number(key)?.let { Math.round(it).toInt() }

/** A moment and the offset it was written with. java.time needs API 26, and this app runs from 24. */
internal data class HouseTime(val ms: Long, val offsetMs: Int) {
    fun format(pattern: String): String =
        SimpleDateFormat(pattern, Locale.US).apply { timeZone = SimpleTimeZone(offsetMs, "house") }.format(Date(ms))

    fun clock(): String = format("h:mm a")
    fun date(): String = format("yyyy-MM-dd")

    fun dayLabel(today: HouseTime): String = when (date()) {
        today.date() -> "Today"
        today.copy(ms = today.ms + DAY_MS).date() -> "Tomorrow"
        else -> format("EEEE")
    }

    /** "at 8:00 PM", "tomorrow at 8:00 AM", "Sunday at 8:00 AM". */
    fun at(today: HouseTime): String = when (val day = dayLabel(today)) {
        "Today" -> ""
        "Tomorrow" -> "tomorrow "
        else -> "$day "
    } + "at ${clock()}"
}

private val ISO = Regex("""^(\d{4}-\d{2}-\d{2})[T ](\d{2}:\d{2})(?::(\d{2})(?:\.\d+)?)?\s*(Z|[+-]\d{2}:?\d{2})$""")

internal fun houseTime(raw: Any?): HouseTime? {
    val m = ISO.find((raw as? String)?.trim() ?: return null) ?: return null
    val (day, minute, second, zone) = m.destructured
    val offset = if (zone == "Z") "+0000" else zone.replace(":", "")
    val offsetMs = (if (offset[0] == '-') -1 else 1) * (offset.substring(1, 3).toInt() * 60 + offset.substring(3, 5).toInt()) * 60_000
    return try {
        SimpleDateFormat("yyyy-MM-dd HH:mm:ssZ", Locale.US).apply { isLenient = false }
            .parse("$day $minute:${second.ifEmpty { "00" }}$offset")?.let { HouseTime(it.time, offsetMs) }
    } catch (e: java.text.ParseException) {
        null
    }
}

internal fun dayStart(date: String, offsetMs: Int): HouseTime? = try {
    SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = SimpleTimeZone(offsetMs, "house"); isLenient = false }
        .parse(date)?.let { HouseTime(it.time, offsetMs) }
} catch (e: java.text.ParseException) {
    null
}
