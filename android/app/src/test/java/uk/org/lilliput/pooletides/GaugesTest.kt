package uk.org.lilliput.pooletides

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The Kotlin harmonic sum must match model/fit_gauges.py (which checks itself against UTide). */
class GaugesTest {
    private val assets = File("src/main/assets")
    private val gauges = GaugeCatalog.parse(File(assets, "gauges.json").readText())
    private val args = HarmonicArgs(File(assets, "harmonic_args.bin").readBytes())

    @Test
    fun predictionsMatchPython() {
        val byId = gauges.associateBy { it.id }
        val prepared = gauges.associate { it.id to args.Prepared(it) }
        val rows = File("src/test/resources/gauges_expected.csv").readLines().drop(1)
        assertTrue(rows.size > 100)
        for (r in rows) {
            val (id, t, h) = r.split(",")
            assertNotNull(id, byId[id])
            val got = prepared.getValue(id).heightAt(t.toLong())
            assertNotNull(r, got)
            assertEquals(r, h.toDouble(), got!!, 0.002)
        }
    }

    @Test
    fun catalogRunsWestToEastWithSaneDatums() {
        assertTrue(gauges.size >= 20)
        assertEquals("St Mary's, Scilly", gauges.first().name)
        assertEquals("Dover", gauges.last().name)
        for (g in gauges) assertTrue(g.name, g.cdOffset in 0.3..4.0)
        // the published network values come straight through
        assertEquals(2.73, gauges.first { it.name == "Portsmouth" }.cdOffset, 1e-9)
        assertEquals(3.67, gauges.first { it.name == "Dover" }.cdOffset, 1e-9)
    }
}
