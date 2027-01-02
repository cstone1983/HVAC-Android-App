package com.example.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoMode
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.model.AutopilotConfig
import com.example.model.AutopilotDetail
import com.example.model.AutopilotPlanState
import com.example.model.PlanBlock
import com.example.model.PlanDay
import com.example.model.PlanKind
import com.example.model.PlanTabState
import com.example.model.autopilotDetail
import com.example.model.autopilotLabel
import com.example.model.autopilotPlan
import com.example.model.detailEntityIds
import com.example.ui.theme.LocalHvacTheme
import com.example.ui.theme.themedShape
import com.example.viewmodel.HvacViewModel

internal val PlanTeal = Color(0xFF14B8A6)
internal val PlanHome = Color(0xFF22C55E)
internal val PlanGray = Color(0xFF94A3B8)

/** Three days side by side from here up; one under the other on the Fold's cover screen. */
private val PLAN_COLUMNS_MIN_WIDTH = 620.dp

/** The name on the plan button and its pop-up, or null when there is no plan to open. */
internal val AutopilotConfig?.planButtonLabel: String?
    get() = this?.takeIf { !it.planEntityId.isNullOrBlank() }?.autopilotLabel

/** Opens the plan. Teal while Autopilot runs the heat, gray otherwise. */
@Composable
internal fun AutopilotPlanButton(label: String, running: Boolean, showText: Boolean, onClick: () -> Unit) {
    val color = if (running) PlanTeal else PlanGray
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        modifier = Modifier
            .clip(themedShape(8.dp))
            .background(color.copy(alpha = 0.12f))
            .border(1.dp, color.copy(alpha = 0.45f), themedShape(8.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 4.dp)
            .testTag("cc_autopilot_plan")
    ) {
        Icon(Icons.Default.AutoMode, contentDescription = "$label plan", tint = color, modifier = Modifier.size(18.dp))
        if (showText) {
            Text(
                "PLAN",
                fontSize = 11.sp,
                lineHeight = 14.sp,
                fontWeight = FontWeight.Black,
                letterSpacing = 1.sp,
                color = Color.White.copy(alpha = 0.85f),
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

/**
 * Autopilot's plan, opened from the button beside HEAT PUMPS (Chris, 2027-01-01): what the house is
 * doing and why, and since 94.0 tabs for the schedule by the hour, each room, and insights. It only shows
 * things. Closes itself when nobody touches it, a little later than the others, since it is read.
 */
@Composable
fun AutopilotPlanDialog(viewModel: HvacViewModel, onDismiss: () -> Unit) {
    val layoutConfig by viewModel.layoutConfig.collectAsStateWithLifecycle()
    val states by viewModel.entityStates.collectAsStateWithLifecycle()
    val clock = LocalInteractionClock.current
    val timeoutMs = (layoutConfig.popupTimeoutSeconds ?: 20).coerceAtLeast(60) * 1000L
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        clock.touch()
        while (true) {
            kotlinx.coroutines.delay(1_000L)
            // A plan that goes stale while it is open goes away too. Every 15 seconds is often enough.
            System.currentTimeMillis().let { if (it - nowMs >= 15_000L) nowMs = it }
            if (clock.idleMillis() >= timeoutMs) { onDismiss(); break }
        }
    }
    val config = layoutConfig.autopilot
    // Home Assistant reports something every second or so; only these few matter here.
    val sources = (listOfNotNull(config?.controlEntityId, config?.planEntityId) + config.detailEntityIds()).mapNotNull { id -> states[id]?.let { id to it } }.toMap()
    val zoneNames = remember(layoutConfig.zones) { layoutConfig.zones.associate { it.key to it.name } }
    val plan = remember(config, sources, nowMs, zoneNames) { autopilotPlan(config, sources, nowMs, zoneNames) }
    val detail = remember(config, sources, nowMs, zoneNames) { autopilotDetail(config, sources, nowMs, zoneNames) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        AutopilotPlanPanel(
            label = config.autopilotLabel,
            plan = plan,
            detail = detail,
            onClose = onDismiss,
            modifier = Modifier.padding(16.dp).touchesClock(clock)
        )
    }
}

@Composable
internal fun AutopilotPlanPanel(
    label: String,
    plan: AutopilotPlanState,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    detail: AutopilotDetail = AutopilotDetail(),
    openOn: PlanTab = PlanTab.NOW
) {
    var tab by remember { mutableStateOf(openOn) }
    // Each tab can be missing on its own. With Autopilot off, or nothing at all to show, one line is enough.
    val tabs = plan is AutopilotPlanState.Plan || (plan != AutopilotPlanState.NotRunning && detail.any)
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val columns = maxWidth >= PLAN_COLUMNS_MIN_WIDTH
        Column(
            Modifier
                .widthIn(max = if (tabs) 920.dp else 480.dp)
                .fillMaxWidth()
                .clip(themedShape(16.dp))
                .background(SettingsBackground)
                .border(1.dp, Color.White.copy(alpha = 0.12f), themedShape(16.dp))
                // The same height on every tab, so the tabs don't move under the finger.
                .then(if (tabs) Modifier.heightIn(max = if (columns) 680.dp else Dp.Infinity).fillMaxHeight() else Modifier)
                .testTag("autopilot_plan")
                .padding(start = 18.dp, end = 18.dp, top = 8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.AutoMode, contentDescription = null, tint = PlanTeal, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    label.uppercase(),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Black,
                    letterSpacing = 1.sp,
                    color = Color.White,
                    modifier = Modifier.weight(1f)
                )
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.size(48.dp).clip(CircleShape).clickable(onClick = onClose).testTag("autopilot_plan_close")
                ) {
                    Icon(Icons.Default.Close, contentDescription = "Close", tint = Color.White.copy(alpha = 0.7f))
                }
            }
            if (tabs) {
                PlanTabs(PlanTab.entries.map { it.label }, tab.ordinal, "autopilot_tab") { tab = PlanTab.entries[it] }
            }
            // The header and the tabs stay; only what is under them scrolls. Each tab starts at its top.
            key(tab) {
                Column(
                    Modifier
                        .then(if (tabs) Modifier.fillMaxHeight() else Modifier)
                        .verticalScroll(rememberScrollState())
                        .padding(bottom = 18.dp)
                ) {
                    when (if (tabs) tab else PlanTab.NOW) {
                        PlanTab.NOW -> when (plan) {
                            AutopilotPlanState.NotRunning -> Message("$label isn't running the heat right now")
                            AutopilotPlanState.NoPlan -> Message("No plan right now")
                            is AutopilotPlanState.Old -> Message("$label's plan is out of date", "It was last updated ${plan.written}.")
                            is AutopilotPlanState.Plan -> NowTab(label, plan, columns)
                        }
                        PlanTab.SCHEDULE -> TabBody(label, detail.schedule) { ScheduleTab(it, columns) }
                        // Until the rooms' own sensor is there, the plan's list of rooms that are off.
                        PlanTab.ROOMS -> if (detail.rooms == PlanTabState.Nothing && plan is AutopilotPlanState.Plan && plan.off.isNotEmpty()) RoomsOff(plan)
                            else TabBody(label, detail.rooms) { RoomsTab(it, columns) }
                        PlanTab.INSIGHTS -> TabBody(label, detail.insights) { InsightsTab(it, columns) }
                    }
                }
            }
        }
    }
}

@Composable
private fun <T> TabBody(label: String, state: PlanTabState<T>, content: @Composable (T) -> Unit) {
    when (state) {
        PlanTabState.Nothing -> Message("Nothing to show right now")
        PlanTabState.NotRunning -> Message("$label isn't running the heat right now")
        is PlanTabState.Old -> Message("This is out of date", "It was last updated ${state.written}.")
        is PlanTabState.Ready -> content(state.value)
    }
}

@Composable
private fun Message(text: String, more: String? = null) {
    Column(Modifier.padding(top = 10.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(text, fontSize = 18.sp, lineHeight = 24.sp, fontWeight = FontWeight.Medium, color = Color.White.copy(alpha = 0.85f))
        if (more != null) Text(more, fontSize = 15.sp, lineHeight = 20.sp, color = Color.White.copy(alpha = 0.6f))
    }
}

@Composable
private fun NowTab(label: String, plan: AutopilotPlanState.Plan, columns: Boolean) {
    plan.now?.let { now ->
        PlanHeading("RIGHT NOW", plan.version?.let { "$label $it is deciding" })
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .clip(themedShape(12.dp))
                .background(PlanTeal.copy(alpha = 0.10f))
                .padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(now.title, fontSize = 21.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                now.why?.let { Text(it, fontSize = 15.sp, lineHeight = 20.sp, color = Color.White.copy(alpha = 0.75f)) }
                now.next?.let {
                    Text("Next: $it", fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold, color = PlanTeal)
                }
            }
            now.downstairs?.let {
                Spacer(Modifier.width(8.dp))
                Column(horizontalAlignment = Alignment.End) {
                    Text("$it°", fontSize = 26.sp, lineHeight = 30.sp, fontWeight = FontWeight.Medium, color = Color.White)
                    Text("downstairs", fontSize = 12.sp, lineHeight = 14.sp, color = Color.White.copy(alpha = 0.5f))
                }
            }
        }
    }
    if (plan.days.isNotEmpty()) {
        val anyTemperature = plan.days.any { day -> day.blocks.any { it.downstairs != null } }
        PlanHeading(
            when (plan.days.size) { 1 -> "NEXT DAY"; 2 -> "NEXT TWO DAYS"; else -> "NEXT THREE DAYS" },
            right = if (anyTemperature) "temperatures are downstairs" else null
        )
        if (columns) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                plan.days.forEach { DayColumn(it, Modifier.weight(1f)) }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                plan.days.forEach { DayColumn(it, Modifier.fillMaxWidth()) }
            }
        }
    }
    plan.note?.let { PlanNote(it) }
}

@Composable
internal fun PlanNote(text: String) {
    Text(text, fontSize = 13.sp, lineHeight = 18.sp, color = Color.White.copy(alpha = 0.6f), modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 14.dp))
}

/** The Rooms tab while Autopilot sends no more than the rooms that are off. */
@Composable
private fun RoomsOff(plan: AutopilotPlanState.Plan) {
    if (plan.off.isNotEmpty()) {
        PlanHeading(if (plan.off.size == 1) "ROOM THAT'S OFF" else "ROOMS THAT ARE OFF")
        plan.off.forEach { room ->
            Text(
                buildAnnotatedString {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = Color.White)) { append(room.room) }
                    room.why?.let { append("  $it") }
                },
                fontSize = 15.sp,
                lineHeight = 20.sp,
                color = Color.White.copy(alpha = 0.7f),
                modifier = Modifier.padding(start = 4.dp, top = 2.dp, bottom = 2.dp)
            )
        }
    }
}

/** [right] says what the numbers under it are. */
@Composable
internal fun PlanHeading(text: String, right: String? = null) {
    Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 14.dp, bottom = 6.dp)) {
        Text(
            text,
            fontSize = 11.sp,
            lineHeight = 14.sp,
            fontWeight = FontWeight.Black,
            letterSpacing = 1.2.sp,
            color = Color.White.copy(alpha = 0.5f),
            modifier = Modifier.weight(1f)
        )
        if (right != null) Text(right, fontSize = 12.sp, lineHeight = 14.sp, color = Color.White.copy(alpha = 0.5f))
    }
}

@Composable
private fun DayColumn(day: PlanDay, modifier: Modifier) {
    Column(
        modifier = modifier
            .clip(themedShape(12.dp))
            .background(Color.White.copy(alpha = 0.04f))
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(day.label, fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Bold, color = Color.White, modifier = Modifier.weight(1f))
            day.date?.let { Text(it, fontSize = 12.sp, lineHeight = 16.sp, color = Color.White.copy(alpha = 0.5f)) }
        }
        day.blocks.forEach { BlockRow(it) }
    }
}

@Composable
private fun BlockRow(block: PlanBlock) {
    val color = when (block.kind) {
        PlanKind.ASLEEP -> NightColor
        PlanKind.WARMING -> LocalHvacTheme.current.heatColor
        PlanKind.HOME -> PlanHome
        PlanKind.EMPTY -> PlanGray
    }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(top = 6.dp)) {
        Box(Modifier.size(width = 4.dp, height = 34.dp).background(color, CircleShape))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    block.title,
                    fontSize = 15.sp,
                    lineHeight = 19.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (block.current) PlanTag("NOW", PlanTeal)
                if (block.expected) PlanTag("EXPECTED", PlanGray)
            }
            Text(block.time, fontSize = 13.sp, lineHeight = 17.sp, color = Color.White.copy(alpha = 0.6f))
        }
        block.downstairs?.let {
            Spacer(Modifier.width(8.dp))
            Text("$it°", fontSize = 18.sp, fontWeight = FontWeight.Medium, color = Color.White)
        }
    }
}

@Composable
internal fun PlanTag(text: String, color: Color) {
    Text(
        text,
        fontSize = 9.sp,
        lineHeight = 12.sp,
        fontWeight = FontWeight.Black,
        letterSpacing = 0.6.sp,
        color = color,
        maxLines = 1,
        softWrap = false,
        modifier = Modifier.background(color.copy(alpha = 0.16f), CircleShape).padding(horizontal = 6.dp, vertical = 1.dp)
    )
}
