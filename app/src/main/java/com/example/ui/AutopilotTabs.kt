package com.example.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.model.PlanInsights
import com.example.model.PlanPowerUnit
import com.example.model.PlanRoom
import com.example.model.PlanRooms
import com.example.model.PlanSchedule
import com.example.model.ScheduleDay
import com.example.model.ScheduleRoom
import com.example.model.ScheduleSpan
import com.example.model.SpanKind
import com.example.ui.theme.LocalHvacTheme
import com.example.ui.theme.themedShape
import kotlin.math.floor

internal enum class PlanTab(val label: String) { NOW("NOW"), SCHEDULE("SCHEDULE"), ROOMS("ROOMS"), INSIGHTS("INSIGHTS") }

/** Equal tabs across the top of the pop-up. Also picks the day on the Schedule tab. */
@Composable
internal fun PlanTabs(labels: List<String>, selected: Int, tag: String, modifier: Modifier = Modifier, onSelect: (Int) -> Unit) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier = modifier.fillMaxWidth().clip(themedShape(10.dp)).background(Color.White.copy(alpha = 0.05f)).padding(3.dp)
    ) {
        labels.forEachIndexed { i, label ->
            val on = i == selected
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 42.dp)
                    .clip(themedShape(8.dp))
                    .then(if (on) Modifier.background(PlanTeal.copy(alpha = 0.18f)).border(1.dp, PlanTeal.copy(alpha = 0.6f), themedShape(8.dp)) else Modifier)
                    .clickable(role = Role.Tab) { onSelect(i) }
                    .semantics { this.selected = on }
                    .testTag("${tag}_$i")
            ) {
                Text(
                    label,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    fontWeight = FontWeight.Black,
                    letterSpacing = 0.6.sp,
                    color = Color.White.copy(alpha = if (on) 1f else 0.6f),
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

// Schedule

/** See-through, since it can cross a number. */
private val NowLine = Color.White.copy(alpha = 0.6f)

@Composable
internal fun ScheduleTab(schedule: PlanSchedule, wide: Boolean) {
    val days = schedule.days
    var picked by remember { mutableIntStateOf(0) }
    val day = days.getOrNull(picked) ?: days.first()
    val labels = days.map { if (wide) "${it.label.uppercase()}  ${it.date.uppercase()}" else it.label.uppercase() }
    PlanTabs(labels, days.indexOf(day), "autopilot_day", Modifier.padding(top = 8.dp, bottom = if (wide) 10.dp else 0.dp)) { picked = it }
    // The tablets have no height to spare, and the room for the date on the tab.
    if (!wide) PlanHeading(day.date.uppercase(), "target temperatures")
    val first = floor((day.house + day.rooms.flatMap { it.spans }).minOfOrNull { it.from } ?: 0f).coerceIn(0f, 23f).toInt()
    val targets = day.rooms.flatMap { it.spans }.mapNotNull { it.target }
    val scale = TargetScale(targets.minOrNull() ?: 0, targets.maxOrNull() ?: 0)
    if (wide) AcrossTheDay(day, first, scale) else DownTheDay(day, first, scale)
    Legend(day)
    if (day.warmUps.isNotEmpty()) {
        PlanHeading(if (day.warmUps.size == 1) "WARM-UP" else "WARM-UPS")
        day.warmUps.chunked(if (wide) 2 else 1).forEach { row ->
            Row(Modifier.padding(start = 4.dp)) {
                row.forEach { Text(it, fontSize = 15.sp, lineHeight = 21.sp, color = Color.White.copy(alpha = 0.75f), modifier = Modifier.weight(1f)) }
                if (wide && row.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
    schedule.note?.let { PlanNote(it) }
}

/** Cooler targets are blue and warmer ones green, like asleep and home. */
private class TargetScale(private val low: Int, private val high: Int) {
    fun color(target: Int): Color = if (high <= low) PlanHome else lerp(NightColor, PlanHome, (target - low).toFloat() / (high - low))
}

@Composable
private fun spanColor(span: ScheduleSpan, scale: TargetScale): Color = when (span.kind) {
    SpanKind.HOME -> PlanHome.copy(alpha = if (span.expected) 0.2f else 0.45f)
    SpanKind.ASLEEP -> NightColor.copy(alpha = if (span.expected) 0.2f else 0.45f)
    SpanKind.EMPTY -> PlanGray.copy(alpha = if (span.expected) 0.18f else 0.4f)
    SpanKind.DAY, SpanKind.LOW -> span.target?.let { scale.color(it).copy(alpha = 0.32f) } ?: PlanGray.copy(alpha = 0.3f)
    SpanKind.WARMING -> LocalHvacTheme.current.heatColor.copy(alpha = if (span.expected) 0.4f else 0.9f)
    SpanKind.OFF -> Color.White.copy(alpha = 0.05f)
    SpanKind.LATER -> Color.White.copy(alpha = 0.10f)
}

/** What can stand in a span, longest first; the first one that fits does. */
private fun spanTexts(span: ScheduleSpan, below: Int?): List<String> = when (span.kind) {
    SpanKind.HOME, SpanKind.ASLEEP, SpanKind.EMPTY -> listOfNotNull(if (span.expected) "${span.kind.word}, expected" else null, span.kind.word)
    SpanKind.DAY, SpanKind.LOW, SpanKind.WARMING -> listOfNotNull(span.target?.toString())
    SpanKind.OFF -> listOfNotNull(below?.let { "off, heated only below $it°" }, "off")
    SpanKind.LATER -> listOf("not planned yet", "later")
}

@Composable
private fun SpanBox(span: ScheduleSpan, scale: TargetScale, room: Dp, modifier: Modifier, below: Int? = null) {
    // None where it would be cut; the warm-ups are in words below.
    val text = spanTexts(span, below).firstOrNull { room >= (it.length * 7 + 4).dp }
    Box(modifier.padding(0.5.dp).clip(themedShape(4.dp)).background(spanColor(span, scale)), contentAlignment = Alignment.Center) {
        if (text != null) {
            Text(
                text,
                fontSize = if (span.target != null) 13.sp else 11.sp,
                lineHeight = 15.sp,
                letterSpacing = 0.2.sp,
                fontWeight = if (span.target != null) FontWeight.Bold else FontWeight.Medium,
                color = Color.White.copy(alpha = if (span.kind == SpanKind.OFF || span.kind == SpanKind.LATER) 0.5f else 0.95f),
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

private fun hourName(hour: Int): String = "${(hour + 11) % 12 + 1} ${if (hour % 24 < 12) "AM" else "PM"}"

/** Tablets: a row for each room, the hours from left to right. */
@Composable
private fun AcrossTheDay(day: ScheduleDay, first: Int, scale: TargetScale) {
    val names = 92.dp
    BoxWithConstraints(Modifier.fillMaxWidth().testTag("autopilot_schedule")) {
        val hour = (maxWidth - names) / (24 - first).toFloat()
        // A name needs about 42 dp.
        val step = listOf(1, 2, 3, 4).first { hour * it.toFloat() >= 42.dp || it == 4 }
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Box(Modifier.fillMaxWidth().height(16.dp)) {
                (first until 24 step step).forEach { h ->
                    Text(hourName(h), fontSize = 11.sp, lineHeight = 14.sp, color = Color.White.copy(alpha = 0.5f), maxLines = 1, softWrap = false, modifier = Modifier.offset(x = names + hour * (h - first).toFloat()))
                }
            }
            (listOf(ScheduleRoom("House", day.house)) + day.rooms).forEach { (name, spans, below) ->
                Row(Modifier.fillMaxWidth().height(if (name == "House") 24.dp else 32.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(name, fontSize = 13.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold, color = Color.White.copy(alpha = if (name == "House") 0.6f else 0.95f), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.width(names).padding(start = 4.dp, end = 4.dp))
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                        spans.forEach { s ->
                            SpanBox(s, scale, hour * (s.to - s.from), Modifier.offset(x = hour * (s.from - first)).width(hour * (s.to - s.from)).fillMaxHeight(), below)
                        }
                    }
                }
            }
        }
        day.nowHour?.takeIf { it >= first }?.let {
            Box(Modifier.offset(x = names + hour * (it - first) - 1.dp, y = 16.dp).width(2.dp).height(nowLineHeight(day)).background(NowLine))
        }
    }
}

private fun nowLineHeight(day: ScheduleDay): Dp = 27.dp + 35.dp * day.rooms.size.toFloat()

/** The Fold's cover screen: a column for each room, the hours from top to bottom. The narrow bar on the left is the house. */
@Composable
private fun DownTheDay(day: ScheduleDay, first: Int, scale: TargetScale) {
    val hour = 26.dp
    val times = 42.dp
    val house = 8.dp
    Column(Modifier.testTag("autopilot_schedule")) {
        Row(Modifier.fillMaxWidth().padding(start = times + house + 2.dp, bottom = 4.dp), verticalAlignment = Alignment.Bottom) {
            day.rooms.forEach {
                Text(it.name, fontSize = 9.5.sp, lineHeight = 12.sp, letterSpacing = 0.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, color = Color.White.copy(alpha = 0.9f), maxLines = 2, modifier = Modifier.weight(1f))
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth().height(hour * (24 - first).toFloat())) {
            val column = (maxWidth - times - house - 2.dp) / day.rooms.size.coerceAtLeast(1).toFloat()
            (first until 24).forEach { h ->
                Text(hourName(h), fontSize = 10.5.sp, lineHeight = 13.sp, letterSpacing = 0.sp, color = Color.White.copy(alpha = 0.5f), maxLines = 1, softWrap = false, modifier = Modifier.offset(y = hour * (h - first).toFloat()))
            }
            day.house.forEach { s ->
                Box(Modifier.offset(x = times, y = hour * (s.from - first)).width(house).height(hour * (s.to - s.from)).padding(1.dp).background(spanColor(s, scale), CircleShape))
            }
            day.rooms.forEachIndexed { i, room ->
                room.spans.forEach { s ->
                    val tall = hour * (s.to - s.from)
                    // Turned on its side there is room for a word only when it is tall enough, and it must fit the width.
                    SpanBox(s, scale, if (tall >= 15.dp) column else 0.dp, Modifier.offset(x = times + house + 2.dp + column * i.toFloat(), y = hour * (s.from - first)).width(column).height(tall))
                }
            }
            day.nowHour?.takeIf { it >= first }?.let {
                Box(Modifier.offset(x = times, y = hour * (it - first) - 1.dp).fillMaxWidth().padding(end = times).height(2.dp).background(NowLine))
            }
        }
    }
}

@Composable
private fun Legend(day: ScheduleDay) {
    val kinds = (day.house + day.rooms.flatMap { it.spans }).map { it.kind }.toSet()
    val items = buildList {
        if (SpanKind.HOME in kinds) add("Home" to PlanHome)
        if (SpanKind.ASLEEP in kinds) add("Asleep" to NightColor)
        if (SpanKind.EMPTY in kinds) add("Empty" to PlanGray)
        if (SpanKind.WARMING in kinds) add("Warming up" to LocalHvacTheme.current.heatColor)
        if (day.nowHour != null) add("Now" to Color.White)
    }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(start = 4.dp, top = 8.dp)) {
        items.forEach { (word, color) ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Box(Modifier.size(8.dp).background(color, CircleShape))
                Text(word, fontSize = 11.sp, lineHeight = 14.sp, letterSpacing = 0.sp, color = Color.White.copy(alpha = 0.6f), maxLines = 1, softWrap = false)
            }
        }
    }
}

// Rooms

@Composable
internal fun RoomsTab(rooms: PlanRooms, wide: Boolean) {
    val across = if (wide) 3 else 1
    Spacer(Modifier.height(10.dp))
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        rooms.rooms.chunked(across).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                row.forEach { RoomCard(it, Modifier.weight(1f).fillMaxHeight()) }
                repeat(across - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
    rooms.outside?.let { PlanNote("${degrees(it)} outside") }
}

private fun degrees(v: Double): String = "%.1f°".format(java.util.Locale.US, v)

@Composable
private fun RoomCard(room: PlanRoom, modifier: Modifier) {
    val heat = LocalHvacTheme.current.heatColor
    Column(modifier.clip(themedShape(12.dp)).background(Color.White.copy(alpha = 0.04f)).padding(horizontal = 12.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(room.name, fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Bold, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            when {
                room.on == null -> Unit
                !room.on -> PlanTag("OFF", PlanGray)
                room.warming -> PlanTag("WARMING UP", heat)
                else -> PlanTag("ON", PlanHome)
            }
        }
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 2.dp)) {
            Text(room.temperature?.let(::degrees) ?: "--", fontSize = 26.sp, lineHeight = 32.sp, fontWeight = FontWeight.Medium, color = Color.White)
            room.target?.let { Text(it, fontSize = 14.sp, lineHeight = 24.sp, color = Color.White.copy(alpha = 0.75f)) }
        }
        room.why?.let { Text(it, fontSize = 13.sp, lineHeight = 18.sp, color = Color.White.copy(alpha = 0.7f), modifier = Modifier.padding(top = 2.dp)) }
        room.next?.let { Text(it, fontSize = 13.sp, lineHeight = 18.sp, color = PlanTeal, modifier = Modifier.padding(top = 2.dp)) }
        room.heads.forEach { Text(it, fontSize = 12.sp, lineHeight = 17.sp, color = Color.White.copy(alpha = 0.5f), modifier = Modifier.padding(top = 2.dp)) }
    }
}

// Insights

@Composable
internal fun InsightsTab(insights: PlanInsights, wide: Boolean) {
    if (wide) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(Modifier.weight(1f)) { Changes(insights) }
            Column(Modifier.weight(1f)) { Predictions(insights); WarmUps(insights) }
            Column(Modifier.weight(1.1f)) { Power(insights) }
        }
    } else {
        Changes(insights)
        Predictions(insights)
        WarmUps(insights)
        Power(insights)
    }
}

@Composable
private fun Panel(content: @Composable () -> Unit) {
    Column(
        verticalArrangement = Arrangement.spacedBy(9.dp),
        modifier = Modifier.fillMaxWidth().clip(themedShape(12.dp)).background(Color.White.copy(alpha = 0.04f)).padding(horizontal = 12.dp, vertical = 10.dp)
    ) { content() }
}

@Composable
private fun Strong(text: String, modifier: Modifier = Modifier) =
    Text(text, fontSize = 14.sp, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold, color = Color.White, modifier = modifier)

@Composable
private fun Quiet(text: String, modifier: Modifier = Modifier) =
    Text(text, fontSize = 13.sp, lineHeight = 18.sp, color = Color.White.copy(alpha = 0.6f), modifier = modifier)

/** Keeps "10:05 AM" on one line. */
private fun String.unbroken() = replace(' ', '\u00A0')

@Composable
private fun Changes(insights: PlanInsights) {
    PlanHeading("CHANGED TODAY", if (insights.changed > insights.changes.size) "newest ${insights.changes.size} of ${insights.changed}" else null)
    Panel {
        if (insights.changes.isEmpty()) Quiet("Nothing yet today")
        insights.changes.forEach { c ->
            Row {
                Text(c.time, fontSize = 12.sp, lineHeight = 19.sp, letterSpacing = 0.sp, color = PlanTeal, maxLines = 1, softWrap = false, modifier = Modifier.width(60.dp))
                Column(Modifier.weight(1f)) {
                    Strong(listOfNotNull(c.room, c.what).joinToString(": "))
                    c.why?.let { Quiet(it) }
                }
            }
        }
    }
}

@Composable
private fun Predictions(insights: PlanInsights) {
    PlanHeading("USUALLY OFF BY", insights.days?.let { "last $it days" })
    Panel {
        if (insights.predictions.isEmpty()) Quiet("Nothing to compare yet")
        insights.predictions.forEach { p ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Strong(p.what)
                    p.compared?.let { Quiet("$it compared") }
                }
                Spacer(Modifier.width(8.dp))
                Text(p.off.unbroken(), fontSize = 18.sp, lineHeight = 22.sp, fontWeight = FontWeight.Medium, color = Color.White, maxLines = 1, softWrap = false)
            }
        }
    }
}

@Composable
private fun WarmUps(insights: PlanInsights) {
    if (insights.warmUps.isEmpty()) return
    PlanHeading("WARM-UPS TODAY")
    Panel {
        insights.warmUps.forEach { w ->
            Column {
                Strong(w.room)
                Quiet("${w.time.unbroken()}, ${w.result}")
            }
        }
    }
}

@Composable
private fun Power(insights: PlanInsights) {
    fun total(of: (PlanPowerUnit) -> Double?) = insights.units.map(of).takeIf { l -> l.isNotEmpty() && l.none { it == null } }?.sumOf { it!! }
    PlanHeading("POWER")
    Panel {
        if (insights.units.isEmpty()) Quiet("No power readings yet today")
        if (insights.units.size > 1) Row {
            Strong("Both units", Modifier.weight(1f))
            Strong("${amount(total { it.nowKw })} kW now, ${amount(total { it.todayKwh })} kWh today".unbroken())
        }
        insights.units.forEach { u ->
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row {
                    Strong(u.name, Modifier.weight(1f))
                    Quiet("${amount(u.nowKw)} kW now, ${amount(u.todayKwh)} kWh today".unbroken())
                }
                if (u.rooms.isNotEmpty()) Text(u.rooms, fontSize = 12.sp, lineHeight = 16.sp, color = Color.White.copy(alpha = 0.5f))
                if (u.hours.any { it != null }) Bars(u.hours, listOf("12 AM", "6 AM", "12 PM", "6 PM"), numbers = false)
                if (u.week.any { it != null }) Bars(u.week, insights.weekdays, numbers = true)
            }
        }
        if (insights.units.isNotEmpty()) Text("kWh by the hour today, then by the day", fontSize = 11.sp, lineHeight = 15.sp, color = Color.White.copy(alpha = 0.5f))
    }
}

private fun amount(v: Double?): String = v?.let { "%.1f".format(java.util.Locale.US, it) } ?: "--"

/** Bars from zero, with [under] spread evenly below. A gap is a reading that isn't there. */
@Composable
private fun Bars(values: List<Double?>, under: List<String>, numbers: Boolean) {
    val top = values.filterNotNull().maxOrNull()?.takeIf { it > 0 } ?: 1.0
    Column(Modifier.padding(top = 4.dp)) {
        Row(Modifier.fillMaxWidth().height(if (numbers) 44.dp else 30.dp), verticalAlignment = Alignment.Bottom) {
            values.forEach { v ->
                Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.Bottom, horizontalAlignment = Alignment.CenterHorizontally) {
                    if (numbers) Small(v?.let { Math.round(it).toString() } ?: "--")
                    Box(Modifier.fillMaxWidth().padding(horizontal = if (numbers) 5.dp else 1.dp).height(((v ?: 0.0) / top * 28).toFloat().dp).background(NightColor.copy(alpha = 0.75f), themedShape(2.dp)))
                }
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(Color.White.copy(alpha = 0.15f)))
        Row(Modifier.fillMaxWidth()) {
            under.forEach { Box(Modifier.weight(1f), contentAlignment = if (numbers) Alignment.Center else Alignment.CenterStart) { Small(it) } }
        }
    }
}

@Composable
private fun Small(text: String) =
    Text(text, fontSize = 10.sp, lineHeight = 13.sp, letterSpacing = 0.sp, color = Color.White.copy(alpha = 0.55f), maxLines = 1, softWrap = false)
