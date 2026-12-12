package uk.org.lilliput.pooletides

import android.app.Application
import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

// Bright series colours chosen to read on the dark background
val OBS_COLOR = Color(0xFF66BB6A)
val MODEL_COLOR = Color(0xFF64B5F6)
val UKHO_COLOR = Color(0xFFFFA726)
val LAUNCH_COLOR = Color(0xFF26A69A)

/** Spans within [from, to] where the curve is at or above [depth], to the nearest point. */
fun launchWindows(pts: List<TidePoint>, depth: Double, from: Long, to: Long): List<Pair<Long, Long>> {
    val out = mutableListOf<Pair<Long, Long>>()
    var start: Long? = null; var last = from
    for (p in pts) {
        if (p.t < from || p.t > to) continue
        if (p.h >= depth) { if (start == null) start = p.t; last = p.t }
        else if (start != null) { out += start to last; start = null }
    }
    if (start != null) out += start to last
    return out
}

/** Always-dark marine palette. */
private val PooleDark = darkColorScheme(
    primary = Color(0xFF7FD1F0),
    background = Color(0xFF0B1620),
    surface = Color(0xFF0B1620),
    surfaceVariant = Color(0xFF16242F),
    onBackground = Color(0xFFE3EAF0),
    onSurface = Color(0xFFE3EAF0),
    onSurfaceVariant = Color(0xFFA9B8C4),
    outlineVariant = Color(0xFF2A3A47),
    error = Color(0xFFFF8A80),
)
private val LONDON = ZoneId.of("Europe/London")

data class UiState(
    val loading: Boolean = true,
    val observed: List<TidePoint> = emptyList(),
    val model: List<TidePoint> = emptyList(),
    val ukho: List<TidePoint> = emptyList(),
    val ukhoEvents: List<TidePoint> = emptyList(),
    val ukhoStation: String? = null,
    val thirdLabel: String = "UKHO",
    val wtStation: String? = null,
    val nowWeather: Weather? = null,
    val weather: Map<Long, Weather> = emptyMap(),
    val messages: List<String> = emptyList(),
    /** One short line for the main screen when a fetch failed, e.g. "Offline – showing saved data". */
    val status: String? = null,
    /** True when the status line is a real fault rather than just being offline. */
    val statusIsError: Boolean = false,
    /** Full error text, shown from Settings › Error details. */
    val errorDetails: List<String> = emptyList(),
    val dayOffset: Int = 0,
    /** null for Poole Quay, otherwise the gauge picked in the list. */
    val gauge: Gauge? = null,
    /** MET Norway wind forecast for the weather location. */
    val forecast: List<Forecast> = emptyList(),
    /** Name of the fixed weather location from Settings, or null when weather follows the gauge. */
    val weatherPlace: String? = null,
    /** Launch window depth from Settings, metres above chart datum; null when off. */
    val launchDepth: Double? = null,
)

/** How far back and ahead the app keeps and shows data, in days. */
const val DAYS_BACK = 14
const val DAYS_AHEAD = 13
/** Longest the app may keep UKHO Discovery data (ADMIRALTY API terms, clause 5.7). */
const val UKHO_KEEP_S = 24 * 3600L
const val POOLE_QUAY_LAT = 50.7139
const val POOLE_QUAY_LON = -1.9876

class TidesViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("poole_tides", Context.MODE_PRIVATE)
    // loaded on first use, which is on a background thread (publish), never at start-up on the main thread
    private val astro by lazy { AstroTable(app.assets.open("poole_astro_10min.bin").readBytes()) }
    private val surge by lazy { SurgeModel(app.assets.open("surge_model.json").bufferedReader().readText()) }
    private val harmonicArgs by lazy { HarmonicArgs.load(app) }
    val gauges: List<Gauge> by lazy { GaugeCatalog.all(app) }
    var state by mutableStateOf(UiState()); private set

    /** Gauges starred in the picker, shown in its Favourites section. */
    var favourites by mutableStateOf(prefs.getString("favourites", "")!!.split(",").filter { it.isNotBlank() }.toSet())
        private set

    fun toggleFavourite(id: String) {
        favourites = if (id in favourites) favourites - id else favourites + id
        prefs.edit().putString("favourites", favourites.joinToString(",")).apply()
    }

    /**
     * Where the weather comes from: null follows the chosen gauge (Poole Quay for Poole), otherwise
     * a fixed place. Poole's surge model always uses Bournemouth Airport, whatever is set here.
     */
    var weatherPlace: WxPlace?
        get() = if (prefs.getString("wx_loc_mode", "gauge") != "fixed") null else runCatching {
            WxPlace(prefs.getString("wx_loc_name", null) ?: "My location",
                prefs.getFloat("wx_loc_lat", Float.NaN).toDouble().also { require(!it.isNaN()) },
                prefs.getFloat("wx_loc_lon", Float.NaN).toDouble().also { require(!it.isNaN()) })
        }.getOrNull()
        set(v) {
            val e = prefs.edit()
            if (v == null) e.putString("wx_loc_mode", "gauge")
            else e.putString("wx_loc_mode", "fixed").putString("wx_loc_name", v.name)
                .putFloat("wx_loc_lat", v.lat.toFloat()).putFloat("wx_loc_lon", v.lon.toFloat())
            // a new place: drop what was saved for the old one
            prefs.all.keys.filter { it.startsWith("metno_fixed") || it == "wx_cache_fixed" }.forEach { e.remove(it) }
            e.apply()
            cWxShow = null; cFc = emptyList()
            refresh()
        }

    /** Minimum depth for the launch window (m above chart datum), or null for off. */
    var launchDepth: Double?
        get() = prefs.getFloat("launch_depth", Float.NaN).takeIf { !it.isNaN() }?.toDouble()
        set(v) { prefs.edit().putFloat("launch_depth", v?.toFloat() ?: Float.NaN).apply(); state = state.copy(launchDepth = v) }

    /** Gauge chosen in the picker: POOLE_ID or an EA gauge id from gauges.json. */
    var gaugeId: String
        get() = prefs.getString("gauge", POOLE_ID)?.takeIf { it == POOLE_ID || gauges.any { g -> g.id == it } } ?: POOLE_ID
        set(v) {
            prefs.edit().putString("gauge", v).apply()
            cObs = emptyList(); cWx = emptyMap(); cEvents = null; cWt = null; cFc = emptyList()
            state = state.copy(observed = emptyList(), model = emptyList(), ukho = emptyList(), ukhoEvents = emptyList(),
                nowWeather = null, weather = emptyMap(), forecast = emptyList())
            refresh()
        }
    private val gauge: Gauge? get() = gaugeId.takeIf { it != POOLE_ID }?.let { id -> gauges.firstOrNull { it.id == id } }
    private var prepared: HarmonicArgs.Prepared? = null
    private fun predictor(g: Gauge): HarmonicArgs.Prepared =
        prepared?.takeIf { it.g === g } ?: harmonicArgs.Prepared(g).also { prepared = it }
    /** Saved-data keys: Poole keeps the original names (the widget reads them), other gauges add their id. */
    private fun k(base: String, g: Gauge? = gauge) = g?.let { "${base}_${it.id}" } ?: base
    private fun removeAll(prefix: String) = prefs.edit().apply {
        prefs.all.keys.filter { it.startsWith(prefix) }.forEach { remove(it) }
    }.apply()

    var ukhoKey: String
        get() = cleanKey(prefs.getString("ukho_key", "") ?: "")
        set(v) { prefs.edit().putString("ukho_key", cleanKey(v)).apply(); removeAll("ukho_station"); refresh() }

    var worldTidesKey: String
        get() = cleanKey(prefs.getString("wt_key", "") ?: "")
        set(v) { prefs.edit().putString("wt_key", cleanKey(v)).apply(); removeAll("wt_cache"); refresh() }

    /** The About page opens by itself until it has been closed once. */
    var aboutSeen: Boolean
        get() = prefs.getBoolean("about_seen", false)
        set(v) { prefs.edit().putBoolean("about_seen", v).apply() }

    /** Which source draws the third curve: "ukho" (free), "worldtides" (paid) or "admiralty" (tide-table constants). */
    var thirdSource: String
        get() = prefs.getString("third_source", null) ?: if (worldTidesKey.isNotBlank()) "worldtides" else "ukho"
        set(v) { prefs.edit().putString("third_source", v).apply(); refresh() }

    /** The ADMIRALTY tide-table constants are Poole's only: other gauges use UKHO instead. */
    private val effectiveSource: String get() = thirdSource.let { if (it == "admiralty" && gauge != null) "ukho" else it }

    /**
     * UKHO's free tier only returns events from today; keep earlier ones so the curve covers the whole day.
     * The Discovery licence lets the app keep UKHO data for at most 24 hours (terms clause 5.7), so each
     * event carries the time it was fetched and is dropped once that is more than UKHO_KEEP_S old.
     */
    private fun loadUkhoCache(g: Gauge?, now: Long = Instant.now().epochSecond): List<TidePoint> = runCatching {
        val a = org.json.JSONArray(prefs.getString(k("ukho_cache", g), "[]"))
        (0 until a.length()).map { a.getJSONObject(it) }
            .filter { it.optLong("f", 0L) > now - UKHO_KEEP_S }
            .map { TidePoint(it.getLong("t"), it.getDouble("h")) }
    }.getOrDefault(emptyList())

    private fun mergeUkhoCache(fresh: List<TidePoint>, g: Gauge?): List<TidePoint> {
        val now = Instant.now().epochSecond
        val a0 = runCatching { org.json.JSONArray(prefs.getString(k("ukho_cache", g), "[]")) }.getOrDefault(org.json.JSONArray())
        val firstFresh = fresh.minOfOrNull { it.t } ?: Long.MAX_VALUE
        val old = (0 until a0.length()).map { a0.getJSONObject(it) }
            .filter { it.optLong("f", 0L) > now - UKHO_KEEP_S && it.getLong("t") < firstFresh - 1800 }
        val a = org.json.JSONArray()
        (old.map { Triple(it.getLong("t"), it.getDouble("h"), it.getLong("f")) } +
            fresh.map { Triple(it.t, it.h, now) }).sortedBy { it.first }
            .forEach { (t, h, f) -> a.put(org.json.JSONObject().put("t", t).put("h", h).put("f", f)) }
        prefs.edit().putString(k("ukho_cache", g), a.toString()).apply()
        return (old.map { TidePoint(it.getLong("t"), it.getDouble("h")) } + fresh).sortedBy { it.t }
    }

    /** WorldTides costs credits: reuse a fetch for 12 hours. */
    private fun worldTides(key: String, from: Long, g: Gauge?): List<TidePoint> {
        val at = prefs.getLong(k("wt_cache_at", g), 0).takeIf { prefs.getInt(k("wt_cache_v", g), 0) == 2 } ?: 0
        val now = Instant.now().epochSecond
        if (now - at < 12 * 3600) runCatching {
            val a = org.json.JSONArray(prefs.getString(k("wt_cache", g), "[]"))
            val pts = (0 until a.length()).map { val o = a.getJSONObject(it); TidePoint(o.getLong("t"), o.getDouble("h")) }
            if (pts.isNotEmpty()) return pts
        }
        val res = if (g == null) WorldTides.heights(key, from - from % 86400, days = DAYS_BACK + DAYS_AHEAD + 1)
            else WorldTides.heights(key, from - from % 86400, days = DAYS_BACK + DAYS_AHEAD + 1, lat = g.lat, lon = g.lon)
        val pts = res.heights
        val a = org.json.JSONArray(); pts.forEach { a.put(org.json.JSONObject().put("t", it.t).put("h", it.h)) }
        prefs.edit().putString(k("wt_cache", g), a.toString()).putLong(k("wt_cache_at", g), now).putInt(k("wt_cache_v", g), 2)
            .putString(k("wt_station", g), res.station).apply()
        return pts
    }

    private fun mergeObs(fresh: List<TidePoint>, g: Gauge?) = Store.mergeObs(prefs, fresh, k("obs_cache", g))
    private fun mergeWeather(fresh: Map<Long, Weather>, g: Gauge?) = Store.mergeWeather(prefs, fresh, k("wx_cache", g))

    fun goToday() { state = state.copy(dayOffset = 0) }

    fun shiftDay(d: Int) { state = state.copy(dayOffset = (state.dayOffset + d).coerceIn(-DAYS_BACK, DAYS_AHEAD)) }

    private fun loadPoints(key: String): List<TidePoint> = runCatching {
        val a = org.json.JSONArray(prefs.getString(key, "[]"))
        (0 until a.length()).map { val o = a.getJSONObject(it); TidePoint(o.getLong("t"), o.getDouble("h")) }
    }.getOrDefault(emptyList())

    /** True unless Android says there is no network with internet at all (airplane mode, Wi-Fi and data off). */
    private fun hasNetwork(): Boolean = runCatching {
        val cm = getApplication<Application>().getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(true)

    // Latest data for each source; the screen is rebuilt from these whenever one changes.
    private var cObs: List<TidePoint> = emptyList()
    private var cWx: Map<Long, Weather> = emptyMap()
    private var cEvents: List<TidePoint>? = null
    private var cWt: List<TidePoint>? = null
    private var cFc: List<Forecast> = emptyList()
    /** Weather for the fixed place, when one is set (shown instead of cWx; never used by the surge model). */
    private var cWxShow: Map<Long, Weather>? = null
    /** Failures from the last refresh: full text, and whether it was only a lack of network. */
    private val msgs = linkedMapOf<String, Pair<String, Boolean>>()
    private var msgsAt: String = ""

    /** No route, DNS failure, timeout or a dropped connection: the phone is (effectively) offline. */
    private fun isNetworkFailure(t: Throwable): Boolean = generateSequence(t) { it.cause }.any {
        it is java.net.UnknownHostException || it is java.net.ConnectException ||
            it is java.net.SocketTimeoutException || it is java.net.NoRouteToHostException ||
            it is javax.net.ssl.SSLException || it is java.net.SocketException
    }

    private fun fail(key: String, text: String, t: Throwable) {
        msgs[key] = text to isNetworkFailure(t)
        msgsAt = java.time.LocalTime.now(LONDON).format(DateTimeFormatter.ofPattern("HH:mm"))
    }
    private var refreshJob: kotlinx.coroutines.Job? = null

    /** Redraws from whatever is held now. Cheap: all local arithmetic. */
    private suspend fun publish(loading: Boolean) {
        val now = Instant.now().epochSecond
        val from = now - DAYS_BACK * 86400L; val to = now + (DAYS_AHEAD + 1) * 86400L
        val src = effectiveSource
        val g = gauge
        val notes = mutableListOf<String>()
        val failures = msgs.values.toList()
        val status = when {
            failures.isEmpty() -> null
            failures.all { it.second } -> "Offline – showing saved data"
            else -> "Some data could not be updated – see Settings › Error details"
        }
        if (src == "ukho" && ukhoKey.isBlank()) notes += "Add your free UKHO key in Settings to show the third curve."
        if (g != null && thirdSource == "admiralty" && ukhoKey.isNotBlank()) notes += "The ADMIRALTY tide-table curve is for Poole only: showing UKHO here."
        if (src == "worldtides" && worldTidesKey.isBlank()) notes += "Add your WorldTides key in Settings, or switch the third curve to UKHO."
        val wx = cWx; val events = cEvents; val wt = cWt
        val place = weatherPlace
        val wxShow = if (place != null) cWxShow ?: emptyMap() else wx
        // a gauge that dries out reads its bed level at low water: leave those readings off
        val obs = g?.dryingBelow?.let { floor -> cObs.filter { it.h > floor } } ?: cObs
        val (model, third, shm) = withContext(Dispatchers.Default) {
            val shm = if (src == "admiralty") AdmiraltyShm.curve(from, to) else null
            val shape: (Long) -> Double? = if (g == null) astro::heightAt else predictor(g)::heightAt
            Triple(if (g == null) Curves.model(astro, surge, wx, from, to) else predictor(g).curve(from, to),
                shm ?: wt ?: events?.let { Curves.shapedFromEvents(it, shape) } ?: emptyList(), shm)
        }
        state = state.copy(
            loading = loading,
            observed = obs,
            model = model,
            ukhoEvents = events ?: emptyList(),
            ukho = third,
            ukhoStation = prefs.getString(k("ukho_station_name", g), null),
            thirdLabel = if (shm != null) "ADMIRALTY" else if (wt != null) "WorldTides" else "UKHO",
            wtStation = prefs.getString(k("wt_station", g), null),
            nowWeather = wxShow[now - now % 3600],
            weather = wxShow,
            weatherPlace = place?.name,
            launchDepth = launchDepth,
            messages = notes,
            status = status,
            statusIsError = failures.any { !it.second },
            errorDetails = failures.map { it.first }.let { l -> if (l.isEmpty()) l else listOf("Last refresh at $msgsAt") + l },
            gauge = g,
            forecast = cFc,
        )
    }

    /**
     * Shows the saved data and the model straight away, then fetches each source in the
     * background and redraws as each one arrives. With no network it does not try at all.
     */
    fun refresh() {
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            // read the gauge list off the main thread before anything asks which gauge is chosen
            withContext(Dispatchers.IO) { gauges.size }
            val src = effectiveSource
            val g = gauge
            val keys = arrayOf(ukhoKey, worldTidesKey)
            // 1. saved data first, so the chart appears at once
            withContext(Dispatchers.IO) {
                cObs = mergeObs(emptyList(), g)
                cWx = mergeWeather(emptyMap(), g)
                cEvents = if (src == "ukho" && ukhoKey.isNotBlank()) loadUkhoCache(g).takeIf { it.isNotEmpty() } else null
                cWt = if (src == "worldtides" && worldTidesKey.isNotBlank()) loadPoints(k("wt_cache", g)).takeIf { it.isNotEmpty() } else null
                val wp = weatherPlace
                cFc = MetNorway.saved(prefs, if (wp != null) "metno_fixed" else k("metno", g))
                cWxShow = if (wp != null) Store.loadWeather(prefs, "wx_cache_fixed") else null
            }
            msgs.clear()
            if (!hasNetwork()) {
                msgs["offline"] = "Android reports no network connection, so nothing was fetched. Tap Refresh when you are back online." to true
                msgsAt = java.time.LocalTime.now(LONDON).format(DateTimeFormatter.ofPattern("HH:mm"))
                publish(loading = false)
                return@launch
            }
            publish(loading = true)

            // 2. each source on its own, redrawing as it lands
            val now = Instant.now().epochSecond
            val from = now - DAYS_BACK * 86400L
            val gaugeSince = maxOf(from, (cObs.lastOrNull()?.t ?: 0) - 3600)
            val jobs = listOf(
                launch {
                    runCatching { withContext(Dispatchers.IO) {
                        mergeObs(if (g == null) PooleGauge.fetch(gaugeSince) else EaGauge.fetch(g.measure, g.cdOffset, gaugeSince), g)
                    } }
                        .onSuccess { cObs = it }
                        .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it
                            fail("obs", "${g?.name ?: "Poole Quay"} gauge: ${redact(it.message, *keys)}" +
                                if (cObs.isNotEmpty()) " (showing saved readings)" else "", it) }
                    publish(loading = true)
                },
                launch {
                    val wp = weatherPlace ?: return@launch
                    runCatching { withContext(Dispatchers.IO) {
                        Store.mergeWeather(prefs, BournemouthWeather.fetch(lat = wp.lat, lon = wp.lon), "wx_cache_fixed")
                    } }
                        .onSuccess { cWxShow = it }
                        .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it
                            fail("wxf", "Weather at ${wp.name}: ${redact(it.message, *keys)} (showing saved data)", it) }
                    publish(loading = true)
                },
                launch {
                    // Poole always needs Bournemouth for its surge model; other gauges only show it,
                    // so skip it there when a fixed weather place is set
                    if (g != null && weatherPlace != null) return@launch
                    runCatching { withContext(Dispatchers.IO) {
                        mergeWeather(if (g == null) BournemouthWeather.fetch() else BournemouthWeather.fetch(lat = g.lat, lon = g.lon), g)
                    } }
                        .onSuccess { cWx = it }
                        .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it
                            fail("wx", "Weather: ${redact(it.message, *keys)} (showing saved data)", it) }
                    publish(loading = true)
                },
                launch {
                    val wp = weatherPlace
                    val lat = wp?.lat ?: g?.lat ?: POOLE_QUAY_LAT; val lon = wp?.lon ?: g?.lon ?: POOLE_QUAY_LON
                    runCatching { withContext(Dispatchers.IO) {
                        MetNorway.forecast(prefs, if (wp != null) "metno_fixed" else k("metno", g), lat, lon)
                    } }
                        .onSuccess { cFc = it }
                        .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it
                            fail("met", "MET Norway forecast: ${redact(it.message, *keys)}" +
                                if (cFc.isNotEmpty()) " (showing saved forecast)" else "", it) }
                    publish(loading = true)
                },
                launch {
                    val key = ukhoKey
                    if (key.isBlank() || src != "ukho") return@launch
                    runCatching {
                        withContext(Dispatchers.IO) {
                            val id = prefs.getString(k("ukho_station", g), null)
                                ?: (if (g == null) Ukho.findPooleStation(key) else Ukho.findNearestStation(key, g.lat, g.lon)).let { (id, name) ->
                                    prefs.edit().putString(k("ukho_station", g), id).putString(k("ukho_station_name", g), name).apply(); id
                                }
                            mergeUkhoCache(Ukho.events(key, id), g)
                        }
                    }.onSuccess { cEvents = it }
                        .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it
                            fail("uk", "UKHO: ${redact(it.message, *keys)}" +
                                if (cEvents != null) " (showing saved times)" else "", it) }
                    publish(loading = true)
                },
                launch {
                    val key = worldTidesKey
                    if (key.isBlank() || src != "worldtides") return@launch
                    runCatching { withContext(Dispatchers.IO) { worldTides(key, from, g) } }
                        .onSuccess { cWt = it }
                        .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it
                            fail("wt", "WorldTides: ${redact(it.message, *keys)}" +
                                if (cWt != null) " (showing saved curve)" else "", it) }
                    publish(loading = true)
                },
            )
            jobs.forEach { it.join() }
            publish(loading = false)
            // the home-screen widget reads the same saved data: redraw it with the fresh readings
            TideWidget.updateAll(getApplication())
        }
    }

    // last in the class, so every property above is set before the first refresh
    init { refresh() }
}

/** A fixed place for the weather (forecast band and live wind line), chosen in Settings. */
data class WxPlace(val name: String, val lat: Double, val lon: Double)

/** A pasted key may carry line breaks or be pasted twice: keep only the first token. */
fun cleanKey(raw: String): String = raw.trim().split(Regex("\\s+")).firstOrNull().orEmpty()

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = PooleDark) {
                Surface(Modifier.fillMaxSize()) {
                    var flow by remember { mutableStateOf(false) }
                    if (flow) TidalFlowScreen(onBack = { flow = false }) else TidesScreen(onFlow = { flow = true })
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TidesScreen(vm: TidesViewModel = viewModel(), onFlow: () -> Unit = {}) {
    val s = vm.state
    var showSettings by remember { mutableStateOf(false) }
    var showTable by remember { mutableStateOf(false) }
    var showKey by remember { mutableStateOf(false) }
    var showWeather by remember { mutableStateOf(false) }
    var showAbout by remember { mutableStateOf(!vm.aboutSeen) }
    var showPicker by remember { mutableStateOf(false) }
    val place = s.gauge?.name ?: "Poole Quay"
    val wxPlace = s.weatherPlace ?: s.gauge?.name ?: "Bournemouth"
    val dayStart = Instant.now().atZone(LONDON).toLocalDate().plusDays(s.dayOffset.toLong())
    val from = dayStart.atStartOfDay(LONDON).toEpochSecond()
    val to = from + 86400
    // selected minute of the day for the slider; starts at the current time
    var selMin by remember {
        mutableStateOf(java.time.LocalTime.now(LONDON).let { it.hour * 60 + it.minute }.toFloat())
    }
    val selT = from + (selMin * 60).toLong()

    Scaffold(topBar = {
        // the title is the gauge picker
        TopAppBar(title = {
            Text("Tides", maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        }, actions = {
            // gauge selector, left of the menu
            OutlinedButton(onClick = { showPicker = true }, contentPadding = PaddingValues(start = 12.dp, end = 8.dp),
                modifier = Modifier.widthIn(max = 230.dp)) {
                Text(place, Modifier.weight(1f, fill = false), maxLines = 1, fontSize = 15.sp,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                Text(" ▾", fontSize = 15.sp)
            }
            // Flow, Refresh, Settings and About live in a menu, leaving the title room for long gauge names
            var menu by remember { mutableStateOf(false) }
            Box {
                IconButton(onClick = { menu = true }) {
                    Text("☰", fontSize = 24.sp, color = MaterialTheme.colorScheme.primary)
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    listOf<Pair<String, () -> Unit>>(
                        "Flow" to onFlow,
                        "Refresh" to { vm.refresh() },
                        "Settings" to { showSettings = true },
                        "About" to { showAbout = true },
                    ).forEach { (label, action) ->
                        DropdownMenuItem(text = { Text(label, fontSize = 16.sp) }, onClick = { menu = false; action() })
                    }
                }
            }
        })
    }) { pad ->
        Column(Modifier.padding(pad).padding(horizontal = 16.dp).fillMaxSize()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { vm.shiftDay(-1) }, enabled = s.dayOffset > -DAYS_BACK) { Text("◀") }
                Column(Modifier.weight(1f)) {
                    Text(dayStart.format(DateTimeFormatter.ofPattern("EEE d MMM")), fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
                    val (moon, tide) = remember(from) { SunMoon.phase(from + 43200) }
                    Text("$moon · $tide", fontSize = 11.sp, lineHeight = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
                TextButton(onClick = { vm.shiftDay(1) }, enabled = s.dayOffset < DAYS_AHEAD) { Text("▶") }
                OutlinedButton(onClick = { showKey = true }, contentPadding = PaddingValues(horizontal = 12.dp)) { Text("Key") }
                Spacer(Modifier.width(6.dp))
                OutlinedButton(onClick = { showTable = true }, contentPadding = PaddingValues(horizontal = 12.dp)) { Text("HW / LW") }
            }
            s.nowWeather?.let { NowWeather(it, wxPlace, onClick = { showWeather = true }) }
            if (s.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            // The chart takes all the height left after the legend and notes
            // swipe left for the next day, right for the previous one
            var drag by remember { mutableStateOf(0f) }
            TideChart(s, from, to, selT, Modifier.fillMaxWidth().weight(1f).pointerInput(Unit) {
                val threshold = 60.dp.toPx()
                detectHorizontalDragGestures(
                    onDragStart = { drag = 0f },
                    onDragEnd = { if (drag < -threshold) vm.shiftDay(1) else if (drag > threshold) vm.shiftDay(-1); drag = 0f },
                ) { _, dx -> drag += dx }
            })
            WindBand(s.forecast, from, to, Modifier.fillMaxWidth().height(80.dp))
            WeatherIconBand(s.forecast, from, to, Modifier.fillMaxWidth().height(28.dp))
            SelectedReadout(s, selT)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Slider(value = selMin, onValueChange = { selMin = it }, valueRange = 0f..1430f, steps = 142,
                    modifier = Modifier.weight(1f).height(32.dp))
                Spacer(Modifier.width(8.dp))
                // back to today, with the time line at the current time (nearest 10 minutes)
                OutlinedButton(onClick = {
                    vm.goToday()
                    selMin = java.time.LocalTime.now(LONDON).let { ((it.hour * 60 + it.minute + 5) / 10 * 10).coerceAtMost(1430) }.toFloat()
                }, contentPadding = PaddingValues(horizontal = 12.dp)) { Text("Now") }
            }
            s.status?.let {
                Text(it, color = if (s.statusIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 13.sp, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier.clickable { showSettings = true })
            }
            s.messages.forEach { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp) }
            Spacer(Modifier.height(8.dp))
        }
    }
    if (showAbout) AboutDialog { vm.aboutSeen = true; showAbout = false }
    if (showWeather) AlertDialog(onDismissRequest = { showWeather = false },
        title = { Text("$wxPlace weather") },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            WeatherHistory(s.weather, s.weatherPlace?.let { "Open-Meteo at $it" }
                ?: if (s.gauge == null) "Bournemouth Airport" else "Open-Meteo at ${s.gauge.name}")
        } },
        confirmButton = { TextButton(onClick = { showWeather = false }) { Text("Close") } })
    if (showKey) AlertDialog(onDismissRequest = { showKey = false },
        title = { Text("Key") },
        text = {
            Column {
                val g = s.gauge
                Legend(OBS_COLOR, "$place observed (EA gauge)", false)
                Legend(MODEL_COLOR, if (g == null) "Poole model (gauge harmonics + Bournemouth pressure/wind)"
                    else "Prediction (harmonics fitted to a year of this gauge, no weather)", false)
                Legend(UKHO_COLOR, if (s.thirdLabel == "ADMIRALTY") "ADMIRALTY tide tables, Poole Harbour (36A) constants, NP159 method"
                    else if (s.thirdLabel == "WorldTides") "WorldTides ${s.wtStation ?: "(global model)"}"
                    else "UKHO ${s.ukhoStation ?: ""} HW/LW, shaped by our harmonics", true)
                if (s.launchDepth != null) Legend(LAUNCH_COLOR, "Launch window: prediction at or above %.2f m".format(s.launchDepth), true)
                Spacer(Modifier.height(4.dp))
                Text("Darker background: night (sunset to sunrise at the gauge).", fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(8.dp))
                Text(if (g == null) "Heights in metres above Poole chart datum (gauge AOD + 1.32 m). Times are UK local. " +
                    "The grey line and dots mark the time chosen on the slider."
                    else "Heights in metres above chart datum at ${g.name} (gauge AOD + %.2f m".format(g.cdOffset) +
                        (if (g.datumApproximate) ", an estimate: see the gauge list)" else ")") +
                        ". Times are UK local. The prediction is within about ±%.0f cm of the gauge over the year it was fitted to, ".format(g.rms * 100) +
                        "most of that from weather." +
                        (g.dryingBelow?.let { " The gauge dries below %.2f m, so lower readings are not shown.".format(it) } ?: ""),
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(8.dp))
                Text(if (s.thirdLabel == "WorldTides") EA_CREDIT else "$EA_CREDIT $UKHO_CREDIT.",
                    fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = { TextButton(onClick = { showKey = false }) { Text("Close") } })
    if (showTable) AlertDialog(onDismissRequest = { showTable = false },
        title = { Text("High and low waters – " + dayStart.format(DateTimeFormatter.ofPattern("EEE d MMM"))) },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) { HighLowTable(s, from, to) } },
        confirmButton = { TextButton(onClick = { showTable = false }) { Text("Close") } })
    if (showPicker) GaugePicker(vm.gauges, s.gauge?.id ?: POOLE_ID, vm.favourites, vm::toggleFavourite,
        onDismiss = { showPicker = false }) {
        showPicker = false
        if (it != vm.gaugeId) vm.gaugeId = it
    }
    if (showSettings) SettingsDialog(vm.ukhoKey, vm.worldTidesKey, vm.thirdSource, vm.weatherPlace, vm.launchDepth, s.errorDetails,
        onDismiss = { showSettings = false }) { uk, wt, src, wp, depth ->
        if (depth != vm.launchDepth) vm.launchDepth = depth
        if (uk != vm.ukhoKey) vm.ukhoKey = uk
        if (wt != vm.worldTidesKey) vm.worldTidesKey = wt
        if (src != vm.thirdSource) vm.thirdSource = src
        if (wp != vm.weatherPlace) vm.weatherPlace = wp
        showSettings = false
    }
}

private val COMPASS = listOf("N", "NNE", "NE", "ENE", "E", "ESE", "SE", "SSE", "S", "SSW", "SW", "WSW", "W", "WNW", "NW", "NNW")

/** Current Bournemouth wind and pressure, the inputs to the surge correction. */
@Composable
fun NowWeather(w: Weather, place: String, onClick: () -> Unit) {
    val kn = w.windMs * 1.943844
    val dir = COMPASS[(((w.windFromDeg % 360) + 360) % 360 / 22.5 + 0.5).toInt() % 16]
    Column(Modifier.fillMaxWidth().padding(bottom = 4.dp)) {
        Row(Modifier.fillMaxWidth().clickable(onClick = onClick), verticalAlignment = Alignment.CenterVertically) {
            Text("Wind ", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("%s %.0f kn".format(dir, kn), fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.width(20.dp))
            Text("Pressure ", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("%.0f hPa".format(w.mslpHpa), fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        }
        // second line, full width, so neither text is squeezed into a narrow column
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("$place, now ›", fontSize = 12.sp, lineHeight = 14.sp, maxLines = 1,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.clickable(onClick = onClick))
            // Open-Meteo asks for its credit next to the data
            Spacer(Modifier.weight(1f))
            OpenMeteoCredit()
        }
    }
}

/**
 * Pressure and wind at Bournemouth for the last two weeks and the next two days:
 * two stacked plots sharing a time axis, with a line at now.
 */
@Composable
fun WeatherHistory(wx: Map<Long, Weather>, place: String = "Bournemouth Airport") {
    val now = Instant.now().epochSecond
    val from = now - DAYS_BACK * 86400L; val to = now + 2 * 86400L
    val pts = wx.values.filter { it.t in from..to }.sortedBy { it.t }
    if (pts.isEmpty()) { Text("No weather data yet."); return }
    val grid = MaterialTheme.colorScheme.outlineVariant
    val text = MaterialTheme.colorScheme.onSurfaceVariant
    val nowC = MaterialTheme.colorScheme.primary
    val pColor = Color(0xFFCE93D8); val wColor = Color(0xFF4DD0E1)
    Column {
        Column {
            Text("Pressure (hPa)", color = pColor, fontSize = 13.sp)
            Text("Wind (kn), and the direction it blows from", color = wColor, fontSize = 13.sp)
        }
        Canvas(Modifier.fillMaxWidth().height(428.dp)) {
            val left = 36.dp.toPx(); val w = size.width - left
            val gap = 18.dp.toPx(); val axis = 34.dp.toPx()
            val dh = 70.dp.toPx()  // wind direction strip
            val ph = (size.height - 2 * gap - axis - dh) / 2
            fun x(t: Long) = left + w * (t - from).toFloat() / (to - from)
            val paint = android.graphics.Paint().apply { color = text.toArgb(); textSize = 10.sp.toPx(); isAntiAlias = true }
            fun panel(top: Float, values: List<Pair<Long, Double>>, step: Double, c: Color, fmt: String): (Double) -> Float {
                val lo = kotlin.math.floor(values.minOf { it.second } / step) * step
                val hi = maxOf(lo + step, kotlin.math.ceil(values.maxOf { it.second } / step) * step)
                fun y(v: Double) = (top + ph - ph * (v - lo) / (hi - lo)).toFloat()
                var g = lo
                while (g <= hi + 1e-9) {
                    drawLine(grid, Offset(left, y(g)), Offset(size.width, y(g)), 1f)
                    drawContext.canvas.nativeCanvas.drawText(fmt.format(g), 0f, y(g) + 4, paint)
                    g += step
                }
                val p = Path(); var last = 0L
                values.forEachIndexed { i, (t, v) ->
                    if (i == 0 || t - last > 3 * 3600) p.moveTo(x(t), y(v)) else p.lineTo(x(t), y(v)); last = t
                }
                drawPath(p, c, style = Stroke(2.dp.toPx()))
                return ::y
            }
            panel(0f, pts.map { it.t to it.mslpHpa }, 10.0, pColor, "%.0f")
            panel(ph + gap, pts.map { it.t to it.windMs * 1.943844 }, 10.0, wColor, "%.0f")
            // wind direction (where it blows from) as hourly dots on a N-E-S-W-N scale
            val dTop = 2 * ph + 2 * gap
            fun dy(deg: Double) = (dTop + dh * (((deg % 360) + 360) % 360) / 360).toFloat()
            listOf("N", "E", "S", "W", "N").forEachIndexed { i, lab ->
                val y = dTop + dh * i / 4
                drawLine(grid, Offset(left, y), Offset(size.width, y), 1f)
                drawContext.canvas.nativeCanvas.drawText(lab, 0f, y + 4, paint)
            }
            pts.forEach { r -> drawCircle(wColor, 1.8.dp.toPx(), Offset(x(r.t), dy(r.windFromDeg))) }
            // day lines; day numbers centred in each day, then a band naming each month
            val plotBottom = size.height - axis
            val dayRow = plotBottom + 12.dp.toPx()
            val monthTop = plotBottom + 16.dp.toPx()
            val centred = android.graphics.Paint(paint).apply { textAlign = android.graphics.Paint.Align.CENTER }
            var d = Instant.ofEpochSecond(from).atZone(LONDON).toLocalDate()
            while (true) {
                val t0 = d.atStartOfDay(LONDON).toEpochSecond()
                if (t0 > to) break
                val t1 = d.plusDays(1).atStartOfDay(LONDON).toEpochSecond()
                if (t0 >= from) drawLine(grid, Offset(x(t0), 0f), Offset(x(t0), plotBottom), 1f)
                val mid = x((maxOf(t0, from) + minOf(t1, to)) / 2)
                if (t1 - maxOf(t0, from) > 43200 && minOf(t1, to) - t0 > 43200)
                    drawContext.canvas.nativeCanvas.drawText(d.dayOfMonth.toString(), mid, dayRow, centred)
                d = d.plusDays(1)
            }
            var m = Instant.ofEpochSecond(from).atZone(LONDON).toLocalDate().withDayOfMonth(1)
            val monthFmt = DateTimeFormatter.ofPattern("MMMM yyyy")
            while (true) {
                val m0 = m.atStartOfDay(LONDON).toEpochSecond()
                if (m0 > to) break
                val xa = x(maxOf(m0, from)); val xb = x(minOf(m.plusMonths(1).atStartOfDay(LONDON).toEpochSecond(), to))
                drawRect(grid.copy(alpha = 0.35f), Offset(xa, monthTop), androidx.compose.ui.geometry.Size(xb - xa, size.height - monthTop))
                if (m0 >= from) drawLine(text, Offset(xa, plotBottom), Offset(xa, size.height), 1.5f)
                val label = m.format(monthFmt)
                if (xb - xa > centred.measureText(label) + 8)
                    drawContext.canvas.nativeCanvas.drawText(label, (xa + xb) / 2, size.height - 4.dp.toPx(), centred)
                m = m.plusMonths(1)
            }
            drawLine(nowC, Offset(x(now), 0f), Offset(x(now), size.height - axis), 2f,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 6f)))
        }
        Text("Last ${DAYS_BACK} days and next 2 days ($place). Times UK local.",
            fontSize = 12.sp, color = text)
        OpenMeteoCredit()
    }
}

/** Time picked on the slider, and each curve's height then, in the curve colours. */
@Composable
fun SelectedReadout(s: UiState, t: Long) {
    val fmt = DateTimeFormatter.ofPattern("HH:mm").withZone(LONDON)
    Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(fmt.format(Instant.ofEpochSecond(t)), fontSize = 16.sp, fontWeight = FontWeight.Bold)
        listOf(s.observed to OBS_COLOR, s.model to MODEL_COLOR, s.ukho to UKHO_COLOR).forEach { (pts, c) ->
            Spacer(Modifier.width(16.dp))
            val h = Curves.at(pts, t)
            Text(if (h == null) "–" else "%.2f m".format(h), color = c, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
fun Legend(c: Color, label: String, dashed: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 2.dp)) {
        Canvas(Modifier.size(28.dp, 10.dp)) {
            drawLine(c, Offset(0f, size.height / 2), Offset(size.width, size.height / 2), 6f,
                pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(12f, 8f)) else null)
        }
        Spacer(Modifier.width(8.dp)); Text(label, fontSize = 13.sp)
    }
}

/** HW/LW of the third source in [from, to]: WorldTides curve turning points, or UKHO's own events. */
fun thirdTurningPoints(s: UiState, from: Long, to: Long): List<Pair<TidePoint, Boolean>> =
    if (s.thirdLabel != "UKHO") Curves.turningPoints(s.ukho, from, to)
    else {
        val ev = s.ukhoEvents
        ev.mapIndexed { i, p -> p to ((ev.getOrNull(i + 1)?.let { p.h > it.h } ?: ev.getOrNull(i - 1)?.let { p.h > it.h }) ?: true) }
            .filter { it.first.t in from..to }
    }

private data class Label(val text: String, val x: Float, val y: Float, val high: Boolean, val color: Color)

@Composable
fun TideChart(s: UiState, from: Long, to: Long, selT: Long, modifier: Modifier) {
    val modelTp = remember(s.model, from) { Curves.turningPoints(s.model, from, to) }
    // gauge readings are noisy: find highs/lows on a 75-minute running mean
    val obsTp = remember(s.observed, from) { Curves.turningPoints(Curves.smooth(s.observed, 2), from, to) }
    val thirdTp = remember(s.ukho, s.ukhoEvents, from) { thirdTurningPoints(s, from, to) }
    val grid = MaterialTheme.colorScheme.outlineVariant
    val text = MaterialTheme.colorScheme.onSurfaceVariant
    val nowLine = MaterialTheme.colorScheme.primary
    val labelBg = MaterialTheme.colorScheme.background.copy(alpha = 0.8f)
    val selLine = MaterialTheme.colorScheme.onSurface
    Canvas(modifier) {
        // room above and below the plot for HW/LW labels (two rows each)
        val left = 36.dp.toPx(); val bottom = size.height - 18.dp.toPx() - 30.dp.toPx(); val top = 44.dp.toPx()
        val w = size.width - left
        val all = listOf(s.observed, s.model, s.ukho).flatten().filter { it.t in from..to }
        // Axis starts at 0.5 m; it only extends lower if a reading actually goes below that
        val lo = minOf(0.5, kotlin.math.floor((all.minOfOrNull { it.h } ?: 0.5) * 2) / 2)
        val hi = maxOf(2.5, all.maxOfOrNull { it.h } ?: 2.5)
        fun x(t: Long) = left + w * (t - from).toFloat() / (to - from)
        fun y(h: Double) = (bottom - (bottom - top) * (h - lo) / (hi - lo)).toFloat()
        val paint = android.graphics.Paint().apply { color = text.toArgb(); textSize = 11.sp.toPx(); isAntiAlias = true }
        // grid every 0.1 m, stronger and labelled every 0.5 m; for big-range ports every 0.5 m, labelled every 1 m
        val big = hi - lo > 4.0
        val minor = if (big) 5 else 1; val major = if (big) 10 else 5
        var tenth = kotlin.math.ceil(lo * 10 / minor).toInt() * minor
        while (tenth <= hi * 10 + 1e-6) {
            val gh = tenth / 10.0
            if (tenth % major == 0) {
                drawLine(grid, Offset(left, y(gh)), Offset(size.width, y(gh)), 1.5f)
                drawContext.canvas.nativeCanvas.drawText("%.1f".format(gh), 0f, y(gh) + 4, paint)
            } else drawLine(grid.copy(alpha = 0.35f), Offset(left, y(gh)), Offset(size.width, y(gh)), 1f)
            tenth += minor
        }
        // night: before sunrise and after sunset at the gauge, darker
        val lat0 = s.gauge?.lat ?: POOLE_QUAY_LAT; val lon0 = s.gauge?.lon ?: POOLE_QUAY_LON
        val night = Color.Black.copy(alpha = 0.32f)
        for (d in listOf(from, from + 43200, to)) SunMoon.sunTimes(d, lat0, lon0)?.let { (rise, set) ->
            val dayStartUtc = Math.floorDiv(d, 86400L) * 86400L
            listOf(dayStartUtc to rise, set to dayStartUtc + 86400).forEach { (a, b) ->
                val xa = x(maxOf(a, from)); val xb = x(minOf(b, to))
                if (xb > xa) drawRect(night, Offset(xa, top), androidx.compose.ui.geometry.Size(xb - xa, bottom - top))
            }
        }
        // launch window: a dashed line at the chosen height and a green band where the prediction reaches it
        s.launchDepth?.let { dep ->
            if (dep in lo..hi) drawLine(LAUNCH_COLOR, Offset(left, y(dep)), Offset(size.width, y(dep)), 1.5.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f)))
            for ((a, b) in launchWindows(s.model, dep, from, to))
                drawRect(LAUNCH_COLOR.copy(alpha = 0.22f), Offset(x(a), top), androidx.compose.ui.geometry.Size(x(b) - x(a), bottom - top))
        }
        val hourBase = bottom + 14.dp.toPx()
        val reserved = mutableListOf<android.graphics.RectF>()
        for (hr in 0..24 step 3) {
            val t = from + hr * 3600L
            drawLine(grid, Offset(x(t), top), Offset(x(t), bottom), 1f)
            if (hr < 24) {
                drawContext.canvas.nativeCanvas.drawText("%02d".format(hr), x(t) + 2, hourBase, paint)
                reserved += android.graphics.RectF(x(t), hourBase - paint.textSize, x(t) + paint.measureText("00") + 4, hourBase + 2)
            }
        }
        fun series(pts: List<TidePoint>, c: Color, dashed: Boolean) {
            val p = Path(); var started = false; var last = 0L
            for (pt in pts) {
                if (pt.t < from - 3600 || pt.t > to + 3600) continue
                if (!started || pt.t - last > 3600) p.moveTo(x(pt.t), y(pt.h)) else p.lineTo(x(pt.t), y(pt.h))
                started = true; last = pt.t
            }
            drawPath(p, c, style = Stroke(width = 3.dp.toPx(),
                pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(18f, 10f)) else null))
        }
        clipRectSafe(left, size.width, top, bottom) {
            series(s.ukho, UKHO_COLOR, true)
            series(s.model, MODEL_COLOR, false)
            series(s.observed, OBS_COLOR, false)
        }
        val now = Instant.now().epochSecond
        if (now in from..to) drawLine(nowLine, Offset(x(now), top), Offset(x(now), bottom), 2f,
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 6f)))
        drawTurningLabels(obsTp.map { it to OBS_COLOR } + modelTp.map { it to MODEL_COLOR } + thirdTp.map { it to UKHO_COLOR }, ::x, ::y,
            left, size.width, 2f, size.height - 2f, reserved, labelBg,
            curves = listOf(s.observed, s.model, s.ukho).map { c ->
                c.filter { it.t in from..to }.map { Offset(x(it.t), y(it.h)) }
            })
        // slider time: a vertical line with a dot where it crosses each curve
        drawLine(selLine.copy(alpha = 0.7f), Offset(x(selT), top), Offset(x(selT), bottom), 1.5.dp.toPx())
        listOf(s.observed to OBS_COLOR, s.model to MODEL_COLOR, s.ukho to UKHO_COLOR).forEach { (pts, c) ->
            Curves.at(pts, selT)?.let { h ->
                drawCircle(selLine, 5.dp.toPx(), Offset(x(selT), y(h)))
                drawCircle(c, 3.5.dp.toPx(), Offset(x(selT), y(h)))
            }
        }
    }
}

private val HHMM = DateTimeFormatter.ofPattern("HH:mm").withZone(LONDON)

/**
 * Labels each high/low with its height (m) above its time, in its curve's colour.
 * Highs or lows of the different curves that fall close together form a group, and a
 * group's labels go side by side in one row, in time order, clear of every curve
 * (above the highest curve for highs, below the lowest for lows). A label that can't
 * join such a row takes the first free slot near its point, preferring one that
 * leaves the curves visible. A label with no free slot is left off rather than drawn
 * over another.
 */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawTurningLabels(
    pts: List<Pair<Pair<TidePoint, Boolean>, Color>>, x: (Long) -> Float, y: (Double) -> Float,
    minX: Float, maxX: Float, minY: Float, maxY: Float,
    reserved: List<android.graphics.RectF>, bg: Color,
    curves: List<List<Offset>> = emptyList(),
) {
    fun hidesCurve(r: android.graphics.RectF) = curves.any { c -> c.any { r.contains(it.x, it.y) } }
    val paint = android.graphics.Paint().apply { textSize = 11.sp.toPx(); isAntiAlias = true; isFakeBoldText = true }
    val lineH = paint.fontSpacing
    val gap = 6.dp.toPx()
    val sep = 4.dp.toPx()
    val blockH = lineH * 2
    val placed = reserved.toMutableList()
    val bgPaint = android.graphics.Paint().apply { color = bg.toArgb(); isAntiAlias = true }
    pts.forEach { (tp, color) -> drawCircle(color, 3.dp.toPx(), Offset(x(tp.first.t), y(tp.first.h))) }

    class Lbl(val p: TidePoint, val high: Boolean, val color: Color) {
        val l1 = "%.2f m".format(p.h)
        val l2 = HHMM.format(Instant.ofEpochSecond(p.t))
        val w = maxOf(paint.measureText(l1), paint.measureText(l2))
    }
    fun draw(b: Lbl, l: Float, top: Float) {
        placed += android.graphics.RectF(l - 2, top, l + b.w + 2, top + blockH)
        paint.color = b.color.toArgb()
        val c = drawContext.canvas.nativeCanvas
        // dark backing so curves and grid lines pass behind the text
        c.drawRoundRect(l - 3, top, l + b.w + 3, top + blockH, 4.dp.toPx(), 4.dp.toPx(), bgPaint)
        c.drawText(b.l1, l + (b.w - paint.measureText(b.l1)) / 2, top + lineH * 0.8f, paint)
        c.drawText(b.l2, l + (b.w - paint.measureText(b.l2)) / 2, top + lineH * 1.8f, paint)
    }
    fun fits(r: android.graphics.RectF) =
        r.top >= minY && r.bottom <= maxY && placed.none { android.graphics.RectF.intersects(it, r) }

    // group same-type turning points within 2 h of the group's first
    val all = pts.map { (tp, color) -> Lbl(tp.first, tp.second, color) }.sortedBy { it.p.t }
    val groups = mutableListOf<MutableList<Lbl>>()
    for (b in all) {
        val g = groups.lastOrNull { it.first().high == b.high && b.p.t - it.first().p.t <= 2 * 3600 }
        if (g != null) g += b else groups += mutableListOf(b)
    }
    val single = mutableListOf<Lbl>()
    for (g in groups) {
        if (g.size < 2) { single += g; continue }
        val total = g.sumOf { it.w.toDouble() }.toFloat() + sep * (g.size - 1)
        val cx = g.map { x(it.p.t) }.average().toFloat()
        val left = (cx - total / 2).coerceIn(minX, maxX - total)
        val span = curves.flatten().filter { it.x in (left - 3)..(left + total + 3) }.map { it.y } +
            g.map { y(it.p.h) }
        val high = g.first().high
        val top = if (high) span.min() - gap - blockH else span.max() + gap
        val row = android.graphics.RectF(left - 3, top, left + total + 3, top + blockH)
        if (!fits(row)) { single += g; continue }
        var l = left
        for (b in g) { draw(b, l, top); l += b.w + sep }
    }
    // the rest: nearest free slot, label the extreme points first so main peaks get the best slots
    for (b in single.sortedByDescending { kotlin.math.abs(it.p.h - 1.6) }) {
        val px = x(b.p.t); val py = y(b.p.h)
        val l = (px - b.w / 2).coerceIn(minX, maxX - b.w)
        // half-label steps so a label can slip just past a nearby curve
        val above = (0..6).map { k -> py - gap - blockH - k * blockH / 2 }
        val below = (0..6).map { k -> py + gap + k * blockH / 2 }
        val slots = if (b.high) above + below else below + above
        fun rect(t: Float) = android.graphics.RectF(l - 2, t, l + b.w + 2, t + blockH)
        val top = slots.firstOrNull { fits(rect(it)) && !hidesCurve(rect(it)) }
            ?: slots.firstOrNull { fits(rect(it)) } ?: continue
        draw(b, l, top)
    }
}

private inline fun androidx.compose.ui.graphics.drawscope.DrawScope.clipRectSafe(
    l: Float, r: Float, t: Float, b: Float, block: () -> Unit,
) = drawContext.canvas.run { save(); clipRect(l, t, r, b); block(); restore() }

@Composable
fun HighLowTable(s: UiState, from: Long, to: Long) {
    val fmt = DateTimeFormatter.ofPattern("HH:mm").withZone(LONDON)
    // gauge readings are noisy: same 75-minute running mean as the chart labels
    val actual = remember(s.observed, from) { Curves.turningPoints(Curves.smooth(s.observed, 2), from, to) }
    val model = Curves.turningPoints(s.model, from, to)
    val third = thirdTurningPoints(s, from, to)
    Row(Modifier.fillMaxWidth().padding(top = 4.dp)) {
        HighLowColumn("Actual (gauge)", OBS_COLOR, actual, fmt, Modifier.weight(1f))
        HighLowColumn(if (s.gauge == null) "Poole model" else "Prediction", MODEL_COLOR, model, fmt, Modifier.weight(1f))
        HighLowColumn(s.thirdLabel, UKHO_COLOR, third, fmt, Modifier.weight(1f))
    }
    s.launchDepth?.let { dep ->
        val w = launchWindows(s.model, dep, from, to)
        Spacer(Modifier.height(10.dp))
        Text("Launch window (prediction at or above %.2f m)".format(dep), color = LAUNCH_COLOR, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        if (w.isEmpty()) Text("Not reached today", fontSize = 12.sp)
        w.forEach { (a, b) -> Text("${fmt.format(Instant.ofEpochSecond(a))} – ${fmt.format(Instant.ofEpochSecond(b))}", fontSize = 12.sp) }
    }
    val (rise, set) = SunMoon.sunTimes(from + 43200, s.gauge?.lat ?: POOLE_QUAY_LAT, s.gauge?.lon ?: POOLE_QUAY_LON) ?: (0L to 0L)
    if (rise > 0) {
        Spacer(Modifier.height(10.dp))
        val (moon, tide) = SunMoon.phase(from + 43200)
        Text("Sunrise ${fmt.format(Instant.ofEpochSecond(rise))} · sunset ${fmt.format(Instant.ofEpochSecond(set))} · $moon ($tide)",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Spacer(Modifier.height(8.dp))
}

@Composable
private fun HighLowColumn(title: String, color: Color, tps: List<Pair<TidePoint, Boolean>>,
                          fmt: DateTimeFormatter, modifier: Modifier) {
    Column(modifier) {
        Text(title, color = color, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        if (tps.isEmpty()) Text("–", fontSize = 12.sp)
        tps.forEach { (p, high) ->
            Text("${if (high) "HW" else "LW"} ${fmt.format(Instant.ofEpochSecond(p.t))}", fontSize = 12.sp)
            Text("%.2f m".format(p.h), fontSize = 12.sp, modifier = Modifier.padding(start = 22.dp, bottom = 2.dp))
        }
    }
}

const val CONTACT_EMAIL = "pooletideapp@trayfoot.co.uk"

/** About page: what the app shows, where the data comes from, contact and disclaimer. */
@Composable
fun AboutDialog(onClose: () -> Unit) {
    var showCredits by remember { mutableStateOf(false) }
    var showPrivacy by remember { mutableStateOf(false) }
    if (showCredits) { AttributionsDialog { showCredits = false }; return }
    if (showPrivacy) { PrivacyDialog { showPrivacy = false }; return }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val version = remember {
        runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: ""
    }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    AlertDialog(onDismissRequest = onClose,
        title = { Text("About Actual Tides UK") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Version $version", fontSize = 12.sp, color = muted)
                Spacer(Modifier.height(8.dp))
                Text("Tide heights for Poole Quay: the Environment Agency gauge, our own prediction from 17 years " +
                    "of gauge readings corrected for Bournemouth Airport pressure and wind, and a third curve from " +
                    "UKHO, the ADMIRALTY tide tables or WorldTides. Tap the gauge name at the top to switch to another " +
                    "UK tide gauge, and star the ones you use in Favourites.", fontSize = 14.sp)
                Spacer(Modifier.height(12.dp))
                Text("Contact", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                Text(CONTACT_EMAIL, fontSize = 14.sp, color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable {
                        runCatching {
                            ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_SENDTO,
                                android.net.Uri.parse("mailto:$CONTACT_EMAIL"))
                                .putExtra(android.content.Intent.EXTRA_SUBJECT, "Actual Tides UK $version"))
                        }
                    }.padding(vertical = 4.dp))
                Spacer(Modifier.height(12.dp))
                Text("Disclaimer", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                Text("Actual Tides UK is for general information only and must not be used for navigation. " +
                    "Predictions are estimates and actual water levels can differ by tens of centimetres or more, " +
                    "especially in strong winds, storm surges or unusual pressure. Gauge readings and third-party data " +
                    "can be late, missing or wrong. Always check official sources, such as the ADMIRALTY tide tables, " +
                    "Poole Harbour Commissioners and local notices, and use your own judgement. The app is provided " +
                    "as is, without warranty, and the authors accept no liability for any loss or damage arising from its use.",
                    fontSize = 13.sp)
                Spacer(Modifier.height(12.dp))
                Text("Data: Environment Agency, Open-Meteo, MET Norway, UK Hydrographic Office (ADMIRALTY), WorldTides and NOAA.",
                    fontSize = 12.sp, color = muted)
                Spacer(Modifier.height(6.dp))
                Text("Wind and pressure line: weather data by Open-Meteo.com (CC BY 4.0).", fontSize = 12.sp, color = muted)
                OpenMeteoCredit()
                Spacer(Modifier.height(6.dp))
                Text("Wind forecast band: $METNO_CREDIT", fontSize = 12.sp, color = muted)
                Spacer(Modifier.height(6.dp))
                Text("Tidal flow map: $COPERNICUS_CREDIT Map © OpenStreetMap contributors, seamarks OpenSeaMap (CC BY-SA). " +
                    "Coastline: Natural Earth.", fontSize = 12.sp, color = muted)
                Text("Data sources and credits ›", fontSize = 14.sp, color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable { showCredits = true }.padding(vertical = 6.dp))
                Text("Privacy policy ›", fontSize = 14.sp, color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable { showPrivacy = true }.padding(vertical = 6.dp))
                Text("WorldTides copyright notices ›", fontSize = 14.sp, color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable { openUrl(ctx, "https://www.worldtides.info/copyright") }.padding(vertical = 6.dp))
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("OK") } })
}

fun openUrl(ctx: Context, url: String) {
    runCatching { ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))) }
}

/** Credit line Open-Meteo's CC BY 4.0 terms ask for next to any Open-Meteo data. */
@Composable
fun OpenMeteoCredit() {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    Text("Live weather data by Open-Meteo.com", fontSize = 11.sp, lineHeight = 13.sp, maxLines = 1,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.clickable { openUrl(ctx, "https://open-meteo.com/") })
}

const val METNO_CREDIT = "Weather forecast from the Norwegian Meteorological Institute (MET Norway), licensed under CC BY 4.0; shown as weather symbols, wind arrows, mean and gust speeds in knots and air temperatures."
/** Exact acknowledgement the ADMIRALTY API terms (clause 2.3) require. */
const val UKHO_CREDIT = "Contains ADMIRALTY® data: © Crown copyright and database right"
const val EA_CREDIT = "This uses Environment Agency flood and river level data from the real-time data API (Beta)."

/** Attributions: the credit and licence each data source asks for, with links. */
@Composable
fun AttributionsDialog(onClose: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val link = MaterialTheme.colorScheme.primary
    @Composable fun Head(t: String) { Spacer(Modifier.height(12.dp)); Text(t, fontWeight = FontWeight.Bold, fontSize = 14.sp) }
    @Composable fun Body(t: String) = Text(t, fontSize = 13.sp)
    @Composable fun Link(t: String, url: String) = Text(t, fontSize = 13.sp, color = link,
        modifier = Modifier.clickable { openUrl(ctx, url) }.padding(vertical = 3.dp))
    AlertDialog(onDismissRequest = onClose,
        title = { Text("Data sources and credits") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Environment Agency", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                Body("Poole Quay gauge (station 44232) and the other tide gauges in the gauge list. $EA_CREDIT Contains public sector information licensed under the Open Government Licence v3.0. The Poole model and the other gauges' predictions were fitted to Environment Agency gauge records.")
                Link("Open Government Licence v3.0", "https://www.nationalarchives.gov.uk/doc/open-government-licence/version/3/")
                Link("EA real-time flood-monitoring API", "https://environment.data.gov.uk/flood-monitoring/doc/reference")

                Head("UK Hydrographic Office (ADMIRALTY)")
                Body("$UKHO_CREDIT. UKHO high and low waters come from the ADMIRALTY UK Tidal API using your own key, and are kept on this phone for no more than 24 hours. The ADMIRALTY tide-table option uses harmonic constants for Poole Harbour (36A) from the ADMIRALTY Tide Tables.")
                Link("ADMIRALTY Developer Portal", "https://developer.admiralty.co.uk")

                Head("Open-Meteo")
                Body("Weather data by Open-Meteo.com, licensed under CC BY 4.0. Forecasts include data from national weather services, including the UK Met Office (CC BY-SA 4.0), DWD and ECMWF (CC BY 4.0).")
                Link("open-meteo.com", "https://open-meteo.com/")
                Link("Open-Meteo licence and data sources", "https://open-meteo.com/en/licence")
                Link("CC BY 4.0", "https://creativecommons.org/licenses/by/4.0/")

                Head("MET Norway")
                Body("$METNO_CREDIT The wind band under the tide curve is the Locationforecast for the chosen gauge's position.")
                Link("api.met.no", "https://api.met.no/")
                Link("CC BY 4.0", "https://creativecommons.org/licenses/by/4.0/")

                Head("WorldTides")
                Body("WorldTides predictions use your own key. Tidal predictions are covered by various copyrights.")
                Link("WorldTides copyright notices", "https://www.worldtides.info/copyright")

                Head("Copernicus Marine Service")
                Body("$COPERNICUS_CREDIT The tidal flow map uses tidal harmonics fitted to the model's hourly surface currents, under the Copernicus Marine Service licence.")
                Link("NW European Shelf analysis and forecast", "https://doi.org/10.48670/moi-00054")
                Link("Copernicus Marine licence", "https://marine.copernicus.eu/user-corner/service-commitments-and-licence")

                Head("OpenStreetMap and OpenSeaMap")
                Body("The chart behind the tidal flow map: map data © OpenStreetMap contributors, available under the Open Database Licence; seamarks from OpenSeaMap (CC BY-SA). Tiles are fetched only for the area on screen and kept on the phone for a week.")
                Link("OpenStreetMap copyright", "https://www.openstreetmap.org/copyright")
                Link("OpenSeaMap", "https://www.openseamap.org")

                Head("Natural Earth")
                Body("Coastline on the tidal flow map: Natural Earth 10 m land, public domain.")
                Link("naturalearthdata.com", "https://www.naturalearthdata.com/")

                Head("NOAA NCEI")
                Body("The surge model was fitted to Bournemouth Airport observations from: Menne, M. J. et al. (2023). Global Historical Climatology Network-Hourly (GHCNh), station UKI0000EGHH. NOAA National Centers for Environmental Information. doi:10.25921/jp3d-3v19.")
                Link("GHCNh at NOAA NCEI", "https://doi.org/10.25921/jp3d-3v19")

                Head("Software")
                Body("Tidal harmonics fitted with UTide (Codiga 2011; Python port, MIT licence).")
                Link("UTide on GitHub", "https://github.com/wesleybowman/UTide")
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Back") } })
}

/** Step-by-step instructions for getting the UKHO and WorldTides keys, with links. */
@Composable
fun KeyHelpDialog(onClose: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val linkColor = MaterialTheme.colorScheme.primary
    @Composable fun Link(text: String, url: String) = Text(text, fontSize = 14.sp, color = linkColor,
        modifier = Modifier.clickable {
            runCatching { ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))) }
        }.padding(vertical = 4.dp))
    @Composable fun Step(n: Int, text: String) = Text("$n. $text", fontSize = 13.sp, modifier = Modifier.padding(vertical = 2.dp))
    AlertDialog(onDismissRequest = onClose,
        title = { Text("Getting the API keys") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("UKHO (free)", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                Link("developer.admiralty.co.uk", "https://developer.admiralty.co.uk")
                Step(1, "Sign up for a free account on the ADMIRALTY Developer Portal and sign in.")
                Step(2, "Open Products, choose UK Tidal API – Discovery and subscribe. The Discovery tier is free.")
                Step(3, "Go to your Profile. Under Subscriptions, press Show next to the Primary key.")
                Step(4, "Copy the key and paste it into UKHO subscription key in Settings, then press Save.")
                Link("Open my Profile page", "https://developer.admiralty.co.uk/profile")
                Spacer(Modifier.height(16.dp))
                Text("WorldTides (paid)", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                Link("worldtides.info", "https://www.worldtides.info")
                Step(1, "Register for an account at worldtides.info and sign in.")
                Step(2, "Buy credits if you need them. Each refresh uses credits; the app caches results for 12 hours.")
                Step(3, "Open the API key page from your account and copy the key.")
                Step(4, "Paste it into WorldTides key in Settings, choose WorldTides as the third curve, then press Save.")
                Link("Open the API key page", "https://www.worldtides.info/apikey")
                Spacer(Modifier.height(12.dp))
                Text("Keys are stored only on this phone. Don't share them; if one leaks, regenerate it on the provider's site.",
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Close") } })
}

@Composable
fun SettingsDialog(ukho: String, worldTides: String, source: String, place: WxPlace?, launch: Double?, errors: List<String>,
                   onDismiss: () -> Unit, onSave: (String, String, String, WxPlace?, Double?) -> Unit) {
    var depthText by remember { mutableStateOf(launch?.let { "%.2f".format(it) } ?: "") }
    var fixed by remember { mutableStateOf(place != null) }
    var wp by remember { mutableStateOf(place) }
    var showPlacePicker by remember { mutableStateOf(false) }
    if (showPlacePicker) PlacePickerDialog(wp, onDismiss = { showPlacePicker = false }) { wp = it; fixed = true; showPlacePicker = false }
    var uk by remember { mutableStateOf(ukho) }
    var wt by remember { mutableStateOf(worldTides) }
    var src by remember { mutableStateOf(source) }
    val hidden = androidx.compose.ui.text.input.PasswordVisualTransformation()
    var showHelp by remember { mutableStateOf(false) }
    if (showHelp) KeyHelpDialog { showHelp = false }
    var showErrors by remember { mutableStateOf(false) }
    if (showErrors) AlertDialog(onDismissRequest = { showErrors = false },
        title = { Text("Error details") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                errors.forEach { Text(it, fontSize = 13.sp, modifier = Modifier.padding(bottom = 8.dp)) }
            }
        },
        confirmButton = { TextButton(onClick = { showErrors = false }) { Text("Close") } })
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text("Settings") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Launch window", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                Text("Shades the times the predicted tide is at or above this height, e.g. enough water at a slipway " +
                    "or over a sill. Leave blank for off.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(depthText, { depthText = it.filter { c -> c.isDigit() || c == '.' }.take(5) }, singleLine = true,
                    label = { Text("Height above chart datum (m)") },
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal))
                Spacer(Modifier.height(12.dp))
                Text("Weather location", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                Text("For the wind forecast band and the live wind line. Poole's own model always uses Bournemouth Airport.",
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = !fixed, onClick = { fixed = false })
                    Text("Tide gauge position", fontSize = 14.sp)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = fixed, onClick = { if (wp != null) fixed = true else showPlacePicker = true })
                    Text(wp?.let { "${it.name} (%.3f, %.3f)".format(it.lat, it.lon) } ?: "A place I choose", fontSize = 14.sp,
                        modifier = Modifier.weight(1f))
                }
                OutlinedButton(onClick = { showPlacePicker = true }, modifier = Modifier.padding(start = 12.dp)) {
                    Text(if (wp == null) "Choose a place on the map" else "Change place")
                }
                Spacer(Modifier.height(12.dp))
                Text("Third curve", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                listOf("ukho" to "UKHO (free)", "admiralty" to "ADMIRALTY tide tables (no key)", "worldtides" to "WorldTides (paid)").forEach { (value, label) ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = src == value, onClick = { src = value })
                        Text(label, fontSize = 14.sp)
                    }
                }
                Spacer(Modifier.height(4.dp))
                OutlinedButton(onClick = { showHelp = true }) { Text("How to get the API keys") }
                Spacer(Modifier.height(8.dp))
                Text("UKHO: free key from the ADMIRALTY Developer Portal (UK Tidal API, Discovery tier).", fontSize = 13.sp)
                OutlinedTextField(uk, { uk = it }, singleLine = true, label = { Text("UKHO subscription key") },
                    visualTransformation = hidden)
                Spacer(Modifier.height(12.dp))
                Text("WorldTides key (paid credits), used when the third curve is set to WorldTides.",
                    fontSize = 13.sp)
                OutlinedTextField(wt, { wt = it }, singleLine = true, label = { Text("WorldTides key") },
                    visualTransformation = hidden)
                Spacer(Modifier.height(8.dp))
                Text("Keys are stored only on this phone.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(12.dp))
                OutlinedButton(onClick = { showErrors = true }, enabled = errors.isNotEmpty()) {
                    Text(if (errors.isEmpty()) "No errors" else "Error details (${errors.size - 1})")
                }
            }
        },
        confirmButton = { TextButton(onClick = { onSave(uk, wt, src, if (fixed) wp else null, depthText.toDoubleOrNull()) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}

/**
 * The gauge list: a search box, Favourites (starred gauges), Poole Quay, then every other
 * gauge by region, clockwise round Great Britain from Scilly. Tap ☆ to star a gauge.
 */
@Composable
fun GaugePicker(gauges: List<Gauge>, selected: String, favourites: Set<String>, onToggleFavourite: (String) -> Unit,
                onDismiss: () -> Unit, onPick: (String) -> Unit) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    var query by remember { mutableStateOf("") }
    var mapView by remember { mutableStateOf(false) }
    val pooleDetail = "Full Poole model with Bournemouth weather"
    fun detail(g: Gauge) = "Fit ±%.0f cm".format(g.rms * 100) +
        (if (g.datumApproximate) " · chart datum estimated" else "") +
        (if (g.dryingBelow != null) " · dries at low water" else "")
    @Composable fun Header(t: String) {
        Text(t, fontWeight = FontWeight.Bold, fontSize = 13.sp, color = muted,
            modifier = Modifier.padding(top = 10.dp, bottom = 2.dp))
    }
    @Composable fun Item(id: String, name: String, detail: String) {
        val sel = id == selected
        val fav = id in favourites
        Row(Modifier.fillMaxWidth()
            .background(if (sel) MaterialTheme.colorScheme.surfaceVariant else Color.Transparent),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).clickable { onPick(id) }.padding(horizontal = 8.dp, vertical = 6.dp)) {
                Text(name, fontSize = 15.sp, fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal,
                    color = if (sel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                Text(detail, fontSize = 11.sp, color = muted, lineHeight = 13.sp)
            }
            Text(if (fav) "★" else "☆", fontSize = 22.sp,
                color = if (fav) Color(0xFFFFCA28) else muted,
                modifier = Modifier.clickable { onToggleFavourite(id) }.padding(horizontal = 10.dp, vertical = 6.dp))
        }
    }
    AlertDialog(onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Tide gauge", Modifier.weight(1f))
                // list or map
                listOf(false to "List", true to "Map").forEach { (m, label) ->
                    if (mapView == m) Button(onClick = {}, contentPadding = PaddingValues(horizontal = 12.dp)) { Text(label) }
                    else OutlinedButton(onClick = { mapView = m }, contentPadding = PaddingValues(horizontal = 12.dp)) { Text(label) }
                    Spacer(Modifier.width(4.dp))
                }
            }
        },
        text = {
            if (mapView) Column {
                GaugeMap(gauges, selected, favourites, Modifier.fillMaxWidth().height(440.dp), onPick)
                Text("Pinch to zoom, tap a dot to choose that gauge. Gold dots are favourites.",
                    fontSize = 11.sp, color = muted, modifier = Modifier.padding(top = 6.dp))
            } else Column {
                OutlinedTextField(query, { query = it }, singleLine = true, label = { Text("Search") },
                    modifier = Modifier.fillMaxWidth())
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    val q = query.trim()
                    if (q.isNotEmpty()) {
                        if ("poole".contains(q, true) || "poole quay".contains(q, true)) Item(POOLE_ID, "Poole Quay", pooleDetail)
                        val hits = gauges.filter { it.name.contains(q, true) || it.region.contains(q, true) }
                        hits.forEach { Item(it.id, it.name, "${it.region} · ${detail(it)}") }
                        if (hits.isEmpty() && !"poole quay".contains(q, true)) Text("No gauge matches \"$q\".", fontSize = 13.sp, color = muted)
                    } else {
                        val favs = (listOf(POOLE_ID) + gauges.map { it.id }).filter { it in favourites }
                        if (favs.isNotEmpty()) {
                            Header("Favourites")
                            favs.forEach { id ->
                                val g = gauges.firstOrNull { it.id == id }
                                if (g == null) Item(POOLE_ID, "Poole Quay", pooleDetail) else Item(g.id, g.name, detail(g))
                            }
                        } else Text("Tap ☆ to add a gauge to Favourites.", fontSize = 12.sp, color = muted,
                            modifier = Modifier.padding(top = 8.dp))
                        Header("Poole")
                        Item(POOLE_ID, "Poole Quay", pooleDetail)
                        gauges.groupBy { it.region }.forEach { (region, list) ->
                            Header(region)
                            list.forEach { Item(it.id, it.name, detail(it)) }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text("Each gauge shows its Environment Agency readings, a prediction from harmonics fitted to a " +
                        "year of those readings, and UKHO or WorldTides for the nearest port if you have a key. " +
                        "Chart datum comes from the National Tide Gauge Network where there is one; elsewhere it is " +
                        "estimated from the fit and the network gauges nearby, so it may be out by 10–20 cm.",
                        fontSize = 11.sp, color = muted, lineHeight = 13.sp)
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } })
}

/**
 * MET Norway wind forecast under the tide curve, on the same time axis: for each 3-hour
 * block an arrow pointing the way the wind blows, coloured by strength, with the speed in
 * knots in a circle at its middle and the air temperature (°C) below. Blocks with no forecast (the past, or beyond MET Norway's range) are left empty.
 */
@Composable
fun WindBand(fc: List<Forecast>, from: Long, to: Long, modifier: Modifier) {
    val text = MaterialTheme.colorScheme.onSurfaceVariant
    val grid = MaterialTheme.colorScheme.outlineVariant
    Canvas(modifier) {
        val left = 36.dp.toPx(); val w = size.width - left
        fun x(t: Long) = left + w * (t - from).toFloat() / (to - from)
        val paint = android.graphics.Paint().apply { color = text.toArgb(); textSize = 10.sp.toPx(); isAntiAlias = true }
        drawContext.canvas.nativeCanvas.drawText("Wind", 0f, size.height * 0.30f, paint)
        drawContext.canvas.nativeCanvas.drawText("kn", 0f, size.height * 0.30f + paint.fontSpacing, paint)
        for (hr in 0..24 step 3) drawLine(grid, Offset(x(from + hr * 3600L), 0f), Offset(x(from + hr * 3600L), size.height), 1f)
        val inDay = fc.filter { it.t in from - 3 * 3600..to + 3 * 3600 }
        if (inDay.isEmpty()) {
            val msg = if (fc.isEmpty()) "No wind forecast yet" else "No wind forecast for this day"
            drawContext.canvas.nativeCanvas.drawText(msg, left + 8.dp.toPx(), size.height / 2 + 4, paint)
            return@Canvas
        }
        val bold = android.graphics.Paint(paint).apply {
            isFakeBoldText = true; textSize = 11.sp.toPx(); textAlign = android.graphics.Paint.Align.CENTER
        }
        bold.textSize = 9.sp.toPx()
        val tempPaint = android.graphics.Paint(paint).apply { textSize = 11.sp.toPx(); textAlign = android.graphics.Paint.Align.CENTER }
        val tempH = tempPaint.fontSpacing
        // arrow across the top part of the band, the speed in a small circle at its middle,
        // then the gust and the temperature below
        val cy = (size.height - 2 * tempH) / 2
        val r = minOf(cy - 1.dp.toPx(), w / 8 * 0.42f)          // half the arrow length
        val circle = 7.dp.toPx()
        for (b in 0 until 8) {
            val t = from + (b * 3 + 1) * 3600L + 1800   // middle of the block
            val f = inDay.minByOrNull { kotlin.math.abs(it.t - t) }?.takeIf { kotlin.math.abs(it.t - t) <= 3 * 3600 } ?: continue
            val kn = f.windMs * 1.943844
            val c = windColor(kn)
            val cx = x(t)
            // arrow along the direction the wind blows towards (from + 180), screen y down
            val a = Math.toRadians(f.windFromDeg + 180)
            val dx = (kotlin.math.sin(a) * r).toFloat(); val dy = (-kotlin.math.cos(a) * r).toFloat()
            val tail = Offset(cx - dx, cy - dy); val tip = Offset(cx + dx, cy + dy)
            val sw = 2.5.dp.toPx()
            drawLine(c, tail, tip, sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
            for (s in listOf(2.5, -2.5)) {
                val h = a + s
                drawLine(c, tip, Offset(tip.x + (kotlin.math.sin(h) * r * 0.45).toFloat(), tip.y - (kotlin.math.cos(h) * r * 0.45).toFloat()),
                    sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
            }
            drawCircle(c, circle, Offset(cx, cy))
            bold.color = android.graphics.Color.BLACK
            drawContext.canvas.nativeCanvas.drawText("%.0f".format(kn), cx, cy - (bold.ascent() + bold.descent()) / 2, bold)
            f.gustMs?.let {
                val g = it * 1.943844
                tempPaint.color = windColor(g).toArgb()
                drawContext.canvas.nativeCanvas.drawText("G%.0f".format(g), cx, size.height - tempH - 2.dp.toPx(), tempPaint)
            }
            f.tempC?.let {
                tempPaint.color = text.toArgb()
                drawContext.canvas.nativeCanvas.drawText("%.0f°C".format(it), cx, size.height - 2.dp.toPx(), tempPaint)
            }
        }
    }
}

/** Light to strong wind: blue, green, yellow, orange, red (Beaufort 0-3, 4, 5, 6, 7+). */
fun windColor(kn: Double): Color = when {
    kn < 11 -> Color(0xFF64B5F6)
    kn < 17 -> Color(0xFF81C784)
    kn < 22 -> Color(0xFFFFEE58)
    kn < 28 -> Color(0xFFFFA726)
    else -> Color(0xFFEF5350)
}

/** Pick the fixed weather place: tap the map for the point, and give it a name. */
@Composable
fun PlacePickerDialog(start: WxPlace?, onDismiss: () -> Unit, onDone: (WxPlace) -> Unit) {
    var lat by remember { mutableStateOf(start?.lat) }
    var lon by remember { mutableStateOf(start?.lon) }
    var name by remember { mutableStateOf(start?.name ?: "My location") }
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text("Weather location") },
        text = {
            Column {
                PointPickerMap(lat, lon, Modifier.fillMaxWidth().height(380.dp)) { la, lo -> lat = la; lon = lo }
                Text(if (lat == null) "Pinch to zoom, then tap the map to place the pin."
                    else "%.4f, %.4f – tap again to move it.".format(lat, lon),
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 6.dp))
                OutlinedTextField(name, { name = it.take(30) }, singleLine = true, label = { Text("Name") },
                    modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            TextButton(enabled = lat != null && lon != null, onClick = {
                onDone(WxPlace(name.trim().ifEmpty { "My location" }, lat!!, lon!!))
            }) { Text("Use this place") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}
