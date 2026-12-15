package uk.org.lilliput.pooletides

import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/**
 * Sunrise, sunset and moon phase, worked out on the phone (no network). Sun times use the
 * NOAA solar position approximation (accurate to a minute or two in the UK); the moon phase
 * uses the mean synodic month from a known new moon (to within about half a day).
 */
object SunMoon {
    private const val RAD = PI / 180

    /**
     * Sunrise and sunset (epoch seconds) for the UTC day containing [dayEpoch], at a place.
     * Null for a day with no sunrise or no sunset (polar day or night; not in the UK).
     */
    fun sunTimes(dayEpoch: Long, lat: Double, lon: Double): Pair<Long, Long>? {
        val day0 = Math.floorDiv(dayEpoch, 86400L) * 86400L
        val jd = day0 / 86400.0 + 2440587.5 + 0.5          // Julian day at 12:00 UTC
        val n = jd - 2451545.0
        val g = (357.529 + 0.98560028 * n) * RAD           // mean anomaly
        val q = 280.459 + 0.98564736 * n                   // mean longitude
        val l = (q + 1.915 * sin(g) + 0.020 * sin(2 * g)) * RAD
        val e = (23.439 - 0.00000036 * n) * RAD
        val dec = asin(sin(e) * sin(l))
        val ra = kotlin.math.atan2(cos(e) * sin(l), cos(l)) / RAD
        // equation of time, minutes
        var eqt = (q - ra) % 360; if (eqt > 180) eqt -= 360; if (eqt < -180) eqt += 360
        eqt *= 4
        val cosH = (sin(-0.833 * RAD) - sin(lat * RAD) * sin(dec)) / (cos(lat * RAD) * cos(dec))
        if (cosH < -1 || cosH > 1) return null
        val h = acos(cosH) / RAD                           // degrees
        val noonMin = 720 - 4 * lon - eqt
        val rise = day0 + ((noonMin - 4 * h) * 60).toLong()
        val set = day0 + ((noonMin + 4 * h) * 60).toLong()
        return rise to set
    }

    private const val SYNODIC = 29.530588853
    private const val NEW_MOON_2000 = 947182440L          // 2000-01-06 18:14 UTC

    /** Moon age in days since new moon, 0 until 29.53. */
    fun moonAge(t: Long): Double {
        val d = (t - NEW_MOON_2000) / 86400.0
        return d - floor(d / SYNODIC) * SYNODIC
    }

    /** Phase name, and whether tides are near springs or neaps (springs follow new and full moon by a day or two). */
    fun phase(t: Long): Pair<String, String> {
        val a = moonAge(t)
        val name = when {
            a < 1.85 || a >= 27.68 -> "New moon"
            a < 5.54 -> "Waxing crescent"
            a < 9.23 -> "First quarter"
            a < 12.92 -> "Waxing gibbous"
            a < 16.61 -> "Full moon"
            a < 20.30 -> "Waning gibbous"
            a < 23.99 -> "Last quarter"
            else -> "Waning crescent"
        }
        // days from the nearest new or full moon, shifted by the ~1.5 day lag of springs behind the moon
        val half = SYNODIC / 2
        val fromSyzygy = ((a - 1.5) % half + half) % half
        val off = minOf(fromSyzygy, half - fromSyzygy)
        val tide = when {
            off <= 2.0 -> "springs"
            off >= half / 2 - 2.0 -> "neaps"
            fromSyzygy < half / 2 -> "springs easing to neaps"
            else -> "neaps building to springs"
        }
        return name to tide
    }

    /** Fraction of the disc lit, 0 at new moon, 1 at full. */
    fun illumination(t: Long): Double = (1 - cos(2 * PI * moonAge(t) / SYNODIC)) / 2

}
