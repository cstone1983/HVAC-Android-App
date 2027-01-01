package com.example

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.api.EntityState
import com.example.car.CarHaRepositoryHelper
import com.example.model.ClimateZone
import com.example.model.HvacLayoutConfig
import com.example.model.zoneRoomReading
import com.example.viewmodel.HvacUiState
import com.example.viewmodel.HvacViewModel
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Main Level, Master 2 and the basement have room sensors of their own since 2027-01-01, with the
 * reading they used before behind them. Runs on the layout file that ships.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NewRoomSensorsTest {

    private fun e(id: String, state: String, vararg a: Pair<String, Any>) = id to EntityState(id, state, a.toMap())

    private val layout: HvacLayoutConfig = Moshi.Builder().add(KotlinJsonAdapterFactory()).build()
        .adapter(HvacLayoutConfig::class.java).fromJson(File("src/main/assets/layout_config.json").readText())!!

    private fun config(key: String) = layout.zones.first { it.key == key }

    /** zone to (new sensor's stem, its reading, the old reading) */
    private val rooms = mapOf(
        "main_level" to Triple("living_room", 67.28, 64.3),
        "bedroom_2" to Triple("bedroom_2", 67.712, 69.9),
        "basement" to Triple("basement", 48.038, 46.0)
    )

    private val old = mapOf(
        e("sensor.living_room_temperature", "64.3"),
        e("sensor.bedroom_temperature", "69.9"),
        e("climate.basement_thermostat", "off", "current_temperature" to 46.0)
    )
    private val new = rooms.values.flatMap { (stem, t, _) ->
        listOf(e("sensor.${stem}_temp_sensor_temperature", "$t"), e("sensor.${stem}_temp_sensor_humidity", "25.4"))
    }.toMap()

    /** Master 1's sensor, whose name is one digit away from Master 2's. */
    private val master1 = mapOf(e("sensor.bedroom_temp_sensor_temperature", "65.984"), e("sensor.bedroom_temp_sensor_humidity", "30"))

    @Test
    fun `each room reads its new sensor, and Master 1 keeps its own`() {
        val states = old + new + master1
        rooms.forEach { (key, r) ->
            val got = zoneRoomReading(config(key), states)!!
            assertEquals(key, r.second, got.value, 0.0001)
            assertFalse(key, got.fromThermostat)
        }
        assertEquals(65.984, zoneRoomReading(config("bedroom_1"), states)!!.value, 0.0001)
    }

    @Test
    fun `missing, unknown, unavailable or absurd falls back to the old reading`() {
        rooms.forEach { (key, r) ->
            val id = "sensor.${r.first}_temp_sensor_temperature"
            val cases = listOf(old + new - id) + listOf("unknown", "unavailable", "", "-459").map { old + new + e(id, it) }
            cases.forEach { assertEquals(key, r.third, zoneRoomReading(config(key), it)!!.value, 0.0001) }
        }
        assertTrue(zoneRoomReading(config("basement"), old)!!.fromThermostat)
        rooms.keys.forEach { assertNull(zoneRoomReading(config(it), emptyMap())) }
    }

    @Test
    fun `the other rooms are as they were`() {
        assertEquals("sensor.anthony_temp_sensor_temperature", config("anthony").roomTemperatureEntityId)
        assertEquals("sensor.autumn_temp_sensor_temperature", config("autumn").roomTemperatureEntityId)
        assertEquals("sensor.bedroom_temp_sensor_temperature", config("bedroom_1").roomTemperatureEntityId)
        val rooms = layout.roomSensors.associateBy { it.id }
        assertEquals("sensor.dining_room_temperature", rooms.getValue("dining_room").stateId)
        assertEquals("climate.upstairs", rooms.getValue("upstairs").stateId)
    }

    @Test
    fun `the cards, the room list and the car all show it`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        app.getSharedPreferences("hvac_settings", 0).edit().clear().commit()
        val vm = HvacViewModel(app)
        val heads = layout.zones.associate { e(it.climateEntityId, "off", "current_temperature" to 80.0) }

        fun show(states: Map<String, EntityState>): HvacUiState.Success {
            vm.processStatesMap(states)
            return vm.uiState.value as HvacUiState.Success
        }
        fun zone(s: HvacUiState.Success, key: String): ClimateZone = s.zones.first { it.key == key }

        var s = show(heads + old + new + master1)
        rooms.forEach { (key, r) ->
            assertEquals(key, r.second, zone(s, key).roomTemp!!, 0.0001)
            assertEquals(key, 25.4, zone(s, key).roomHumidity!!, 0.0001)
        }
        assertFalse(zone(s, "basement").roomIsThermostat)
        val list = s.roomSensors.associate { it.id to it.temp }
        assertEquals(67.28, list["living_room"]!!, 0.0001)
        assertEquals(67.712, list["bedroom"]!!, 0.0001)
        assertEquals(48.038, list["basement"]!!, 0.0001)

        val car = CarHaRepositoryHelper.getInstance(app).getClimateZones().associateBy { it.key }
        rooms.forEach { (key, r) -> assertEquals("car $key", r.second, car.getValue(key).currentTemp!!, 0.0001) }
        assertEquals("no room reading: the head", 80.0, car.getValue("anthony").currentTemp!!, 0.0001)

        s = show(heads + old + master1)
        rooms.forEach { (key, r) ->
            assertEquals(key, r.third, zone(s, key).roomTemp!!, 0.0001)
            assertNull(key, zone(s, key).roomHumidity)
        }
        assertTrue(zone(s, "basement").roomIsThermostat)
        assertEquals(46.0, s.roomSensors.first { it.id == "basement" }.temp!!, 0.0001)
    }
}
