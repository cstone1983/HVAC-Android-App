package com.example.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.example.model.AutopilotConfig
import com.example.model.ClimateZone
import com.example.model.autopilotControls
import com.example.model.autopilotLabel

/** What a zone card needs to show that Autopilot controls it. */
data class AutopilotMark(val color: Color, val label: String)

/** The mark for [zone], or null when Autopilot doesn't control it and the card stays as it always was. */
internal fun autopilotMark(zone: ClimateZone, autopilotOn: Boolean?, config: AutopilotConfig?): AutopilotMark? =
    if (!autopilotControls(zone, autopilotOn)) null
    else AutopilotMark(parseHexColor(config?.zoneColor, Color(0xFF22C55E)), config.autopilotLabel)

/**
 * The card's border: green and thicker under Autopilot, [normal] otherwise. The mode colour it
 * replaces is still on the card's body, its icon and its status, so heating and cooling read the same.
 */
internal fun zoneBorder(mark: AutopilotMark?, normal: Color): BorderStroke =
    if (mark != null) BorderStroke(2.dp, mark.color) else BorderStroke(1.dp, normal)

/**
 * The star on the card's top left corner: the four-pointed one from the Autopilot button. It sits on
 * the corner of the border, a little outside the card, so it takes no room from the zone's icon and name.
 */
internal fun Modifier.autopilotStar(
    mark: AutopilotMark?,
    behind: Color,
    /** What a screen reader says. */
    describe: (AutopilotMark) -> String = { "${it.label} controls this zone" }
): Modifier =
    if (mark == null) this
    else this
        .semantics { stateDescription = describe(mark) }
        .drawWithContent {
            drawContent()
            // Far enough in that the first column's star is whole at the edge of a wall tablet,
            // where the cards start 4 dp from the glass; still clear of the zone's icon.
            val center = Offset(6.dp.toPx(), 6.dp.toPx())
            drawCircle(behind, radius = 8.5.dp.toPx(), center = center)
            drawStar(center, 7.5.dp.toPx(), mark.color)
        }

private fun DrawScope.drawStar(center: Offset, reach: Float, color: Color) {
    // Four points joined by curves that pass close to the middle.
    val waist = reach * 0.16f
    val path = Path().apply {
        moveTo(center.x, center.y - reach)
        quadraticTo(center.x + waist, center.y - waist, center.x + reach, center.y)
        quadraticTo(center.x + waist, center.y + waist, center.x, center.y + reach)
        quadraticTo(center.x - waist, center.y + waist, center.x - reach, center.y)
        quadraticTo(center.x - waist, center.y - waist, center.x, center.y - reach)
        close()
    }
    drawPath(path, color)
}
