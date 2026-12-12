package uk.org.lilliput.pooletides

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZonedDateTime

/** Reference times from the astral Python package for Poole Quay. */
class SunMoonTest {
    private fun epoch(s: String) = ZonedDateTime.parse(s).toEpochSecond()

    @Test
    fun pooleSunTimes() {
        val (r1, s1) = SunMoon.sunTimes(epoch("2026-06-21T12:00:00Z"), 50.7139, -1.9876)!!
        assertEquals(epoch("2026-06-21T03:55:00Z").toDouble(), r1.toDouble(), 180.0)
        assertEquals(epoch("2026-06-21T20:24:00Z").toDouble(), s1.toDouble(), 180.0)
        val (r2, s2) = SunMoon.sunTimes(epoch("2026-12-21T12:00:00Z"), 50.7139, -1.9876)!!
        assertEquals(epoch("2026-12-21T08:07:00Z").toDouble(), r2.toDouble(), 180.0)
        assertEquals(epoch("2026-12-21T16:04:00Z").toDouble(), s2.toDouble(), 180.0)
    }

    @Test
    fun moonPhases() {
        assertEquals("New moon", SunMoon.phase(epoch("2026-12-08T14:00:00Z")).first)
        assertEquals("Full moon", SunMoon.phase(epoch("2026-12-24T00:00:00Z")).first)
        assertTrue(SunMoon.illumination(epoch("2026-12-24T00:00:00Z")) > 0.97)
        assertEquals("springs", SunMoon.phase(epoch("2026-12-25T12:00:00Z")).second)
        assertEquals("neaps", SunMoon.phase(epoch("2026-12-17T12:00:00Z")).second)
    }
}
