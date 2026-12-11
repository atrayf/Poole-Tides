package uk.org.lilliput.pooletides

import android.content.Context
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos

/**
 * A tide gauge the app can show besides Poole Quay: an Environment Agency gauge with
 * harmonic constants fitted to a year of its readings by model/fit_gauges.py.
 * Heights from the gauge are m AOD; [cdOffset] is added for metres above chart datum.
 */
class Gauge(
    val id: String,
    val name: String,
    /** Section of the gauge list, e.g. "South coast" or "Scotland". */
    val region: String,
    val lat: Double,
    val lon: Double,
    val measure: String,
    val cdOffset: Double,
    /** Where the chart datum came from; starts with "approximate" when there is no published value. */
    val cdSource: String,
    /** The gauge dries out at low water: readings at or below this (m above CD) are dropped. */
    val dryingBelow: Double?,
    /** Root-mean-square difference between the fit and the year of readings, metres. */
    val rms: Double,
    val mean: Double,
    val constituents: List<Triple<String, Double, Double>>,
) {
    val datumApproximate: Boolean get() = cdSource.startsWith("approximate")
}

/** Shown first in the picker; Poole keeps its own long-record model, surge and widget. */
const val POOLE_ID = "poole"

object GaugeCatalog {
    @Volatile private var cached: List<Gauge>? = null

    fun parse(json: String): List<Gauge> {
        val a = JSONObject(json).getJSONArray("gauges")
        return (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            val c = o.getJSONArray("constituents")
            Gauge(
                id = o.getString("id"), name = o.getString("name"), region = o.optString("region", "Other"),
                lat = o.getDouble("lat"), lon = o.getDouble("lon"),
                measure = o.getString("measure"),
                cdOffset = o.getDouble("cdOffset"), cdSource = o.getString("cdSource"),
                dryingBelow = if (o.isNull("dryingBelow")) null else o.getDouble("dryingBelow"),
                rms = o.getDouble("rms"), mean = o.getDouble("mean"),
                constituents = (0 until c.length()).map { k ->
                    val x = c.getJSONArray(k); Triple(x.getString(0), x.getDouble(1), x.getDouble(2))
                },
            )
        }
    }

    /** All gauges, clockwise round Great Britain from Scilly, as listed in assets/gauges.json. */
    fun all(ctx: Context): List<Gauge> = cached ?: parse(
        ctx.assets.open("gauges.json").bufferedReader().readText()
    ).also { cached = it }

    fun find(ctx: Context, id: String): Gauge? = all(ctx).firstOrNull { it.id == id }
}

/**
 * Shared table of nodal corrections and astronomical arguments (harmonic_args.bin, written
 * by fit_gauges.py from UTide): for each day from [start], each constituent's amplitude
 * factor f and phase V+u (cycles) at 00:00 UTC. Within the day the phase advances at the
 * constituent's speed. Then h(t) = mean + sum of A f cos(2 pi (V+u) - g).
 *
 * Layout (little-endian): start epoch, step seconds, days, constituents (int64 each);
 * names (8 ASCII bytes each); speeds in cycles/hour (float64 each);
 * then for each day, for each constituent: f, phase (float32).
 */
class HarmonicArgs(bytes: ByteArray) {
    val start: Long
    private val step: Long
    val days: Int
    private val names: List<String>
    private val speed: DoubleArray
    private val fv: FloatArray

    init {
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        start = bb.long; step = bb.long; days = bb.long.toInt()
        val nc = bb.long.toInt()
        names = List(nc) { val b = ByteArray(8); bb.get(b); String(b, Charsets.US_ASCII).trim() }
        speed = DoubleArray(nc) { bb.double }
        fv = FloatArray(days * nc * 2) { bb.float }
    }

    val endEpoch: Long get() = start + step * days - 1

    /** A gauge's constants matched to this table's columns, worked out once per gauge. */
    inner class Prepared(val g: Gauge) {
        private val col = IntArray(g.constituents.size) { names.indexOf(g.constituents[it].first) }
        private val amp = DoubleArray(g.constituents.size) { g.constituents[it].second }
        private val pha = DoubleArray(g.constituents.size) { g.constituents[it].third * PI / 180 }

        init { require(col.all { it >= 0 }) { "constituent missing from harmonic_args.bin" } }

        /** Astronomical tide in metres above chart datum, or null outside the table. */
        fun heightAt(t: Long): Double? {
            if (t < start || t > endEpoch) return null
            val d = ((t - start) / step).toInt()
            val hrs = (t - start - d * step) / 3600.0
            val nc = speed.size
            var h = g.mean
            for (k in col.indices) {
                val c = col[k]; val o = (d * nc + c) * 2
                h += amp[k] * fv[o] * cos(2 * PI * (fv[o + 1] + speed[c] * hrs) - pha[k])
            }
            return h + g.cdOffset
        }

        /** 10-minute curve over [from, to]. */
        fun curve(from: Long, to: Long, stepS: Long = 600): List<TidePoint> {
            val out = ArrayList<TidePoint>(); var t = from - from % stepS
            while (t <= to) { heightAt(t)?.let { out += TidePoint(t, it) }; t += stepS }
            return out
        }
    }

    companion object {
        @Volatile private var cached: HarmonicArgs? = null
        fun load(ctx: Context): HarmonicArgs = cached
            ?: HarmonicArgs(ctx.assets.open("harmonic_args.bin").readBytes()).also { cached = it }
    }
}
