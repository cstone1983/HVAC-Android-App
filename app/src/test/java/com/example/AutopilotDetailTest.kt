package com.example

import com.example.api.EntityState
import com.example.model.AutopilotConfig
import com.example.model.AutopilotDetail
import com.example.model.PlanPrediction
import com.example.model.PlanTabState
import com.example.model.ScheduleSpan
import com.example.model.SpanKind
import com.example.model.autopilotDetail
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import java.text.SimpleDateFormat
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Schedule, Rooms and Insights tabs, read through Moshi like the real ones. Every time, date and number is invented. */
class AutopilotDetailTest {
    private val names = mapOf("main_level" to "Main Level", "anthony" to "Anthony", "bedroom_1" to "Master 1")
    private val adapter = Moshi.Builder().add(KotlinJsonAdapterFactory()).build().adapter(EntityState::class.java)

    private fun ms(iso: String) = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US).parse(iso)!!.time

    /** A Wednesday, 12:30 PM. */
    private val now = ms("2030-05-01T12:30:00-0400")
    private fun t(day: Int, clock: String) = "\"2030-05-0${day}T$clock:00-04:00\""
    private fun step(day: Int, clock: String, word: String, heat: Int?) = """{"at":${t(day, clock)},"is":"$word","heat":$heat}"""
    private fun house(day: Int, clock: String, word: String, by: Int) = """{"at":${t(day, clock)},"is":"$word","by":$by}"""

    private val schedule = """"until":"2030-05-04T00:00:00-04:00","note":"A note","house":[${
        listOf(house(1, "10:00", "empty", 2), house(1, "15:00", "home", 2), house(1, "20:00", "asleep", 2), house(2, "09:00", "home", 1)).joinToString()
    }],"rooms":[{"room":"Main Level","below":null,"steps":[${
        listOf(step(1, "10:00", "low", 60), step(1, "14:15", "warming", 70), step(1, "15:00", "day", 70), step(1, "20:00", "low", 61), step(2, "12:00", "later", null)).joinToString()
    }]},{"room":"Bedroom 1","below":50,"steps":[${step(1, "00:00", "off", null)}]}]"""

    private val rooms = """"outside":30.5,"rooms":[
        {"room":"Main Level","temp":61.26,"target":60,"is":"low","on":true,"why":"Nobody is home","next":{"at":${t(1, "14:15")},"is":"warming","heat":70},
         "heads":[{"name":"Living room","temp":61.3,"on":true,"set":60},{"name":"Dining room","temp":null,"on":false,"set":null}]},
        {"room":"Anthony's Room","temp":64,"target":66,"is":"warming","on":true,"why":"","next":{"at":${t(2, "09:00")},"is":"low","heat":60},"heads":[{"name":"Anthony's Room","temp":64,"on":true,"set":80}]},
        {"room":"Bedroom 1","temp":null,"target":null,"is":"off","on":false,"why":"Normally off","next":null,"heads":[]}]"""

    private val insights = """"changed":40,"changes":[
        {"at":${t(1, "10:05")},"room":"Anthony's Room","what":"66° to 60°","why":"Nobody is home","by":2},
        {"at":${t(1, "09:00")},"room":"Main Level","what":"Set to 70°","why":"","by":1},{"what":"no time"}],
        "warmups":[{"room":"Main Level","starts":${t(1, "08:15")},"ends":${t(1, "09:00")},"from":62.0,"to":69.5,"goal":70}],
        "days":14,"predictions":[{"what":"Coming home","off":9,"unit":"min","of":41,"by":2},{"what":"Room temperature","off":0.4,"unit":"°","of":300,"by":1},{"what":"Broken","off":null}],
        "power":{"dates":["2030-04-29","2030-04-30"],"units":[{"unit":1,"rooms":["Living room","Bedroom 1"],"now":1.5,"today":null,"hours":[1,0.5,null],"days":[20.4,null]}]}"""

    private fun sensor(tab: String, body: String, state: String = "on", on: Boolean = true, updated: String = "2030-05-01T12:25:00-04:00") =
        adapter.fromJson("""{"entity_id":"sensor.autopilot_plan_$tab","state":"$state","attributes":{"format":1,"version":2,"on":$on,"updated":"$updated",$body,"new":[{}]}}""")!!

    private fun read(vararg sensors: EntityState, at: Long = now): AutopilotDetail = autopilotDetail(AutopilotConfig(), sensors.associateBy { it.entity_id }, at, names)
    private fun <T> PlanTabState<T>.value(): T = (this as PlanTabState.Ready).value

    @Test
    fun `the schedule starts at the hour that is running and is cut at midnight`() {
        val s = read(sensor("schedule", schedule)).schedule.value()
        assertEquals("A note", s.note)
        assertEquals(listOf("Today" to "Wed, May 1", "Tomorrow" to "Thu, May 2", "Friday" to "Fri, May 3"), s.days.map { it.label to it.date })
        val today = s.days[0]
        assertEquals(12.5f, today.nowHour)
        assertEquals(
            listOf(ScheduleSpan(12f, 14.25f, SpanKind.LOW, 60), ScheduleSpan(14.25f, 15f, SpanKind.WARMING, 70), ScheduleSpan(15f, 20f, SpanKind.DAY, 70), ScheduleSpan(20f, 24f, SpanKind.LOW, 61)),
            today.rooms[0].spans
        )
        assertEquals(listOf("Main Level 2:15 to 3:00 PM, up to 70°"), today.warmUps)
        assertEquals("Master 1", today.rooms[1].name)
        assertEquals(50, today.rooms[1].below)
        assertEquals(listOf(ScheduleSpan(12f, 24f, SpanKind.OFF)), today.rooms[1].spans)
        assertEquals(listOf(ScheduleSpan(0f, 12f, SpanKind.LOW, 61), ScheduleSpan(12f, 24f, SpanKind.LATER)), s.days[1].rooms[0].spans)
        assertNull(s.days[1].nowHour)
        assertTrue(s.days[1].warmUps.isEmpty())
    }

    @Test
    fun `hours only the other Autopilot expects are marked`() {
        val s = read(sensor("schedule", schedule)).schedule.value()
        assertEquals(listOf(ScheduleSpan(0f, 9f, SpanKind.ASLEEP), ScheduleSpan(9f, 24f, SpanKind.HOME, expected = true)), s.days[1].house)
    }

    @Test
    fun `an unknown word leaves a gap`() {
        val odd = schedule.replace("\"is\":\"warming\"", "\"is\":\"party\"")
        val spans = read(sensor("schedule", odd)).schedule.value().days[0].rooms[0].spans
        assertEquals(listOf(12f to 14.25f, 15f to 20f, 20f to 24f), spans.map { it.from to it.to })
    }

    @Test
    fun `a day is a day when the clocks change`() {
        // The clocks go back at 2 AM on the second day, so it has 25 hours and its evening another offset.
        val body = """"until":"2030-11-04T00:00:00-05:00","house":[{"at":"2030-11-02T20:00:00-04:00","is":"asleep","by":2},{"at":"2030-11-03T08:00:00-05:00","is":"home","by":2}],"rooms":[]"""
        val s = read(sensor("schedule", body, updated = "2030-11-02T21:00:00-04:00"), at = ms("2030-11-02T21:00:00-0400")).schedule.value()
        assertEquals(listOf("Today", "Tomorrow"), s.days.map { it.label })
        assertEquals(listOf(0f to 8f, 8f to 24f), s.days[1].house.map { it.from to it.to })
    }

    @Test
    fun `rooms say what they are held at, why, and what is next`() {
        val r = read(sensor("rooms", rooms)).rooms.value()
        assertEquals(30.5, r.outside!!, 0.0)
        val (main, anthony, master) = r.rooms
        assertEquals("turned down to 60°", main.target)
        assertEquals("Next: starts warming up to 70° at 2:15 PM", main.next)
        assertEquals(listOf("Living room 61.3°, on, set to 60°", "Dining room, off"), main.heads)
        assertEquals("Anthony", anthony.name)
        assertTrue(anthony.warming)
        assertEquals("target 66°", anthony.target)
        assertNull(anthony.why)
        assertEquals("Next: turned down to 60° tomorrow at 9:00 AM", anthony.next)
        assertTrue(anthony.heads.isEmpty())
        assertEquals("Master 1", master.name)
        assertNull(master.temperature)
        assertNull(master.target)
        assertEquals("Normally off", master.why)
        assertEquals(false, master.on)
    }

    @Test
    fun `insights are ready to show`() {
        val i = read(sensor("insights", insights)).insights.value()
        assertEquals(40, i.changed)
        assertEquals(listOf("10:05 AM Anthony 66° to 60° Nobody is home", "9:00 AM Main Level Set to 70° by Autopilot 1"), i.changes.map { "${it.time} ${it.room} ${it.what} ${it.why}" })
        assertEquals(listOf("Main Level 8:15 to 9:00 AM 62.0° to 69.5°, goal 70°"), i.warmUps.map { "${it.room} ${it.time} ${it.result}" })
        assertEquals(listOf(PlanPrediction("Coming home", "9 min", 41), PlanPrediction("Room temperature, by Autopilot 1", "0.4°", 300)), i.predictions)
        val unit = i.units.single()
        assertEquals("Outdoor unit 1", unit.name)
        assertEquals("Living room, Master 1", unit.rooms)
        assertNull(unit.todayKwh)
        assertEquals(listOf(1.0, 0.5, null), unit.hours)
        assertEquals(listOf("Mon", "Tue"), i.weekdays)
    }

    @Test
    fun `each tab fails by itself`() {
        assertFalse(read().any)
        val d = read(sensor("schedule", schedule, state = "unavailable"), sensor("rooms", rooms), sensor("insights", insights, updated = "2030-05-01T11:45:00-04:00"))
        assertEquals(PlanTabState.Nothing, d.schedule)
        assertTrue(d.rooms is PlanTabState.Ready)
        assertEquals(PlanTabState.Old("at 11:45 AM"), d.insights)
        assertTrue(d.any)
        assertEquals(PlanTabState.NotRunning, read(sensor("rooms", rooms, on = false)).rooms)
        assertEquals(PlanTabState.NotRunning, read(sensor("rooms", rooms, state = "off")).rooms)
        assertEquals(PlanTabState.Nothing, read(sensor("rooms", "\"rooms\":[]")).rooms)
        assertFalse(autopilotDetail(AutopilotConfig(planEntityId = ""), mapOf("sensor.autopilot_plan_rooms" to sensor("rooms", rooms)), now).any)
    }
}
