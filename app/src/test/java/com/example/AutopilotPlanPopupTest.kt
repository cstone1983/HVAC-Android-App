package com.example

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.example.model.AutopilotPlanState
import com.example.model.PlanBlock
import com.example.model.PlanDay
import com.example.model.PlanKind
import com.example.model.PlanNow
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
        listOf("Day", "Next: Night at 8:00 PM", "NEXT DAY", "until 8:00 PM", "68°", "NOW", "EXPECTED", "Only a guess after Thursday.").forEach {
            compose.onNodeWithText(it).assertIsDisplayed()
        }
        compose.onNodeWithText("ROOMS THAT ARE OFF").assertDoesNotExist()
    }

    @Test
    fun `the button opens it`() {
        var opened = 0
        compose.setContent { MyApplicationTheme { AutopilotPlanButton("Autopilot", running = true, showText = true) { opened++ } } }
        compose.onNodeWithTag("cc_autopilot_plan").performClick()
        compose.runOnIdle { assertEquals(1, opened) }
    }
}
