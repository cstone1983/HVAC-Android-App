package com.example.model

import com.example.api.EntityState
import kotlin.math.abs
import kotlin.math.floor

/**
 * The Schedule, Rooms and Insights tabs of Autopilot's pop-up (Chris, 2027-01-02). The Now tab is
 * [autopilotPlan]. Each tab has a sensor of its own, named after the plan's with `_schedule`, `_rooms`
 * or `_insights` behind it, and each fails by itself. All are format 1 with `version`, `on` and `updated`:
 *
 * ```
 * schedule: until, note, house: [{at, is, by}], rooms: [{room, below, steps: [{at, is, heat}]}]
 *           a step counts until the next one, the last one until `until`; the first is running now
 * rooms:    outside, rooms: [{room, temp, target, is, on, why, next: {at, is, heat}, heads: [{name, temp, on, set}]}]
 * insights: changed, changes: [{at, room, what, why, by}], warmups: [{room, starts, ends, from, to, goal}],
 *           days, predictions: [{what, off, unit, of, by}],
 *           power: {dates, units: [{unit, rooms, now, today, hours, days}]}
 * ```
 *
 * Any number can be null and then shows as a dash or not at all. Words and fields this app doesn't
 * know are left out. Display only, and never where a person is: a single room is only ever "turned
 * down", never "away", since that would say where somebody is.
 */
data class AutopilotDetail(
    val schedule: PlanTabState<PlanSchedule> = PlanTabState.Nothing,
    val rooms: PlanTabState<PlanRooms> = PlanTabState.Nothing,
    val insights: PlanTabState<PlanInsights> = PlanTabState.Nothing
) {
    val any: Boolean get() = listOf(schedule, rooms, insights).any { it is PlanTabState.Ready }
}

sealed interface PlanTabState<out T> {
    data object Nothing : PlanTabState<kotlin.Nothing>
    data object NotRunning : PlanTabState<kotlin.Nothing>
    data class Old(val written: String) : PlanTabState<kotlin.Nothing>
    data class Ready<T>(val value: T) : PlanTabState<T>
}

data class PlanSchedule(val days: List<ScheduleDay>, val note: String?)

/** One day, from the hour that is running to midnight. Hours count from the day's midnight: 6.5 is 6:30 AM. */
data class ScheduleDay(
    val label: String,
    val date: String,
    val house: List<ScheduleSpan>,
    val rooms: List<ScheduleRoom>,
    /** In words too, since half an hour is a sliver in the picture: "Main Level 11:00 to 11:30 AM, up to 70°". */
    val warmUps: List<String>,
    val nowHour: Float?
)

/** [below]: this room is normally off, and heated only below that many degrees. */
data class ScheduleRoom(val name: String, val spans: List<ScheduleSpan>, val below: Int? = null)

/** [expected]: not planned by the Autopilot that runs the heat, only when the other one expects it. */
data class ScheduleSpan(val from: Float, val to: Float, val kind: SpanKind, val target: Int? = null, val expected: Boolean = false)

enum class SpanKind(val key: String, val word: String) {
    HOME("home", "Home"), ASLEEP("asleep", "Asleep"), EMPTY("empty", "Empty"), WARMING("warming", "Warming up"),
    DAY("day", ""), LOW("low", ""), OFF("off", "off"), LATER("later", "not planned yet");

    companion object {
        fun of(key: String?): SpanKind? = entries.firstOrNull { it.key == key?.lowercase() }
    }
}

data class PlanRooms(val outside: Double?, val rooms: List<PlanRoom>)

/** [target] and [next] are ready to show: "turned down to 62°", "Warms up to 70° from 2:00 PM". */
data class PlanRoom(
    val name: String,
    val temperature: Double?,
    val target: String?,
    val on: Boolean?,
    val warming: Boolean,
    val why: String?,
    val next: String?,
    /** Only for a room with more than one: "Living room 66.2°, on, set to 70°". */
    val heads: List<String>
)

data class PlanInsights(
    val changed: Int,
    val changes: List<PlanChange>,
    val warmUps: List<PlanWarmUp>,
    val days: Int?,
    val predictions: List<PlanPrediction>,
    val units: List<PlanPowerUnit>,
    /** The weekday under each of [PlanPowerUnit.week]'s bars. */
    val weekdays: List<String>
)

data class PlanChange(val time: String, val room: String?, val what: String, val why: String?)
data class PlanWarmUp(val room: String, val time: String, val result: String)
/** "Getting up" is usually off by "11 min". */
data class PlanPrediction(val what: String, val off: String, val compared: Int?)
data class PlanPowerUnit(val name: String, val rooms: String, val nowKw: Double?, val todayKwh: Double?, val hours: List<Double?>, val week: List<Double?>)

private const val DAY_MS = 86_400_000L

/** The three sensors, by tab. Blank in the layout means no pop-up at all. */
fun AutopilotConfig?.detailEntityIds(): List<String> =
    this?.planEntityId?.takeIf { it.isNotBlank() }?.let { id -> listOf("schedule", "rooms", "insights").map { "${id}_$it" } }.orEmpty()

fun autopilotDetail(config: AutopilotConfig?, states: Map<String, EntityState>, nowMs: Long, zoneNames: Map<String, String> = emptyMap()): AutopilotDetail {
    val ids = config.detailEntityIds().ifEmpty { return AutopilotDetail() }
    val (schedule, rooms, insights) = ids.map { states[it] }
    return AutopilotDetail(
        tab(schedule, nowMs) { a, now -> readSchedule(a, now, zoneNames) },
        tab(rooms, nowMs) { a, now -> readRooms(a, now, zoneNames) },
        tab(insights, nowMs) { a, now -> readInsights(a, now, zoneNames) }
    )
}

private fun <T> tab(sensor: EntityState?, nowMs: Long, read: (Map<*, *>, HouseTime) -> T?): PlanTabState<T> {
    val a = sensor?.attributes ?: return PlanTabState.Nothing
    val updated = houseTime(a["updated"])
    if (isNotReporting(sensor.state) || updated == null) return PlanTabState.Nothing
    val now = updated.copy(ms = nowMs)
    return when {
        abs(nowMs - updated.ms) > PLAN_MAX_AGE_MS -> PlanTabState.Old(updated.at(now))
        a["on"] == false || sensor.state.equals("off", ignoreCase = true) -> PlanTabState.NotRunning
        else -> read(a, now)?.let { PlanTabState.Ready(it) } ?: PlanTabState.Nothing
    }
}

// Schedule

/** What the clock on the wall says, as a count of milliseconds, so a day is a day when the clocks change. */
private val HouseTime.wall: Long get() = ms + offsetMs

private class Step(val at: HouseTime, val end: HouseTime, val kind: SpanKind, val heat: Int?, val expected: Boolean)

private fun steps(raw: List<Map<*, *>>, until: HouseTime, version: Double?): List<Step> {
    val read = raw.mapNotNull { m -> houseTime(m["at"])?.let { it to m } }.sortedBy { it.first.ms }
    return read.mapIndexedNotNull { i, (at, m) ->
        // An unknown word leaves a gap rather than stretching the step before it.
        val kind = SpanKind.of(m.text("is")) ?: return@mapIndexedNotNull null
        val by = m.number("by")
        Step(at, read.getOrNull(i + 1)?.first ?: until, kind, m.degrees("heat"), expected = by != null && version != null && by != version)
    }
}

private fun readSchedule(a: Map<*, *>, now: HouseTime, zoneNames: Map<String, String>): PlanSchedule? {
    val until = houseTime(a["until"]) ?: return null
    val version = a.number("version")
    val house = steps(a.maps("house"), until, version)
    val rooms = a.maps("rooms").mapNotNull { r ->
        r.text("room")?.let { Triple(roomName(it, zoneNames), r.degrees("below"), steps(r.maps("steps"), until, version)) }
    }
    // "updated" may be written in UTC, so the steps say what the house's clock is.
    val today = (house.firstOrNull() ?: rooms.firstOrNull()?.third?.firstOrNull())?.let { now.copy(offsetMs = it.at.offsetMs) } ?: return null
    val midnight = Math.floorDiv(today.wall, DAY_MS) * DAY_MS
    val days = (0 until 3).mapNotNull { n ->
        val start = midnight + n * DAY_MS
        if (start >= until.wall) return@mapNotNull null
        val nowHour = if (n == 0) (today.wall - start) / 3_600_000f else null
        val from = nowHour?.let { floor(it) } ?: 0f
        fun spans(steps: List<Step>) = steps.mapNotNull { s ->
            val a0 = ((s.at.wall - start) / 3_600_000f).coerceAtLeast(from)
            val b0 = ((s.end.wall - start) / 3_600_000f).coerceAtMost(24f)
            if (b0 <= a0) null else ScheduleSpan(a0, b0, s.kind, s.heat, s.expected)
        }
        // Noon of that day, for its name.
        val noon = today.copy(ms = start + DAY_MS / 2 - today.offsetMs)
        ScheduleDay(
            label = noon.dayLabel(today), date = noon.format("EEE, MMM d"),
            house = spans(house),
            rooms = rooms.map { (name, below, steps) -> ScheduleRoom(name, spans(steps), below) },
            warmUps = rooms.flatMap { (name, _, steps) ->
                steps.filter { it.kind == SpanKind.WARMING && it.at.wall < start + DAY_MS && it.at.wall >= start && it.end.ms > now.ms }
                    .map { s -> s.at.ms to "$name ${between(s.at, s.end)}" + (s.heat?.let { ", up to $it°" } ?: "") }
            }.sortedBy { it.first }.map { it.second },
            nowHour = nowHour
        )
    }
    return if (days.isEmpty()) null else PlanSchedule(days, a.text("note"))
}

/** "2:00 to 3:00 PM", "11:30 AM to 12:15 PM". */
private fun between(a: HouseTime, b: HouseTime): String =
    if (a.format("a") == b.format("a") && a.date() == b.date()) "${a.format("h:mm")} to ${b.clock()}" else "${a.clock()} to ${b.clock()}"

// Rooms

private fun tenths(v: Double): String = "%.1f°".format(java.util.Locale.US, v)

private fun readRooms(a: Map<*, *>, now: HouseTime, zoneNames: Map<String, String>): PlanRooms? {
    val rooms = a.maps("rooms").mapNotNull { r ->
        val name = r.text("room") ?: return@mapNotNull null
        val kind = SpanKind.of(r.text("is"))
        val target = r.degrees("target")
        val heads = r.maps("heads")
        PlanRoom(
            name = roomName(name, zoneNames),
            temperature = r.number("temp"),
            target = when {
                // "Normally off. Heated only below 50°" says it already.
                target == null -> if (kind == SpanKind.OFF && r.text("why") == null) "normally off" else null
                kind == SpanKind.LOW -> "turned down to $target°"
                else -> "target $target°"
            },
            on = r["on"] as? Boolean,
            warming = kind == SpanKind.WARMING,
            why = r.text("why"),
            next = (r["next"] as? Map<*, *>)?.let { nextStep(it, now) },
            heads = if (heads.size < 2) emptyList() else heads.mapNotNull { h ->
                h.text("name")?.let { head ->
                    listOfNotNull(
                        listOfNotNull(roomName(head, zoneNames), h.number("temp")?.let(::tenths)).joinToString(" "),
                        when (h["on"]) { true -> "on"; false -> "off"; else -> null },
                        h.degrees("set")?.let { "set to $it°" }
                    ).joinToString(", ")
                }
            }
        )
    }
    return if (rooms.isEmpty()) null else PlanRooms(a.number("outside"), rooms)
}

private fun nextStep(n: Map<*, *>, now: HouseTime): String? {
    val at = houseTime(n["at"])?.takeIf { it.ms > now.ms } ?: return null
    val heat = n.degrees("heat")
    val time = at.at(now.copy(offsetMs = at.offsetMs))
    return when (SpanKind.of(n.text("is"))) {
        SpanKind.WARMING -> "Starts warming up" + (heat?.let { " to $it°" } ?: "") + " $time"
        SpanKind.LOW -> "Turned down" + (heat?.let { " to $it°" } ?: "") + " $time"
        SpanKind.DAY -> heat?.let { "$it° $time" }
        SpanKind.OFF -> "Off $time"
        else -> null
    }?.let { "Next: " + it.replaceFirstChar { c -> c.lowercase() } }
}

// Insights

private fun numbers(raw: Any?): List<Double?> = (raw as? List<*>).orEmpty().map { (it as? Number)?.toDouble()?.takeIf { n -> n.isFinite() } }

private fun readInsights(a: Map<*, *>, now: HouseTime, zoneNames: Map<String, String>): PlanInsights? {
    val version = a.number("version")
    /** Said only where it isn't the one running the heat, as on the day Autopilot changes over. */
    fun by(m: Map<*, *>): String? = m.number("by")?.takeIf { it != version }?.let { "by Autopilot ${it.toInt()}" }
    val changes = a.maps("changes").mapNotNull { c ->
        val at = houseTime(c["at"]) ?: return@mapNotNull null
        PlanChange(at.clock(), c.text("room")?.let { roomName(it, zoneNames) }, c.text("what") ?: return@mapNotNull null, listOfNotNull(c.text("why"), by(c)).joinToString(", ").ifEmpty { null })
    }
    val warmUps = a.maps("warmups").mapNotNull { w ->
        val starts = houseTime(w["starts"]) ?: return@mapNotNull null
        val ends = houseTime(w["ends"]) ?: return@mapNotNull null
        val reached = listOfNotNull(w.number("from")?.let(::tenths), w.number("to")?.let(::tenths)).joinToString(" to ")
        PlanWarmUp(roomName(w.text("room") ?: return@mapNotNull null, zoneNames), between(starts, ends), listOfNotNull(reached.ifEmpty { null }, w.degrees("goal")?.let { "goal $it°" }).joinToString(", "))
    }
    val predictions = a.maps("predictions").mapNotNull { p ->
        val off = p.number("off") ?: return@mapNotNull null
        val unit = p.text("unit") ?: return@mapNotNull null
        val number = if (off == floor(off)) "${off.toInt()}" else "%.1f".format(java.util.Locale.US, off)
        PlanPrediction(listOfNotNull(p.text("what") ?: return@mapNotNull null, by(p)).joinToString(", "), if (unit == "°") "$number°" else "$number $unit", p.number("of")?.toInt())
    }
    val power = a["power"] as? Map<*, *>
    val units = power?.maps("units").orEmpty().map { u ->
        PlanPowerUnit(
            name = "Outdoor unit" + (u.number("unit")?.let { " ${it.toInt()}" } ?: ""),
            rooms = (u["rooms"] as? List<*>).orEmpty().filterIsInstance<String>().joinToString(", ") { roomName(it, zoneNames) },
            nowKw = u.number("now"), todayKwh = u.number("today"), hours = numbers(u["hours"]), week = numbers(u["days"])
        )
    }
    val weekdays = (power?.get("dates") as? List<*>).orEmpty().map { d -> (d as? String)?.let { dayStart(it, 0) }?.format("EEE") ?: "" }
    return PlanInsights(a.number("changed")?.toInt() ?: changes.size, changes, warmUps, a.number("days")?.toInt(), predictions, units, weekdays)
}
