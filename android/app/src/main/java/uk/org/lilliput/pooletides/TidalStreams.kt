package uk.org.lilliput.pooletides

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Tidal stream harmonics on the UK shelf, written by model/fit_streams.py from
 * Copernicus Marine NW Shelf currents. The astronomy here mirrors that script.
 */
class TidalStreams(bytes: ByteArray) {
    class Level(
        val lon0: Double, val lat0: Double, val dlon: Double, val dlat: Double,
        val nx: Int, val ny: Int, val scale: Float, val data: ShortArray,
    ) {
        val lon1 get() = lon0 + dlon * (nx - 1)
        val lat1 get() = lat0 + dlat * (ny - 1)
        fun isSea(i: Int, j: Int) = data[((j * nx + i) * ncon) * 4] != Short.MIN_VALUE
        private val ncon get() = data.size / (nx * ny * 4)
    }

    val names: List<String>
    val fitStart: Long
    val fitEnd: Long
    val levels: List<Level>
    private val ncon: Int

    init {
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magic = ByteArray(4).also { bb.get(it) }
        require(String(magic) == "TSTR") { "not a tidal stream file" }
        require(bb.int == 1) { "unknown tidal stream version" }
        ncon = bb.int
        names = List(ncon) { ByteArray(8).also { b -> bb.get(b) }.toString(Charsets.US_ASCII).trimEnd('\u0000') }
        require(names == CONS.map { it.name }) { "constituents differ: $names" }
        fitStart = bb.long; fitEnd = bb.long
        val nl = bb.int
        levels = List(nl) {
            val lon0 = bb.double; val lat0 = bb.double; val dlon = bb.double; val dlat = bb.double
            val nx = bb.int; val ny = bb.int; val scale = bb.float
            val d = ShortArray(nx * ny * ncon * 4)
            bb.asShortBuffer().get(d)
            bb.position(bb.position() + d.size * 2)
            Level(lon0, lat0, dlon, dlat, nx, ny, scale, d)
        }
    }

    /** Per-time constituent terms; compute once per frame, then [velocity] per cell. */
    class Terms(val c: DoubleArray, val s: DoubleArray)

    fun terms(t: Long): Terms = Astro.terms(t)

    /** (east, north) in m/s at cell (i, j) of [lv], or null on land. */
    fun velocity(lv: Level, i: Int, j: Int, tm: Terms): Pair<Double, Double>? {
        if (i !in 0 until lv.nx || j !in 0 until lv.ny) return null
        val base = (j * lv.nx + i) * ncon * 4
        val d = lv.data
        if (d[base] == Short.MIN_VALUE) return null
        var u = 0.0; var v = 0.0
        for (k in 0 until ncon) {
            val o = base + k * 4
            u += d[o] * tm.c[k] + d[o + 1] * tm.s[k]
            v += d[o + 2] * tm.c[k] + d[o + 3] * tm.s[k]
        }
        return u * lv.scale to v * lv.scale
    }

    /** Velocity at the nearest cell of the finest level covering (lon, lat). */
    fun velocityAt(lon: Double, lat: Double, tm: Terms): Pair<Double, Double>? {
        for (lv in levels.asReversed()) {
            val i = Math.round((lon - lv.lon0) / lv.dlon).toInt()
            val j = Math.round((lat - lv.lat0) / lv.dlat).toInt()
            if (i in 0 until lv.nx && j in 0 until lv.ny) return velocity(lv, i, j, tm) ?: continue
        }
        return null
    }

    companion object {
        class Con(val name: String, val dood: IntArray, val phase: Double, val nodal: String,
                  val partner: Partner? = null)
        class Partner(val dood: IntArray, val phase: Double, val nodal: String, val ratio: Double)

        val CONS = listOf(
            Con("M2", intArrayOf(2, 0, 0, 0, 0, 0), 0.0, "M2"),
            Con("S2", intArrayOf(2, 2, -2, 0, 0, 0), 0.0, "1", Partner(intArrayOf(2, 2, 0, 0, 0, 0), 0.0, "K2", 0.27)),
            Con("N2", intArrayOf(2, -1, 0, 1, 0, 0), 0.0, "M2"),
            Con("K1", intArrayOf(1, 1, 0, 0, 0, 0), 90.0, "K1", Partner(intArrayOf(1, 1, -2, 0, 0, 0), -90.0, "1", 0.33)),
            Con("O1", intArrayOf(1, -1, 0, 0, 0, 0), -90.0, "O1"),
            Con("Q1", intArrayOf(1, -2, 0, 1, 0, 0), -90.0, "O1"),
            Con("M4", intArrayOf(4, 0, 0, 0, 0, 0), 0.0, "M2^2"),
            Con("MS4", intArrayOf(4, 2, -2, 0, 0, 0), 0.0, "M2"),
            Con("MN4", intArrayOf(4, -1, 0, 1, 0, 0), 0.0, "M2^2"),
            Con("M6", intArrayOf(6, 0, 0, 0, 0, 0), 0.0, "M2^3"),
            Con("2MS6", intArrayOf(6, 2, -2, 0, 0, 0), 0.0, "M2^2"),
        )
    }
}

/** Mean astronomical longitudes and Schureman nodal corrections (as model/fit_streams.py). */
object Astro {
    private fun rad(d: Double) = d * PI / 180.0

    /** tau, s, h, p, N, p1 in degrees at epoch seconds t. */
    fun args(t: Long): DoubleArray {
        val d = (t - 946728000.0) / 86400.0
        val s = 218.3164477 + 13.17639648 * d
        val h = 280.4664567 + 0.98564736 * d
        val p = 83.3532465 + 0.11140353 * d
        val n = 125.0445479 - 0.05295377 * d
        val p1 = 282.9373 + 0.00004708 * d
        val hours = Math.floorMod(t, 86400L) / 3600.0
        val tau = 15.0 * hours + 180.0 + h - s
        return doubleArrayOf(tau, s, h, p, n, p1)
    }

    fun nodal(kind: String, nDeg: Double): Pair<Double, Double> {
        val n = rad(nDeg)
        val fm2 = 1.0004 - 0.0373 * cos(n) + 0.0002 * cos(2 * n)
        val um2 = -2.14 * sin(n)
        return when (kind) {
            "1" -> 1.0 to 0.0
            "M2" -> fm2 to um2
            "M2^2" -> fm2 * fm2 to 2 * um2
            "M2^3" -> fm2 * fm2 * fm2 to 3 * um2
            "K1" -> (1.0060 + 0.1150 * cos(n) - 0.0088 * cos(2 * n) + 0.0006 * cos(3 * n)) to
                (-8.86 * sin(n) + 0.68 * sin(2 * n) - 0.07 * sin(3 * n))
            "O1" -> (1.0089 + 0.1871 * cos(n) - 0.0147 * cos(2 * n) + 0.0014 * cos(3 * n)) to
                (10.80 * sin(n) - 1.34 * sin(2 * n) + 0.19 * sin(3 * n))
            "K2" -> (1.0241 + 0.2863 * cos(n) + 0.0083 * cos(2 * n) - 0.0015 * cos(3 * n)) to
                (-17.74 * sin(n) + 0.68 * sin(2 * n) - 0.04 * sin(3 * n))
            else -> error(kind)
        }
    }

    private fun arg(dood: IntArray, phase: Double, a: DoubleArray): Double {
        var x = phase
        for (k in dood.indices) x += dood[k] * a[k]
        return x
    }

    fun terms(t: Long): TidalStreams.Terms {
        val a = args(t)
        val cons = TidalStreams.CONS
        val c = DoubleArray(cons.size); val s = DoubleArray(cons.size)
        for ((k, con) in cons.withIndex()) {
            val (f, u) = nodal(con.nodal, a[4])
            val x = rad(arg(con.dood, con.phase, a) + u)
            c[k] = f * cos(x); s[k] = f * sin(x)
            con.partner?.let { p ->
                val (fp, up) = nodal(p.nodal, a[4])
                val xp = rad(arg(p.dood, p.phase, a) + up)
                c[k] += p.ratio * fp * cos(xp); s[k] += p.ratio * fp * sin(xp)
            }
        }
        return TidalStreams.Terms(c, s)
    }
}

/** Land outlines for the flow map (Natural Earth 10 m, written by model/make_coast.py). */
class Coastline(bytes: ByteArray) {
    /** Each polygon is a list of rings; each ring is lon, lat pairs flattened. */
    val polygons: List<List<FloatArray>>

    init {
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        polygons = List(bb.int) {
            List(bb.int) { FloatArray(bb.int * 2) { bb.float } }
        }
    }
}
