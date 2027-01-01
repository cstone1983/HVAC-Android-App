package com.example.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AcUnit
import androidx.compose.material.icons.filled.Air
import androidx.compose.material.icons.filled.Bed
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Thermostat
import androidx.compose.material.icons.filled.Thunderstorm
import androidx.compose.material.icons.filled.Umbrella
import androidx.compose.material.icons.filled.WaterDrop
import androidx.compose.material.icons.filled.WbSunny
import androidx.compose.material.icons.filled.Weekend
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.model.ClimateZone
import com.example.ui.theme.LocalHvacTheme
import com.example.ui.theme.colorForMode
import com.example.ui.theme.hvacActiveBorderAlphaColor
import com.example.ui.theme.hvacActiveCardBgColor
import com.example.ui.theme.hvacBorderAlphaColor
import com.example.ui.theme.hvacCardBgColor
import com.example.ui.theme.hvacCardShape
import com.example.ui.theme.tintForMode
import com.example.viewmodel.HvacUiState
import com.example.viewmodel.HvacViewModel

/**
 * The wall-panel home screen: a command center for the house rather than a thermostat page.
 *
 * Built around one question someone walking past should be able to answer from across the room:
 * is the house okay? The heat pumps stay the main subject and get most of the screen; the alarm
 * and what the house is doing sit beside them; the controls that are changed a few times a day
 * move to a strip along the bottom.
 *
 * Agreed with Chris through eight mockups on 2026-10-17. The decisions that look arbitrary are
 * deliberate, and each was argued for:
 *
 *  - **Nothing is said twice.** The top bar carries only time and weather, because people, doors,
 *    alarm and energy each have a card of their own. An earlier draft repeated them up there and
 *    was rejected for it.
 *  - **The room sensor is the big number,** with the head's own reading beneath it. The heads
 *    measure their return air and read 1–4° warm against the room; showing both, labelled, means
 *    nobody has to guess which one they are looking at.
 *  - **No per-sensor alarm list.** Status and the two arm buttons only; the alarm tab has the rest.
 *  - **No Goodnight / House Off buttons** here.
 *
 * Three sizes of the same screen — see [CommandLayout] and [commandCenterLayout]. The wall
 * tablets get [CommandLayout.WIDE]; the Fold gets a smaller copy of it on the inner screen and a
 * single scrolling column on the cover screen. `homeStatus.commandCenter` turns all of it off
 * over the air, and `homeStatus.phoneCommandCenter` just the phone's.
 *
 * [height] is the height to fill, for the sizes that fit on one screen; the cover screen
 * scrolls and ignores it.
 */
@Composable
fun CommandCenterHome(
    state: HvacUiState.Success,
    viewModel: HvacViewModel,
    layout: CommandLayout,
    height: Dp,
    onZoneClick: (ClimateZone) -> Unit,
    modifier: Modifier = Modifier
) {
    if (layout == CommandLayout.NARROW) {
        NarrowCommandCenter(state, viewModel, onZoneClick, modifier)
        return
    }
    val medium = layout == CommandLayout.MEDIUM
    var showSettings by remember { mutableStateOf(false) }
    if (showSettings) HeatPumpSettingsDialog(state, viewModel, onDismiss = { showSettings = false })
    var showPlan by remember { mutableStateOf(false) }
    if (showPlan) AutopilotPlanDialog(viewModel, onDismiss = { showPlan = false })
    val layoutConfig by viewModel.layoutConfig.collectAsStateWithLifecycle()
    val openSettings: (() -> Unit)? = if (layoutConfig.hvacSettings != null) ({ showSettings = true }) else null
    Column(
        modifier = modifier
            .fillMaxWidth()
            // The inner screen turned sideways is shorter than the six cards need. Below this
            // the page scrolls rather than squeezing the numbers.
            .height(if (medium) height.coerceAtLeast(480.dp) else height)
            .testTag("command_center"),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        CommandTopBar(viewModel)

        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
            ) {
                ZonesHeader(
                    state, openSettings,
                    planLabel = layoutConfig.autopilot.planButtonLabel,
                    onOpenPlan = { showPlan = true }
                )
                Spacer(Modifier.height(6.dp))
                ZoneGrid(
                    zones = state.zones,
                    autopilot = { autopilotMark(it, state.globalSettings.autopilotOn, layoutConfig.autopilot) },
                    onZoneClick = onZoneClick,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                )
                Spacer(Modifier.height(6.dp))
                OtherRoomsAndAlerts(state, viewModel)
            }

            Column(
                modifier = Modifier
                    .width(if (medium) 190.dp else 220.dp)
                    .fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // The existing card, unchanged: it already carries the exit and entry
                // countdowns, CANCEL, and DISARM through the keypad.
                HomeAlarmCard(viewModel = viewModel, modifier = Modifier.fillMaxWidth())
                EnergyAndPeopleCard(
                    viewModel = viewModel,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                )
            }
        }

        ControlStrip(state = state, viewModel = viewModel, layout = layout)
    }
}

/**
 * The Fold's cover screen: one column, read top to bottom, sized to fit without scrolling.
 *
 * Layout C of three mockups (2026-10-17): the alarm on one line at the top, because on a phone
 * it is what you check on the way out or in; then one row per heat pump, scanned down like a
 * list of thermostats; energy and people on one small card; the controls at the bottom, where
 * Chris likes them, on three rows since Autopilot made house mode five buttons. It still scrolls if the screen is shorter than this.
 */
@Composable
private fun NarrowCommandCenter(
    state: HvacUiState.Success,
    viewModel: HvacViewModel,
    onZoneClick: (ClimateZone) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .testTag("command_center"),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        CommandTopBar(viewModel, outlookDays = 0)
        val layoutConfig by viewModel.layoutConfig.collectAsStateWithLifecycle()
        var showSettings by remember { mutableStateOf(false) }
        if (showSettings) HeatPumpSettingsDialog(state, viewModel, onDismiss = { showSettings = false })
        var showPlan by remember { mutableStateOf(false) }
        if (showPlan) AutopilotPlanDialog(viewModel, onDismiss = { showPlan = false })
        HomeAlertStrip(viewModel = viewModel, homeStatus = layoutConfig.homeStatus)
        HomeAlarmCard(viewModel = viewModel, slim = true, modifier = Modifier.fillMaxWidth())
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            ZonesHeader(
                state, if (layoutConfig.hvacSettings != null) ({ showSettings = true }) else null,
                planLabel = layoutConfig.autopilot.planButtonLabel,
                onOpenPlan = { showPlan = true },
                narrow = true
            )
            state.zones.forEach { zone ->
                CommandZoneRow(
                    zone = zone,
                    autopilot = autopilotMark(zone, state.globalSettings.autopilotOn, layoutConfig.autopilot),
                    onClick = { onZoneClick(zone) }
                )
            }
            OtherRoomsLine(state, viewModel)
        }
        // The theme's 24 sp lines around 8.5 to 10 sp labels cost more height here than the third
        // row of controls does. Closer lines keep all three on the screen without scrolling.
        androidx.compose.material3.ProvideTextStyle(androidx.compose.ui.text.TextStyle(lineHeight = 1.2.em)) {
            EnergyAndPeopleStrip(viewModel)
            ControlStrip(state = state, viewModel = viewModel, layout = CommandLayout.NARROW)
        }
    }
}

/**
 * One heat pump as one line, for the cover screen. The same colour language as the cards — mode
 * tint, red edge off schedule, glow only while running — with the room reading still the big
 * number, the head and target stacked on the right, and HOLD spelled out because there is room.
 */
@Composable
private fun CommandZoneRow(zone: ClimateZone, autopilot: AutopilotMark?, onClick: () -> Unit) {
    val theme = LocalHvacTheme.current
    val activeColor = theme.colorForMode(zone.currentHvacMode)
    val modeTint = theme.tintForMode(zone.currentHvacMode)
    val pulse = rememberInfiniteTransition(label = "cc_row")
    val glow by pulse.animateFloat(
        initialValue = 0.05f,
        targetValue = if (zone.isCalling) 0.22f else 0.05f,
        animationSpec = infiniteRepeatable(tween(3000, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "cc_row_glow"
    )

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .autopilotStar(autopilot, theme.bgStart)
            .clickable { onClick() }
            .testTag("cc_zone_${zone.key}")
            .drawBehind {
                if (zone.isCalling) {
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(activeColor.copy(alpha = glow), Color.Transparent),
                            center = androidx.compose.ui.geometry.Offset(size.width * 0.75f, size.height * 0.5f),
                            radius = size.width * 0.35f
                        )
                    )
                }
            },
        colors = CardDefaults.cardColors(
            containerColor = modeTint?.let { hvacActiveCardBgColor(it) } ?: hvacCardBgColor()
        ),
        border = zoneBorder(
            autopilot,
            when {
                zone.overrideOn || !zone.autoOn -> hvacActiveBorderAlphaColor(theme.boostColor)
                modeTint != null -> hvacActiveBorderAlphaColor(modeTint)
                else -> hvacBorderAlphaColor()
            }
        ),
        shape = hvacCardShape(10)
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = zoneIcon(zone.key),
                contentDescription = null,
                tint = activeColor,
                modifier = Modifier.size(16.dp)
            )
            Spacer(Modifier.width(8.dp))
            val heads = zone.headStatuses
            Column(modifier = Modifier.weight(1f)) {
                // Three lines in a 48 dp row (Main Level, one per head) need tighter lines than
                // the theme's 24 sp.
                androidx.compose.material3.ProvideTextStyle(
                    androidx.compose.ui.text.TextStyle(
                        lineHeight = if (heads != null) 1.2.em else androidx.compose.ui.unit.TextUnit.Unspecified
                    )
                ) {
                Text(
                    text = zone.name,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (heads != null) {
                        HeadStatusLine(heads.first(), fontSize = 10.sp, lowercase = true)
                    } else Text(
                        text = zone.statusLabel.lowercase(),
                        fontSize = 10.sp,
                        color = if (zone.isCalling) activeColor else Color.White.copy(alpha = 0.5f),
                        maxLines = 1
                    )
                    if (!zone.autoOn) {
                        Text(" · ", fontSize = 10.sp, color = Color.White.copy(alpha = 0.35f))
                        Text("hold", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = Color(0xFFF08A8A))
                    }
                    if (zone.overrideOn) {
                        Spacer(Modifier.width(4.dp))
                        Icon(
                            Icons.Default.Shield,
                            contentDescription = "Override active",
                            tint = theme.boostColor,
                            modifier = Modifier.size(10.dp)
                        )
                    }
                }
                heads?.drop(1)?.forEach { HeadStatusLine(it, fontSize = 10.sp, lowercase = true) }
                }
            }
            // Fixed widths from here on, so the numbers line up down the list.
            Box(modifier = Modifier.width(44.dp)) {
                zone.roomHumidity?.let { humidity ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.WaterDrop, contentDescription = "Humidity", tint = HumidityColor, modifier = Modifier.size(11.dp))
                        Text("${humidity.toInt()}%", fontSize = 11.sp, color = HumidityColor)
                    }
                }
            }
            val room = zone.roomTemp
            Icon(
                imageVector = when {
                    room == null -> Icons.Default.Air
                    zone.roomIsThermostat -> Icons.Default.Thermostat
                    else -> Icons.Default.Home
                },
                contentDescription = when {
                    room == null -> "Head reading"
                    zone.roomIsThermostat -> "Thermostat reading"
                    else -> "Room sensor"
                },
                tint = if (room == null) Color.White.copy(alpha = 0.55f) else RoomColor,
                modifier = Modifier.size(13.dp)
            )
            Spacer(Modifier.width(3.dp))
            Text(
                text = room?.let { roomTempHero(it) }
                    ?: androidx.compose.ui.text.AnnotatedString(zone.headTemp?.let { "${it.toInt()}°" } ?: "--°"),
                fontSize = 24.sp,
                fontWeight = FontWeight.Light,
                letterSpacing = (-0.8).sp,
                color = Color.White,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.width(54.dp)
            )
            val roomChange = rememberRoomTempChange(zone.key, room)
            Column(horizontalAlignment = Alignment.End, modifier = Modifier.width(58.dp)) {
                if (LocalPendingSetpoints.current.containsKey(zone.key)) {
                    // Above SET, in place of the head reading, for the few seconds it shows.
                    SetpointStatusLine(
                        zone.key,
                        fontSize = 10.sp,
                        modifier = Modifier.wrapContentWidth(Alignment.End, unbounded = true)
                    )
                } else if (roomChange != null) {
                    RoomTempChange(roomChange, fontSize = 11.sp)
                } else if (room != null) {
                    Text(
                        text = "head ${zone.headTemp?.toInt()?.let { "$it°" } ?: "--"}",
                        fontSize = 10.sp,
                        color = Color.White.copy(alpha = 0.55f),
                        maxLines = 1
                    )
                }
                // No room for the condition's name here; an amber SET says one is changing the target.
                // Empty while the zone is off, so the head reading above stays where it is.
                Text(
                    text = zone.setLabel,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Black,
                    letterSpacing = 0.6.sp,
                    color = when {
                        zone.conditionLabel != null -> ConditionOnColor
                        zone.isCalling -> activeColor
                        else -> Color.White.copy(alpha = 0.6f)
                    },
                    maxLines = 1
                )
            }
        }
    }
}

private fun zoneIcon(key: String): ImageVector = when (key) {
    "main_level" -> Icons.Default.Weekend
    "bedroom_1", "bedroom_2" -> Icons.Default.Bed
    "basement" -> Icons.Default.AcUnit
    else -> Icons.Default.Person
}

/** The three sizes of the command center. */
enum class CommandLayout {
    /** The wall tablets: zones beside a right column, controls in one row. */
    WIDE,

    /** The Fold's inner screen: the tablet layout, smaller, with the controls on two rows. */
    MEDIUM,

    /** The Fold's cover screen: one column, alarm first, one row per heat pump. */
    NARROW
}

/**
 * Which command center this screen gets, or null for the previous layout.
 *
 * Wall panels get it only on a wide landscape window, tall enough that six zones stay readable —
 * a panel stood on end keeps the old layout. A device in Phone mode always gets it, sized by the
 * window's width, so unfolding and folding the Fold just swaps the size.
 */
fun commandCenterLayout(
    enabled: Boolean?,
    phoneEnabled: Boolean?,
    isLandscape: Boolean,
    phone: Boolean,
    widthDp: Int,
    heightDp: Int
): CommandLayout? = when {
    enabled == false -> null
    isLandscape && widthDp >= 840 && heightDp >= 520 -> CommandLayout.WIDE
    !phone || phoneEnabled == false -> null
    widthDp >= 600 -> CommandLayout.MEDIUM
    else -> CommandLayout.NARROW
}

/** Whether a wall panel's home tab gets the command center — the wide one, beside the side rail. */
fun useCommandCenter(enabled: Boolean?, isLandscape: Boolean, widthDp: Int, heightDp: Int): Boolean =
    commandCenterLayout(enabled, null, isLandscape, false, widthDp, heightDp) == CommandLayout.WIDE

// -------------------------------------------------------------------------------------------
// Top bar
// -------------------------------------------------------------------------------------------

@Composable
private fun CommandTopBar(viewModel: HvacViewModel, outlookDays: Int = 3) {
    val weather by viewModel.weatherState.collectAsStateWithLifecycle()
    val entityStates by viewModel.entityStates.collectAsStateWithLifecycle()
    val layoutConfig by viewModel.layoutConfig.collectAsStateWithLifecycle()

    // The forecast was only ever fetched by the portrait weather card, which the wall panels
    // never draw. Ask for it here too, once, if nothing has arrived yet.
    LaunchedEffect(Unit) {
        if (weather.days.isEmpty()) viewModel.fetchWeather()
    }

    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            nowMs = System.currentTimeMillis()
            // Wake on the minute rather than every second: the clock shows minutes, and a
            // wall panel that never sleeps has no business recomposing sixty times a minute.
            kotlinx.coroutines.delay(60_000L - (System.currentTimeMillis() % 60_000L))
        }
    }

    val outdoor = layoutConfig.homeStatus?.outdoorTempEntityId
        ?.let { entityStates[it]?.state?.toDoubleOrNull() }
    val today = weather.days.firstOrNull()

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(40.dp)
            .background(hvacCardBgColor(), hvacCardShape(10))
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = java.text.SimpleDateFormat("EEE h:mm a", java.util.Locale.US).format(java.util.Date(nowMs)),
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            color = Color.White
        )
        Box(Modifier.width(1.dp).height(18.dp).background(Color.White.copy(alpha = 0.1f)))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(
                imageVector = weatherIcon(today?.iconName),
                contentDescription = null,
                tint = Color.White.copy(alpha = 0.6f),
                modifier = Modifier.size(16.dp)
            )
            Text(
                text = buildString {
                    append(outdoor?.let { "${it.toInt()}° outside" } ?: "--° outside")
                    today?.condition?.takeIf { it.isNotBlank() }?.let { append(" · ${it.lowercase()}") }
                },
                fontSize = 13.sp,
                color = Color.White.copy(alpha = 0.85f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.weight(1f))
        weather.days.drop(1).take(outlookDays).forEach { day ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = shortWeekday(day.dateString, day.dayLabel),
                    fontSize = 12.sp,
                    color = Color.White.copy(alpha = 0.55f)
                )
                Icon(
                    imageVector = weatherIcon(day.iconName),
                    contentDescription = day.condition,
                    tint = Color.White.copy(alpha = 0.55f),
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = "${day.avgHighTemp.toInt()}°",
                    fontSize = 12.sp,
                    color = Color.White.copy(alpha = 0.7f)
                )
            }
        }
    }
}

/** "Sun" from "2026-10-18". The forecast labels tomorrow "TOMORROW", which truncated to "Tom". */
private fun shortWeekday(date: String, fallback: String): String = try {
    val parsed = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).parse(date)
    java.text.SimpleDateFormat("EEE", java.util.Locale.US).format(parsed!!)
} catch (e: Exception) {
    fallback.take(3).lowercase().replaceFirstChar { it.uppercase() }
}

private fun weatherIcon(name: String?): ImageVector = when (name?.lowercase()) {
    "sunny", "clear" -> Icons.Default.WbSunny
    "rainy", "rain", "showers" -> Icons.Default.Umbrella
    "stormy", "storm" -> Icons.Default.Thunderstorm
    "snowy", "snow" -> Icons.Default.AcUnit
    else -> Icons.Default.Cloud
}

// -------------------------------------------------------------------------------------------
// Heat pumps
// -------------------------------------------------------------------------------------------

private val RoomColor = Color(0xFF7FD1C7)
private val HumidityColor = Color(0xFF6AA8E0)

/**
 * HEAT PUMPS, then what the settings page has switched on ("KIDS AWAY", "BOOST 14 MIN") and its
 * gear. The heading, the chips and the gear are one tap target that opens the page. Living room
 * only has no chip: the card's DR: PAUSED already says it.
 *
 * Beside the gear, the button that opens Autopilot's plan (Chris, 2027-01-01), when [planLabel] isn't null.
 */
@Composable
private fun ZonesHeader(
    state: HvacUiState.Success,
    onOpenSettings: (() -> Unit)?,
    planLabel: String?,
    onOpenPlan: () -> Unit,
    narrow: Boolean = false
) {
    val conditions = state.houseConditions
    val anyTimer = conditions.conditions.any { it.on && it.endsAt != null } || conditions.nightDelay?.running == true
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(anyTimer) {
        while (anyTimer) {
            nowMs = System.currentTimeMillis()
            kotlinx.coroutines.delay(15_000L)
        }
    }
    fun left(endsAt: Long?) = endsAt?.let { " ${((it - nowMs + 59_999L) / 60_000L).coerceAtLeast(0L)} MIN" } ?: ""
    val chips = buildList {
        conditions.conditions.filter { it.on && !it.config.chip.isNullOrBlank() }.forEach { c ->
            // Night early only matters while the house is still on Day.
            val fromOk = c.config.fromSchedule == null ||
                c.config.fromSchedule.equals(state.globalSettings.houseSchedule, ignoreCase = true)
            if (fromOk) add(c.config.chip + left(c.endsAt))
        }
        conditions.nightDelay?.takeIf { it.running && !it.config.chip.isNullOrBlank() }?.let { add(it.config.chip + left(it.endsAt)) }
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Takes what the key leaves, so the key stays at the right.
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    // Keeps the plan button whole when several chips are on.
                    .weight(1f, fill = false)
                    .clip(com.example.ui.theme.themedShape(8.dp))
                    .then(if (onOpenSettings != null) Modifier.clickable(onClick = onOpenSettings) else Modifier)
                    .padding(end = 6.dp)
                    .testTag("cc_hp_settings")
            ) {
                Text(
                    text = "HEAT PUMPS",
                    maxLines = 1,
                    softWrap = false,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Black,
                    letterSpacing = 1.2.sp,
                    color = Color.White.copy(alpha = 0.55f)
                )
                chips.forEach { chip ->
                    Text(
                        text = chip,
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Black,
                        letterSpacing = 0.6.sp,
                        lineHeight = 12.sp,
                        color = ConditionOnColor,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier
                            .background(ConditionOnColor.copy(alpha = 0.14f), RoundedCornerShape(50))
                            .padding(horizontal = 8.dp, vertical = 2.dp)
                    )
                }
                if (onOpenSettings != null) {
                    Icon(
                        Icons.Default.Settings,
                        contentDescription = "Heat pump settings",
                        tint = Color.White.copy(alpha = 0.6f),
                        modifier = Modifier.padding(4.dp).size(18.dp)
                    )
                }
            }
            if (planLabel != null) {
                AutopilotPlanButton(
                    label = planLabel,
                    running = state.globalSettings.autopilotOn == true,
                    // The cover screen has no room for the word once two chips are on.
                    showText = !(narrow && chips.size > 1),
                    onClick = onOpenPlan
                )
            }
        }
        // The key gives way to the chips: both do not fit on the kitchen tablet or the phone.
        if (chips.isEmpty()) {
            LegendItem(Icons.Default.Home, RoomColor, "room")
            Spacer(Modifier.width(12.dp))
            LegendItem(Icons.Default.Air, Color.White.copy(alpha = 0.55f), "head")
            Spacer(Modifier.width(12.dp))
            LegendItem(Icons.Default.WaterDrop, HumidityColor, "humidity")
        }
    }
}

@Composable
private fun LegendItem(icon: ImageVector, tint: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(12.dp))
        Text(label, fontSize = 11.sp, color = Color.White.copy(alpha = 0.55f))
    }
}

/** Two rows of three, filling whatever height is left so every zone is visible without scrolling. */
@Composable
private fun ZoneGrid(
    zones: List<ClimateZone>,
    autopilot: (ClimateZone) -> AutopilotMark?,
    onZoneClick: (ClimateZone) -> Unit,
    modifier: Modifier = Modifier
) {
    val rows = zones.chunked(3)
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        rows.forEach { row ->
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                row.forEach { zone ->
                    CommandZoneCard(
                        zone = zone,
                        autopilot = autopilot(zone),
                        onClick = { onZoneClick(zone) },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                    )
                }
                repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

/**
 * One zone.
 *
 * The colour language is the existing card's, kept on purpose because the household already reads
 * it: the body tints by mode (orange heat, blue cool, purple dry, plain off), the border turns red
 * when the zone is not following its schedule (HOLD or an override), and the card only glows and
 * pulses while the head is actually running. Mode alone never glows.
 *
 * A zone Autopilot controls gets a green border and a star on its corner instead (2026-12-26). The
 * body keeps the mode's colour and an override keeps its shield. A zone on HOLD keeps its red border
 * and no star.
 */
@Composable
internal fun CommandZoneCard(
    zone: ClimateZone,
    autopilot: AutopilotMark?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val theme = LocalHvacTheme.current
    val activeColor = theme.colorForMode(zone.currentHvacMode)
    val modeTint = theme.tintForMode(zone.currentHvacMode)

    val pulse = rememberInfiniteTransition(label = "cc_zone")
    val glow by pulse.animateFloat(
        initialValue = 0.05f,
        targetValue = if (zone.isCalling) 0.22f else 0.05f,
        animationSpec = infiniteRepeatable(tween(3000, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "cc_glow"
    )

    Card(
        modifier = modifier
            .autopilotStar(autopilot, theme.bgStart)
            .clickable { onClick() }
            .testTag("cc_zone_${zone.key}")
            .drawBehind {
                if (zone.isCalling) {
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(activeColor.copy(alpha = glow), Color.Transparent),
                            center = androidx.compose.ui.geometry.Offset(size.width * 0.85f, size.height * 0.55f),
                            radius = size.width * 0.6f
                        )
                    )
                }
            },
        colors = CardDefaults.cardColors(
            containerColor = modeTint?.let { hvacActiveCardBgColor(it) } ?: hvacCardBgColor()
        ),
        border = zoneBorder(
            autopilot,
            when {
                zone.overrideOn || !zone.autoOn -> hvacActiveBorderAlphaColor(theme.boostColor)
                modeTint != null -> hvacActiveBorderAlphaColor(modeTint)
                else -> hvacBorderAlphaColor()
            }
        ),
        shape = hvacCardShape(12)
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            // The hero numeral scales with the card, so the A9's shorter cards and the Fold's
            // narrower ones still fit — by height on the tablets, by width on the phone.
            val heroSize = minOf(maxHeight.value * 0.26f, maxWidth.value * 0.24f).coerceIn(26f, 50f).sp

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                // Name and what it is doing. A two-head zone says it per head, one line each,
                // on the right of the name and flag rows so the card gains no height.
                val heads = zone.headStatuses
                Row(verticalAlignment = Alignment.Top) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(if (heads != null) 4.dp else 0.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = zoneIcon(zone.key),
                        contentDescription = null,
                        tint = activeColor,
                        modifier = Modifier
                            .size(16.dp)
                            .graphicsLayer {
                                val s = if (zone.isCalling) 0.92f + glow else 1f
                                scaleX = s
                                scaleY = s
                            }
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        // 10% smaller than the old card's 13sp.
                        text = zone.name,
                        fontSize = 11.7.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (heads == null) Text(
                        text = zone.statusLabel,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Black,
                        letterSpacing = 0.6.sp,
                        color = if (zone.isCalling) activeColor else Color.White.copy(alpha = 0.45f),
                        maxLines = 1
                    )
                }

                // Flags: fan, schedule, override. Their own row, so they are never squeezed
                // off by a long zone name, and small, because they are detail.
                Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    FlagChip(zone.fanMode.uppercase(), theme.coolColor)
                    FlagChip(
                        if (zone.autoOn) "AUTO" else "HOLD",
                        if (zone.autoOn) Color(0xFF10B981) else Color(0xFFEF4444)
                    )
                    if (zone.overrideOn) {
                        Box(
                            modifier = Modifier
                                .background(theme.boostColor.copy(alpha = 0.14f), com.example.ui.theme.themedShape(4.dp))
                                .padding(horizontal = 3.dp, vertical = 2.dp)
                        ) {
                            Icon(
                                Icons.Default.Shield,
                                contentDescription = "Override active",
                                tint = theme.boostColor,
                                modifier = Modifier.size(8.dp)
                            )
                        }
                    }
                }
                }
                if (heads != null) {
                    Spacer(Modifier.width(6.dp))
                    Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        heads.forEach { HeadStatusLine(it, fontSize = 9.sp, lowercase = false) }
                    }
                }
                }

                // The room, big. Falls back to the head with its own icon where a zone has no
                // room sensor, so the two can never be mistaken for each other.
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val room = zone.roomTemp
                    Icon(
                        imageVector = when {
                            room == null -> Icons.Default.Air
                            zone.roomIsThermostat -> Icons.Default.Thermostat
                            else -> Icons.Default.Home
                        },
                        contentDescription = when {
                            room == null -> "Head reading"
                            zone.roomIsThermostat -> "Thermostat reading"
                            else -> "Room sensor"
                        },
                        tint = if (room == null) Color.White.copy(alpha = 0.55f) else RoomColor,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = room?.let { roomTempHero(it) }
                            ?: androidx.compose.ui.text.AnnotatedString(zone.headTemp?.let { "${it.toInt()}°" } ?: "--°"),
                        fontSize = heroSize,
                        fontWeight = FontWeight.Light,
                        letterSpacing = (-1.2).sp,
                        lineHeight = heroSize,
                        color = Color.White,
                        maxLines = 1
                    )
                    RoomTempChange(
                        rememberRoomTempChange(zone.key, room),
                        fontSize = 14.sp,
                        modifier = Modifier.padding(start = 6.dp)
                    )
                    zone.roomHumidity?.let { humidity ->
                        Spacer(Modifier.width(8.dp))
                        Icon(
                            Icons.Default.WaterDrop,
                            contentDescription = "Humidity",
                            tint = HumidityColor,
                            modifier = Modifier.size(13.dp)
                        )
                        Text(
                            text = "${humidity.toInt()}%",
                            fontSize = 13.sp,
                            color = HumidityColor
                        )
                    }
                }

                // The head and the target.
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (zone.roomTemp != null) {
                        Icon(
                            Icons.Default.Air,
                            contentDescription = "Head reading",
                            tint = Color.White.copy(alpha = 0.5f),
                            modifier = Modifier.size(12.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = "head ${zone.headTemp?.toInt()?.let { "$it°" } ?: "--"}",
                            fontSize = 11.sp,
                            color = Color.White.copy(alpha = 0.55f)
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    // The "Setting to" line floats just above SET without taking any height, so the
                    // card and its big reading stay exactly where they are when it appears.
                    Box(contentAlignment = Alignment.BottomEnd) {
                        // "SET 72° BOOST": a house condition from the settings page is changing it.
                        // Off: no number, since the head only remembers the one it went off with.
                        Text(
                            text = listOfNotNull(zone.setLabel.ifEmpty { null }, zone.conditionLabel).joinToString(" "),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Black,
                            letterSpacing = 0.8.sp,
                            color = when {
                                zone.conditionLabel != null -> ConditionOnColor
                                zone.isCalling -> activeColor
                                else -> Color.White.copy(alpha = 0.6f)
                            },
                            maxLines = 1
                        )
                        SetpointStatusLine(
                            zone.key,
                            fontSize = 13.sp,
                            modifier = Modifier
                                .wrapContentWidth(Alignment.End, unbounded = true)
                                .offset(y = (-17).dp)
                        )
                    }
                }
            }
        }
    }
}

/** "L: AT TARGET" — one head's label and what it is doing, coloured while it runs. */
@Composable
private fun HeadStatusLine(head: com.example.model.HeadStatus, fontSize: androidx.compose.ui.unit.TextUnit, lowercase: Boolean) {
    val theme = LocalHvacTheme.current
    val text = if (lowercase) head.text.lowercase() else head.text
    Text(
        text = "${head.label}: $text",
        fontSize = fontSize,
        fontWeight = if (lowercase) FontWeight.Normal else FontWeight.Black,
        letterSpacing = if (lowercase) 0.sp else 0.6.sp,
        lineHeight = fontSize * 1.15f,
        color = if (head.calling) theme.colorForMode(head.hvacMode) else Color.White.copy(alpha = if (lowercase) 0.5f else 0.45f),
        maxLines = 1
    )
}

@Composable
private fun FlagChip(text: String, color: Color) {
    Box(
        modifier = Modifier
            .background(color.copy(alpha = 0.14f), com.example.ui.theme.themedShape(4.dp))
            .padding(horizontal = 4.dp, vertical = 1.dp)
    ) {
        Text(text = text, fontSize = 7.5.sp, fontWeight = FontWeight.Black, color = color, letterSpacing = 0.2.sp)
    }
}

/**
 * The Other rooms, with the alert line in the space beside them. Fixed height, so a setpoint
 * confirmation appearing and fading never moves the cards or the footer.
 */
@Composable
private fun OtherRoomsAndAlerts(state: HvacUiState.Success, viewModel: HvacViewModel) {
    val layoutConfig by viewModel.layoutConfig.collectAsStateWithLifecycle()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(22.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        OtherRoomsLine(state, viewModel)
        Spacer(Modifier.width(14.dp))
        HomeAlertStrip(
            viewModel = viewModel,
            homeStatus = layoutConfig.homeStatus,
            inline = true,
            modifier = Modifier.weight(1f)
        )
    }
}

/** The room sensors that do not belong to a zone — Dining and the stairway. */
@Composable
private fun OtherRoomsLine(state: HvacUiState.Success, viewModel: HvacViewModel) {
    val layoutConfig by viewModel.layoutConfig.collectAsStateWithLifecycle()
    val ids = layoutConfig.homeStatus?.otherRoomIds ?: listOf("dining_room", "upstairs")
    val rooms = state.roomSensors.filter { it.id in ids }
    if (rooms.isEmpty()) return
    Row(
        modifier = Modifier.padding(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text("Other", fontSize = 11.sp, color = Color.White.copy(alpha = 0.45f))
        rooms.forEach { room ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Icon(Icons.Default.Home, contentDescription = null, tint = RoomColor, modifier = Modifier.size(12.dp))
                Text(
                    text = room.name.lowercase().replaceFirstChar { it.uppercase() },
                    fontSize = 12.sp,
                    color = Color.White.copy(alpha = 0.6f)
                )
                Text(
                    text = roomTemp(room.temp),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White
                )
                RoomTempChange(rememberRoomTempChange(room.id, room.temp), fontSize = 11.sp)
            }
        }
    }
}

// -------------------------------------------------------------------------------------------
// Energy and people
// -------------------------------------------------------------------------------------------

/**
 * Energy today and who is home, together, as agreed.
 *
 * The energy figures are Solar Calc's own strings, not anything worked out here. "Made so far"
 * and "used so far" are the meters' counters; the forecast sits on its own line so nobody mistakes
 * a prediction for a reading.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EnergyAndPeopleCard(viewModel: HvacViewModel, modifier: Modifier = Modifier) {
    val solar by viewModel.solarToday.collectAsStateWithLifecycle()
    val entityStates by viewModel.entityStates.collectAsStateWithLifecycle()
    val layoutConfig by viewModel.layoutConfig.collectAsStateWithLifecycle()
    val solarCfg = layoutConfig.solarCalc

    // The solar tab polls only while it is open. The home screen now shows energy too, so it
    // keeps the figures fresh while it is the one on screen.
    LaunchedEffect(solarCfg?.enabled, solarCfg?.pollSeconds) {
        if (solarCfg?.enabled == false) return@LaunchedEffect
        val everyMs = ((solarCfg?.pollSeconds ?: 60).coerceAtLeast(15)) * 1000L
        while (true) {
            viewModel.fetchSolarToday()
            kotlinx.coroutines.delay(everyMs)
        }
    }

    val tiles = solar.response?.tiles.orEmpty()
    fun item(tileId: String, name: String): String? =
        tiles.firstOrNull { it.id == tileId }?.items?.firstOrNull { it.name == name }?.value
    val made = item("so_far", "Made")
    val used = item("so_far", "Used")
    val forecast = item("by_midnight", "Made")
    val bank = item("by_midnight", "Bank")

    val theme = LocalHvacTheme.current
    val solarColor = Color(0xFFF0A92A)
    val houseColor = Color(0xFF5B8FF9)

    Column(
        modifier = modifier
            .background(hvacCardBgColor(), hvacCardShape(12))
            .padding(horizontal = 12.dp, vertical = 11.dp)
    ) {
        Text("ENERGY TODAY", fontSize = 10.sp, fontWeight = FontWeight.Black, letterSpacing = 1.2.sp, color = Color.White.copy(alpha = 0.55f))
        Spacer(Modifier.height(8.dp))
        EnergyLine("Made so far", made, solarColor)
        Spacer(Modifier.height(4.dp))
        EnergyLine("Used so far", used, houseColor)
        Spacer(Modifier.height(8.dp))
        Box(Modifier.fillMaxWidth().height(1.dp).background(Color.White.copy(alpha = 0.07f)))
        Spacer(Modifier.height(6.dp))
        Text(
            // One short line. "Forecast by midnight" wrapped on the A9 and pushed Who's Home
            // off the bottom of the card.
            text = buildString {
                append("Forecast ")
                append(forecast ?: "--")
                bank?.let { append(" · bank $it") }
            },
            fontSize = 11.sp,
            color = Color.White.copy(alpha = 0.55f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )

        // Takes only what is spare. On the A9 there is none, and a plain weight here let the
        // energy lines crowd the people out of the card entirely.
        Spacer(Modifier.height(10.dp))

        Text("WHO'S HOME", fontSize = 10.sp, fontWeight = FontWeight.Black, letterSpacing = 1.2.sp, color = Color.White.copy(alpha = 0.55f))
        Spacer(Modifier.height(6.dp))
        val people = layoutConfig.homeStatus?.presenceEntityIds.orEmpty().mapNotNull { id ->
            val node = entityStates[id] ?: return@mapNotNull null
            val name = node.getStringAttribute("friendly_name") ?: id.substringAfter('.')
            name to (node.state == "home")
        }.sortedByDescending { it.second }
        // Everyone where there is room for everyone (the A8). Where there is not (the A9), the
        // people at home keep their names and everyone away folds into one chip — a name cut
        // off halfway reads as a fault, and who is away matters less than who is in.
        BoxWithConstraints(modifier = Modifier.weight(1f).fillMaxWidth()) {
            val roomForAll = maxHeight >= 48.dp
            val home = people.filter { it.second }
            val away = people.filterNot { it.second }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                home.forEach { (name, _) -> PersonChip(name, true, theme.ecoColor) }
                if (roomForAll) {
                    away.forEach { (name, _) -> PersonChip(name, false, theme.ecoColor) }
                } else if (away.isNotEmpty()) {
                    // Just "+3": "+3 away" wrapped onto a line the A9 does not have.
                    PersonChip("+${away.size}", false, theme.ecoColor)
                }
            }
        }
    }
}

/**
 * The cover screen's energy and people: made and used on one line, who is home on the next, and
 * everyone away folded into one chip. The forecast stays on the solar tab and the bigger screens.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EnergyAndPeopleStrip(viewModel: HvacViewModel) {
    val solar by viewModel.solarToday.collectAsStateWithLifecycle()
    val entityStates by viewModel.entityStates.collectAsStateWithLifecycle()
    val layoutConfig by viewModel.layoutConfig.collectAsStateWithLifecycle()
    val solarCfg = layoutConfig.solarCalc
    LaunchedEffect(solarCfg?.enabled, solarCfg?.pollSeconds) {
        if (solarCfg?.enabled == false) return@LaunchedEffect
        val everyMs = ((solarCfg?.pollSeconds ?: 60).coerceAtLeast(15)) * 1000L
        while (true) {
            viewModel.fetchSolarToday()
            kotlinx.coroutines.delay(everyMs)
        }
    }
    val tiles = solar.response?.tiles.orEmpty()
    fun item(name: String): String? =
        tiles.firstOrNull { it.id == "so_far" }?.items?.firstOrNull { it.name == name }?.value
    val theme = LocalHvacTheme.current

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(hvacCardBgColor(), hvacCardShape(12))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("TODAY", fontSize = 10.sp, fontWeight = FontWeight.Black, letterSpacing = 1.2.sp, color = Color.White.copy(alpha = 0.55f), modifier = Modifier.padding(bottom = 2.dp))
            StripFigure("Made", item("Made"), Color(0xFFF0A92A))
            StripFigure("Used", item("Used"), Color(0xFF5B8FF9))
            Text("kWh", fontSize = 10.sp, color = Color.White.copy(alpha = 0.45f), modifier = Modifier.padding(bottom = 2.dp))
        }
        val people = layoutConfig.homeStatus?.presenceEntityIds.orEmpty().mapNotNull { id ->
            val node = entityStates[id] ?: return@mapNotNull null
            (node.getStringAttribute("friendly_name") ?: id.substringAfter('.')) to (node.state == "home")
        }
        val away = people.count { !it.second }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            people.filter { it.second }.forEach { (name, _) -> PersonChip(name, true, theme.ecoColor) }
            if (away > 0) PersonChip("+$away away", false, theme.ecoColor)
        }
    }
}

@Composable
private fun StripFigure(label: String, value: String?, color: Color) {
    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, fontSize = 12.sp, color = Color.White.copy(alpha = 0.6f), modifier = Modifier.padding(bottom = 1.dp))
        Text(value ?: "--", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = color)
    }
}

@Composable
private fun PersonChip(name: String, home: Boolean, homeColor: Color) {
    Box(
        modifier = Modifier
            .background(
                if (home) homeColor.copy(alpha = 0.16f) else Color.White.copy(alpha = 0.04f),
                com.example.ui.theme.themedShape(10.dp)
            )
            .padding(horizontal = 6.dp, vertical = 2.dp)
    ) {
        Text(
            text = name,
            fontSize = 10.sp,
            fontWeight = if (home) FontWeight.SemiBold else FontWeight.Normal,
            color = if (home) homeColor else Color.White.copy(alpha = 0.4f),
            maxLines = 1
        )
    }
}

@Composable
private fun EnergyLine(label: String, value: String?, color: Color) {
    Row(verticalAlignment = Alignment.Bottom) {
        Text(label, fontSize = 12.sp, color = Color.White.copy(alpha = 0.7f), modifier = Modifier.weight(1f))
        Text(value ?: "--", fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = color)
        Text(" kWh", fontSize = 11.sp, color = color, modifier = Modifier.padding(bottom = 2.dp))
    }
}

// -------------------------------------------------------------------------------------------
// Controls
// -------------------------------------------------------------------------------------------

/**
 * Schedule, mode and hot water along the bottom — the same three groups as before, with the same
 * behaviour, moved out of the top of the screen. They are changed a few times a day; the
 * temperatures above them are read constantly.
 */
@Composable
private fun ControlStrip(state: HvacUiState.Success, viewModel: HvacViewModel, layout: CommandLayout) {
    // Shorter than everywhere else, at Chris's request: the height goes to the zones.
    androidx.compose.runtime.CompositionLocalProvider(LocalCompactControls provides true) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(hvacCardBgColor(), hvacCardShape(12))
                .padding(horizontal = 12.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            when (layout) {
                // One row on the tablets.
                CommandLayout.WIDE -> Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    ScheduleGroup(state, viewModel, 10.sp, Modifier.weight(1f))
                    HouseModeGroup(state, viewModel, 10.sp, Modifier.weight(1.4f))
                    HotWaterGroup(state, viewModel, 10.sp, Modifier.weight(1.4f))
                }
                // Eleven buttons do not fit across the Fold: hot water gets its own row.
                CommandLayout.MEDIUM -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        ScheduleGroup(state, viewModel, 10.sp, Modifier.weight(1f))
                        // Five buttons beside the schedule's three.
                        HouseModeGroup(state, viewModel, 10.sp, Modifier.weight(1.4f))
                    }
                    HotWaterGroup(state, viewModel, 10.sp, Modifier.fillMaxWidth())
                }
                // Eight buttons in one row cut the labels off on the Fold's cover screen
                // ("HE…", "AUTO…"), so each group has its own.
                CommandLayout.NARROW -> {
                    ScheduleGroup(state, viewModel, 10.sp, Modifier.fillMaxWidth())
                    HouseModeGroup(state, viewModel, 10.sp, Modifier.fillMaxWidth())
                    HotWaterGroup(state, viewModel, 10.sp, Modifier.fillMaxWidth())
                }
            }
        }
    }
}
