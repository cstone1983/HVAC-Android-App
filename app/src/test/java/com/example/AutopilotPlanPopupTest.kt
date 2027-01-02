package com.example

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.model.AutopilotDetail
import com.example.model.AutopilotPlanState
import com.example.model.PlanBlock
import com.example.model.PlanDay
import com.example.model.PlanKind
import com.example.model.PlanNow
import com.example.model.PlanRoom
import com.example.model.PlanRoomOff
import com.example.model.PlanRooms
import com.example.model.PlanSchedule
import com.example.model.PlanTabState
import com.example.model.ScheduleDay
import com.example.model.ScheduleRoom
import com.example.model.ScheduleSpan
import com.example.model.SpanKind
import com.example.ui.AutopilotPlanButton
import com.example.ui.AutopilotPlanPanel
import com.example.ui.theme.MyApplicationTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What the plan button and its pop-up show. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h905dp-port-420dpi", sdk = [36])
class AutopilotPlanPopupTest {
    @get:Rule val compose = createComposeRule()

    private var plan by mutableStateOf<AutopilotPlanState>(AutopilotPlanState.NotRunning)
    private var closed = 0

    @Test
    fun `says when there is nothing to show`() {
        compose.setContent { MyApplicationTheme { AutopilotPlanPanel("Autopilot", plan, onClose = { closed++ }) } }
        compose.onNodeWithText("Autopilot isn't running the heat right now").assertIsDisplayed()
        plan = AutopilotPlanState.NoPlan
        compose.onNodeWithText("No plan right now").assertIsDisplayed()
        plan = AutopilotPlanState.Old("at 3:10 PM")
        compose.onNodeWithText("It was last updated at 3:10 PM.").assertIsDisplayed()
        compose.onNodeWithTag("autopilot_plan_close").performClick()
        compose.runOnIdle { assertEquals(1, closed) }
    }

    @Test
    fun `shows the plan`() {
        plan = AutopilotPlanState.Plan(
            PlanNow("Day", "Someone's home", "Night at 8:00 PM"),
            listOf(PlanDay("Today", "Wed, May 1", listOf(PlanBlock(PlanKind.HOME, "Home", "until 8:00 PM", 68, true, expected = true)))),
            emptyList(),
            note = "Only a guess after Thursday."
        )
        compose.setContent { MyApplicationTheme { AutopilotPlanPanel("Autopilot", plan, onClose = {}) } }
        listOf("Day", "Next: Night at 8:00 PM", "NEXT DAY", "until 8:00 PM", "68°", "EXPECTED", "Only a guess after Thursday.").forEach {
            compose.onNodeWithText(it).assertIsDisplayed()
        }
        // The tab, and the tag on the block that is running.
        compose.onAllNodesWithText("NOW").assertCountEquals(2)
        compose.onNodeWithText("ROOMS THAT ARE OFF").assertDoesNotExist()
    }

    @Test
    fun `each tab shows its own, or says it has nothing`() {
        plan = AutopilotPlanState.Plan(PlanNow("Day", null, null), emptyList(), listOf(PlanRoomOff("Basement", "Normally off")), version = 2)
        var detail by mutableStateOf(AutopilotDetail())
        compose.setContent {
            MyApplicationTheme {
                Dialog(onDismissRequest = {}, properties = DialogProperties(usePlatformDefaultWidth = false)) {
                    AutopilotPlanPanel("Autopilot", plan, onClose = {}, detail = detail)
                }
            }
        }
        compose.onNodeWithText("Autopilot 2 is deciding").assertIsDisplayed()
        compose.onNodeWithTag("autopilot_tab_1").performClick()
        compose.onNodeWithText("Nothing to show right now").assertIsDisplayed()
        compose.onNodeWithTag("autopilot_tab_2").performClick()
        compose.onNodeWithText("ROOM THAT'S OFF").assertIsDisplayed()

        fun day(label: String, target: Int) = ScheduleDay(label, "a day", emptyList(), listOf(ScheduleRoom("Den", listOf(ScheduleSpan(0f, 24f, SpanKind.DAY, target)))), emptyList(), null)
        detail = AutopilotDetail(
            schedule = PlanTabState.Ready(PlanSchedule(listOf(day("Today", 71), day("Tomorrow", 59)), null)),
            rooms = PlanTabState.Ready(PlanRooms(20.0, listOf(PlanRoom("Den", 65.5, "target 71°", true, true, "Somebody is home", null, emptyList())))),
            insights = PlanTabState.Old("at 3:10 PM")
        )
        compose.onNodeWithText("65.5°").assertIsDisplayed()
        compose.onNodeWithText("WARMING UP").assertIsDisplayed()
        compose.onNodeWithTag("autopilot_tab_1").performClick()
        compose.onNodeWithText("71").assertIsDisplayed()
        compose.onNodeWithTag("autopilot_day_1").performClick()
        compose.onNodeWithText("59").assertIsDisplayed()
        compose.onNodeWithTag("autopilot_tab_3").performClick()
        compose.onNodeWithText("It was last updated at 3:10 PM.").assertIsDisplayed()

        // Off is off: no tabs, one line.
        plan = AutopilotPlanState.NotRunning
        compose.onNodeWithText("Autopilot isn't running the heat right now").assertIsDisplayed()
        compose.onNodeWithTag("autopilot_tab_0").assertDoesNotExist()
    }

    @Test
    fun `the button opens it`() {
        var opened = 0
        compose.setContent { MyApplicationTheme { AutopilotPlanButton("Autopilot", running = true, showText = true) { opened++ } } }
        compose.onNodeWithTag("cc_autopilot_plan").performClick()
        compose.runOnIdle { assertEquals(1, opened) }
    }
}
