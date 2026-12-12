package uk.org.lilliput.pooletides

import org.junit.Assert.assertEquals
import org.junit.Test

/** Locationforecast 2.0 compact: wind and temperature come from data.instant.details. */
class MetNorwayTest {
    @Test
    fun parsesCompactForecast() {
        val body = """{"type":"Feature","geometry":{"type":"Point","coordinates":[-1.9876,50.7139,3]},
            "properties":{"meta":{"updated_at":"2026-12-11T18:00:00Z","units":{"wind_speed":"m/s"}},
            "timeseries":[
              {"time":"2026-12-11T19:00:00Z","data":{"instant":{"details":{"air_pressure_at_sea_level":1012.3,
                "air_temperature":7.4,"wind_from_direction":225.1,"wind_speed":8.2,"wind_speed_of_gust":14.6}},
                "next_1_hours":{"summary":{"symbol_code":"rain"}}}},
              {"time":"2026-12-11T20:00:00Z","data":{"instant":{"details":{"air_temperature":7.0}}}},
              {"time":"2026-12-12T00:00:00Z","data":{"instant":{"details":{"wind_from_direction":270.0,"wind_speed":10.0}}}}
            ]}}"""
        val f = MetNorway.parse(body)
        assertEquals(2, f.size)                       // the hour without wind is skipped
        assertEquals(1797015600L, f[0].t)
        assertEquals(8.2, f[0].windMs, 1e-9)
        assertEquals(225.1, f[0].windFromDeg, 1e-9)
        assertEquals(7.4, f[0].tempC!!, 1e-9)
        assertEquals(null, f[1].tempC)
        assertEquals("rain", f[0].symbol)
        assertEquals(14.6, f[0].gustMs!!, 1e-9)
        assertEquals(null, f[1].gustMs)
        assertEquals(null, f[1].symbol)
    }
}
