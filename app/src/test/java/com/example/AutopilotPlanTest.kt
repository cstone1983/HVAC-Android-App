package com.example

import com.example.api.EntityState
import com.example.model.AutopilotConfig
import com.example.model.AutopilotPlanState
import com.example.model.PlanKind
import com.example.model.PlanNow
import com.example.model.PlanRoomOff
import com.example.model.autopilotPlan
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import java.text.SimpleDateFormat
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Autopilot's plan as the pop-up beside HEAT PUMPS reads it, through Moshi like the real one. Every time and date is invented. */
class AutopilotPlanTest {
    private val config = AutopilotConfig()
    private val names = mapOf("anthony" to "Anthony", "bedroom_1" to "Master 1", "bedroom_2" to "Master 2", "basement" to "Basement")

    private fun ms(iso: String) = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US).parse(iso)!!.time

    /** A Wednesday. */
    private val noon = ms("2030-05-01T12:00:00-0400")

    private fun block(starts: String, ends: String, kind: String, title: String, downstairs: String = "null", by: String = "1") =
        """{"starts":"$starts:00-04:00","ends":"$ends:00-04:00","kind":"$kind","title":"$title","downstairs":$downstairs,"by":$by}"""

    private val wednesday = listOf(
        block("2030-05-01T09:00", "2030-05-01T20:00", "home", "Home", "70"),
        block("2030-05-01T20:00", "2030-05-02T08:00", "asleep", "Asleep", "60")
    )
    private val thursday = listOf(
        block("2030-05-02T08:00", "2030-05-02T10:00", "home", "Home", "70.0"),
        block("2030-05-02T10:00", "2030-05-02T11:00", "empty", "Empty"),
        block("2030-05-02T11:00", "2030-05-02T12:30", "warming", "Warming up", "70"),
        block("2030-05-02T13:00", "2030-05-02T21:00", "home", "Home", "null", by = "2")
    )

    private fun day(date: String, blocks: List<String>) = """{"date":"$date","blocks":[${blocks.joinToString()}]}"""

    private fun sensor(
        days: String = day("2030-05-01", wednesday) + "," + day("2030-05-02", thursday),
        updated: String = "2030-05-01T11:55:00.123456-04:00",
        now: String = """{"title":"Day","why":"Somebody is home","downstairs":70,"next":"Night","next_at":"2030-05-01T20:00:00-04:00"}""",
        off: String = """[{"room":"Anthony's Room","why":"Warm enough"},{"room":"Bedroom 1","why":"Normally off"},{"room":"Porch"}]""",
        note: String = "",
        on: Boolean = true,
        state: String = "home"
    ): EntityState = Moshi.Builder().add(KotlinJsonAdapterFactory()).build().adapter(EntityState::class.java).fromJson(
        """{"entity_id":"sensor.autopilot_plan","state":"$state","attributes":{"format":1,"version":1,"on":$on,"updated":"$updated",
            "now":$now,"days":[$days],"off":$off,"note":"$note","something_new":{"a":[1]}}}"""
    )!!

    private fun read(sensor: EntityState?, switch: String? = "on", at: Long = noon) = autopilotPlan(
        config,
        listOfNotNull(
            switch?.let { "input_boolean.autopilot_control" to EntityState("input_boolean.autopilot_control", it) },
            sensor?.let { it.entity_id to it }
        ).toMap(),
        at,
        names
    )

    private fun plan(sensor: EntityState, at: Long = noon) = read(sensor, at = at) as AutopilotPlanState.Plan
    private fun lines(plan: AutopilotPlanState.Plan, day: Int) = plan.days[day].blocks.map { "${it.title} ${it.time} ${it.downstairs}" }

    @Test
    fun `now, the days and the rooms that are off`() {
        val p = plan(sensor(note = "Only a guess after Thursday."))
        assertEquals(PlanNow("Day", "Somebody is home", "Night at 8:00 PM", 70), p.now)
        assertEquals(listOf("Today" to "Wed, May 1", "Tomorrow" to "Thu, May 2"), p.days.map { it.label to it.date })
        assertEquals(listOf("Home until 8:00 PM 70", "Asleep 8:00 PM to 8:00 AM 60"), lines(p, 0))
        assertEquals(
            listOf("Home 8:00 to 10:00 AM 70", "Empty 10:00 to 11:00 AM null", "Warming up 11:00 AM to 12:30 PM 70", "Home 1:00 to 9:00 PM null"),
            lines(p, 1)
        )
        assertEquals(listOf(true, false), p.days[0].blocks.map { it.current })
        assertEquals(PlanKind.WARMING, p.days[1].blocks[2].kind)
        assertEquals("Only a guess after Thursday.", p.note)
        assertNull(plan(sensor()).note)
    }

    @Test
    fun `rooms get the app's own names, and an unknown one keeps its own`() {
        assertEquals(
            listOf(PlanRoomOff("Anthony", "Warm enough"), PlanRoomOff("Master 1", "Normally off"), PlanRoomOff("Porch", null)),
            plan(sensor()).off
        )
    }

    @Test
    fun `a block by the other Autopilot is only expected`() {
        assertEquals(listOf(false, false, false, true), plan(sensor()).days[1].blocks.map { it.expected })
    }

    @Test
    fun `an old plan only says when it was written`() {
        assertTrue(read(sensor(), at = ms("2030-05-01T12:35:00-0400")) is AutopilotPlanState.Plan)
        assertEquals(AutopilotPlanState.Old("at 11:55 AM"), read(sensor(), at = ms("2030-05-01T12:35:02-0400")))
        assertEquals(AutopilotPlanState.Old("Wednesday at 11:55 AM"), read(sensor(), at = ms("2030-05-03T12:00:00-0400")))
    }

    @Test
    fun `no sensor, a silent one or an empty one is no plan`() {
        assertEquals(AutopilotPlanState.NoPlan, read(null))
        assertEquals(AutopilotPlanState.NoPlan, read(sensor(state = "unavailable")))
        assertEquals(AutopilotPlanState.NoPlan, read(sensor(state = "unknown")))
        assertEquals(AutopilotPlanState.NoPlan, read(EntityState("sensor.autopilot_plan", "home")))
        assertEquals(AutopilotPlanState.NoPlan, read(sensor(updated = "yesterday")))
        assertEquals(AutopilotPlanState.NoPlan, read(sensor(days = "", now = "{}")))
    }

    @Test
    fun `while Autopilot isn't running the heat it says so, whatever the sensor holds`() {
        assertEquals(AutopilotPlanState.NotRunning, read(sensor(on = false)))
        assertEquals(AutopilotPlanState.NotRunning, read(sensor(state = "off")))
        assertEquals(AutopilotPlanState.NotRunning, read(sensor(), switch = "off"))
        assertEquals(AutopilotPlanState.NotRunning, read(null, switch = "off"))
        // The sensor speaks for itself while the switch can't.
        assertTrue(read(sensor(), switch = null) is AutopilotPlanState.Plan)
    }

    @Test
    fun `what is over drops out, and no more than three days show`() {
        val days = (1..5).joinToString(",") { d -> day("2030-05-0$d", listOf(block("2030-05-0${d}T08:00", "2030-05-0${d}T17:00", "home", "Home", "70"))) }
        val p = plan(sensor(days = days, updated = "2030-05-02T17:55:00-04:00"), at = ms("2030-05-02T18:00:00-0400"))
        assertEquals(listOf("Tomorrow", "Saturday", "Sunday"), p.days.map { it.label })
        // What was next has started by now, so it isn't "next" any more.
        assertNull(p.now!!.next)
    }

    @Test
    fun `just after midnight the night that is running is today's`() {
        val p = plan(sensor(updated = "2030-05-01T23:50:00-04:00"), at = ms("2030-05-02T00:10:00-0400"))
        assertEquals(listOf("Today"), p.days.map { it.label })
        assertEquals("Asleep until 8:00 AM 60", lines(p, 0)[0])
        assertEquals(5, p.days[0].blocks.size)
    }

    @Test
    fun `a day is the house's day even when updated is written in UTC`() {
        // 9 PM on Wednesday at the house is already Thursday in UTC.
        val p = plan(sensor(updated = "2030-05-02T01:00:00Z"), at = ms("2030-05-01T21:00:00-0400"))
        assertEquals("Today" to "Wed, May 1", p.days[0].label to p.days[0].date)
    }

    @Test
    fun `a day when nothing changes says all day, and only today's has the now tag`() {
        // Running since Tuesday, until Friday afternoon, and repeated under Thursday.
        val trip = block("2030-04-30T14:00", "2030-05-03T15:00", "empty", "Empty", "55")
        val friday = block("2030-05-03T15:00", "2030-05-03T21:00", "home", "Home", "70")
        val s = { updated: String -> sensor(days = day("2030-05-01", listOf(trip)) + "," + day("2030-05-02", listOf(trip)) + "," + day("2030-05-03", listOf(friday)), updated = updated) }
        val p = plan(s("2030-05-01T11:55:00-04:00"))
        assertEquals(listOf("until Fri 3:00 PM", "all day", "3:00 to 9:00 PM"), p.days.map { it.blocks.single().time })
        assertEquals(listOf(true, false, false), p.days.map { it.blocks.single().current })
        // Just after midnight both copies belong to today, and it still stands once.
        val later = plan(s("2030-05-01T23:50:00-04:00"), at = ms("2030-05-02T00:10:00-0400"))
        assertEquals(listOf("until Fri 3:00 PM", "3:00 to 9:00 PM"), later.days.map { it.blocks.single().time })
    }

    @Test
    fun `a trip that hasn't begun says which day it ends`() {
        val p = plan(sensor(days = day("2030-05-01", listOf(block("2030-05-01T14:00", "2030-05-04T15:00", "empty", "Empty", "55")))))
        assertEquals("2:00 PM to Sat 3:00 PM", p.days.single().blocks.single().time)
    }

    @Test
    fun `parts that can't be read and kinds it doesn't know are left out`() {
        val p = plan(
            sensor(
                days = day(
                    "2030-05-01",
                    wednesday + """{"starts":"soon","ends":"later","kind":"home","title":"Broken"}""" +
                        block("2030-05-01T15:00", "2030-05-01T14:00", "home", "Backwards") +
                        block("2030-05-01T15:00", "2030-05-01T16:00", "party", "Party")
                ) + """,{"date":"nonsense","blocks":[]},{"blocks":"none"}""",
                off = "\"none\""
            )
        )
        assertEquals(listOf("Home", "Asleep"), p.days.single().blocks.map { it.title })
        assertTrue(p.off.isEmpty())
    }
}
