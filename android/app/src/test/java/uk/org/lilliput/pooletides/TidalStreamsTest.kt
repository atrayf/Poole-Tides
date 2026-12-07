package uk.org.lilliput.pooletides

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.io.File

/** The Kotlin predictor must match model/fit_streams.py (fixtures from its --selftest). */
class TidalStreamsTest {
    private val fixtures = File("src/test/resources")

    @Test
    fun predictionsMatchPython() {
        val st = TidalStreams(File(fixtures, "streams_test.bin").readBytes())
        val rows = File(fixtures, "streams_expected.csv").readLines().drop(1)
        check(rows.isNotEmpty())
        for (r in rows) {
            val (t, lon, lat, u, v) = r.split(",")
            val vel = st.velocityAt(lon.toDouble(), lat.toDouble(), Astro.terms(t.toLong()))
            assertNotNull(r, vel)
            assertEquals(r, u.toDouble(), vel!!.first, 1e-4)
            assertEquals(r, v.toDouble(), vel.second, 1e-4)
        }
    }

    @Test
    fun coastlineLoads() {
        val c = Coastline(File("src/main/assets/coast.bin").readBytes())
        check(c.polygons.size > 50)
    }
}
