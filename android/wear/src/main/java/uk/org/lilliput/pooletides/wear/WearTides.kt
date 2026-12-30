package uk.org.lilliput.pooletides.wear

import android.content.Context
import uk.org.lilliput.pooletides.AstroTable
import uk.org.lilliput.pooletides.BournemouthWeather
import uk.org.lilliput.pooletides.Curves
import uk.org.lilliput.pooletides.EaGauge
import uk.org.lilliput.pooletides.Gauge
import uk.org.lilliput.pooletides.GaugeCatalog
import uk.org.lilliput.pooletides.HarmonicArgs
import uk.org.lilliput.pooletides.POOLE_ID
import uk.org.lilliput.pooletides.PooleGauge
import uk.org.lilliput.pooletides.Store
import uk.org.lilliput.pooletides.SurgeModel
import uk.org.lilliput.pooletides.TidePoint
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** What the watch screen and the tile show for one gauge at one moment. */
class Snapshot(
    val gaugeId: String,
    val name: String,
    val now: Long,
    /** Height now, metres above chart datum: the gauge if it read within 45 minutes, else the model. */
    val height: Double?,
    /** Time of the gauge reading used for [height], or null when it came from the model. */
    val gaugeAt: Long?,
    val rising: Boolean?,
    val model: List<TidePoint>,
    val observed: List<TidePoint>,
    /** Next high and low waters from now: (point, true for high water). */
    val events: List<Pair<TidePoint, Boolean>>,
)

/**
 * The watch's tide data, worked out exactly as the phone does (the same model files are
 * compiled in): Poole Quay uses its long-record harmonics plus the Bournemouth weather surge,
 * every other gauge its fitted harmonics. Gauge readings and weather are saved on the watch,
 * so it works with no connection and only fetches what is new.
 */
object WearTides {
    val LONDON: ZoneId = ZoneId.of("Europe/London")
    private val HM = DateTimeFormatter.ofPattern("HH:mm")
    fun hm(t: Long): String = Instant.ofEpochSecond(t).atZone(LONDON).format(HM)

    @Volatile private var astro: AstroTable? = null
    @Volatile private var surge: SurgeModel? = null
    @Volatile private var prepared: HarmonicArgs.Prepared? = null

    fun gauges(ctx: Context): List<Gauge> = GaugeCatalog.all(ctx)

    /** The gauge chosen on the watch (Poole Quay until another is picked). */
    fun selectedId(ctx: Context): String {
        val id = Store.prefs(ctx).getString("gauge", POOLE_ID) ?: POOLE_ID
        return if (id == POOLE_ID || GaugeCatalog.find(ctx, id) != null) id else POOLE_ID
    }

    fun select(ctx: Context, id: String) { Store.prefs(ctx).edit().putString("gauge", id).apply() }

    fun name(ctx: Context, id: String): String =
        if (id == POOLE_ID) "Poole Quay" else GaugeCatalog.find(ctx, id)?.name ?: "Poole Quay"

    /** Saved-data keys, as on the phone: Poole keeps the plain names, other gauges add their id. */
    private fun obsKey(id: String) = if (id == POOLE_ID) "obs_cache" else "obs_cache_$id"

    @Synchronized
    fun snapshot(ctx: Context, id: String = selectedId(ctx), now: Long = Instant.now().epochSecond): Snapshot {
        val prefs = Store.prefs(ctx)
        val from = now - 36 * 3600; val to = now + 60 * 3600
        val g = if (id == POOLE_ID) null else GaugeCatalog.find(ctx, id)
        val model = if (g == null) {
            val a = astro ?: AstroTable(ctx.assets.open("poole_astro_10min.bin").readBytes()).also { astro = it }
            val s = surge ?: SurgeModel(ctx.assets.open("surge_model.json").bufferedReader().readText()).also { surge = it }
            Curves.model(a, s, Store.loadWeather(prefs), from, to)
        } else {
            val p = prepared?.takeIf { it.g === g } ?: HarmonicArgs.load(ctx).Prepared(g).also { prepared = it }
            p.curve(from, to)
        }
        val obs = Store.loadObs(prefs, obsKey(id)).filter { it.t >= now - 12 * 3600 }
            .let { o -> g?.dryingBelow?.let { floor -> o.filter { it.h > floor } } ?: o }
        val reading = obs.lastOrNull()?.takeIf { now - it.t <= 45 * 60 }
        val mNow = Curves.at(model, now, 1200)
        val rising = Curves.at(model, now + 1200, 1200)?.let { n -> mNow?.let { n > it } }
        val events = Curves.turningPoints(model, now, now + 48 * 3600)
        return Snapshot(id, name(ctx, id), now, reading?.h ?: mNow, reading?.t, rising, model, obs, events)
    }

    private fun hasNetwork(ctx: Context): Boolean = runCatching {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(true)

    /**
     * Fetches new gauge readings for [id] (and, for Poole, the Bournemouth weather every 3 hours
     * for the surge). Returns null on success, or a short message saying what failed.
     */
    fun fetch(ctx: Context, id: String = selectedId(ctx)): String? {
        if (!hasNetwork(ctx)) return "No connection: showing saved data"
        val prefs = Store.prefs(ctx)
        val now = Instant.now().epochSecond
        val key = obsKey(id)
        val since = maxOf(now - 12 * 3600, (Store.loadObs(prefs, key).lastOrNull()?.t ?: 0) - 3600)
        val g = if (id == POOLE_ID) null else GaugeCatalog.find(ctx, id)
        var err: String? = null
        runCatching {
            val fresh = if (g == null) PooleGauge.fetch(since, readTimeoutMs = 15000, retry = false)
            else EaGauge.fetch(g.measure, g.cdOffset, since, readTimeoutMs = 15000, retry = false)
            Store.mergeObs(prefs, fresh, key)
        }.onFailure { err = "Gauge not reached: model only" }
        if (g == null && now - prefs.getLong("wear_wx_at", 0) > 3 * 3600) {
            runCatching { Store.mergeWeather(prefs, BournemouthWeather.fetch(pastDays = 3, forecastDays = 4)) }
                .onSuccess { prefs.edit().putLong("wear_wx_at", now).apply() }
                .onFailure { if (err == null) err = "Weather not reached: tide only" }
        }
        return err
    }
}
