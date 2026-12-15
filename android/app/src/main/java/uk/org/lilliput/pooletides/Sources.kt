package uk.org.lilliput.pooletides

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

/**
 * Added to the EA gauge's m AOD readings to give metres above Poole chart datum.
 * 1.32 m is the offset the Lilliput app calibrated against WorldTides (April 2026);
 * it matches UKHO low waters better than the nominal 1.40 m.
 */
const val CD_BELOW_ODN = 1.32

private fun get(url: String, headers: Map<String, String> = emptyMap(), readTimeoutMs: Int = 15000): String {
    val c = URL(url).openConnection() as HttpURLConnection
    // short connect timeout: with no working connection this fails in seconds, not minutes
    c.connectTimeout = 8000; c.readTimeout = readTimeoutMs
    headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
    try {
        if (c.responseCode !in 200..299) error("HTTP ${c.responseCode} from ${URL(url).host}")
        return c.inputStream.bufferedReader().readText()
    } finally { c.disconnect() }
}

/** Environment Agency gauge 44232 (POOLE RNLI, by Poole Quay), 15-minute, m AOD. */
object PooleGauge {
    fun fetch(sinceEpoch: Long, readTimeoutMs: Int = 30000, retry: Boolean = true): List<TidePoint> =
        EaGauge.fetch("44232-level-1-i-15_min-mAOD", CD_BELOW_ODN, sinceEpoch, readTimeoutMs, retry)
}

/** Any Environment Agency tide gauge measure in m AOD; [cdOffset] turns it into metres above chart datum. */
object EaGauge {
    fun fetch(measure: String, cdOffset: Double, sinceEpoch: Long, readTimeoutMs: Int = 30000, retry: Boolean = true): List<TidePoint> {
        val base = "https://environment.data.gov.uk/flood-monitoring/id/measures/$measure/readings"
        val since = Instant.ofEpochSecond(sinceEpoch).toString()
        // the EA API is sometimes slow to answer: allow 30 s, and try again only if it
        // connected but was slow (not when there is no connection at all)
        val url = "$base?since=$since&_sorted&_limit=5000"
        val body = try { get(url, readTimeoutMs = readTimeoutMs) } catch (e: java.net.SocketTimeoutException) {
            if (!retry || e.message?.contains("connect", ignoreCase = true) == true) throw e
            get(url, readTimeoutMs = readTimeoutMs)
        }
        val items = JSONObject(body).getJSONArray("items")
        return (0 until items.length()).mapNotNull {
            val o = items.getJSONObject(it)
            val v = o.optDouble("value", Double.NaN)
            if (v.isNaN()) null
            else TidePoint(Instant.parse(o.getString("dateTime")).epochSecond, v + cdOffset)
        }.sortedBy { it.t }
    }
}

/**
 * Hourly MSL pressure and 10 m wind at Bournemouth Airport from Open-Meteo
 * (free, no key): recent past plus 7-day forecast, used to drive the surge model.
 * Other gauges use the same call at their own position, for display only.
 */
object BournemouthWeather {
    fun fetch(pastDays: Int = 14, forecastDays: Int = 14, lat: Double = 50.78, lon: Double = -1.8425): Map<Long, Weather> {
        val url = "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
            "&hourly=pressure_msl,wind_speed_10m,wind_direction_10m&wind_speed_unit=ms" +
            "&past_days=$pastDays&forecast_days=$forecastDays&timezone=GMT"
        val h = JSONObject(get(url)).getJSONObject("hourly")
        val t = h.getJSONArray("time"); val p = h.getJSONArray("pressure_msl")
        val s = h.getJSONArray("wind_speed_10m"); val d = h.getJSONArray("wind_direction_10m")
        val out = HashMap<Long, Weather>()
        for (i in 0 until t.length()) {
            if (p.isNull(i) || s.isNull(i) || d.isNull(i)) continue
            val e = LocalDateTime.parse(t.getString(i)).toEpochSecond(ZoneOffset.UTC)
            out[e] = Weather(e, p.getDouble(i), s.getDouble(i), d.getDouble(i))
        }
        return out
    }
}

/**
 * UKHO ADMIRALTY UK Tidal API, free Discovery tier. Needs a free subscription key from
 * https://developer.admiralty.co.uk . Heights are metres above chart datum.
 */
object Ukho {
    private const val BASE = "https://admiraltyapi.azure-api.net/uktidalapi/api/V1"

    /**
     * Finds the Poole station id. UKHO lists "Poole (Entrance)" (0036) and
     * "POOLE HARBOUR" (0036A, at Poole Quay); prefer the harbour/quay station.
     */
    fun findPooleStation(key: String): Pair<String, String> {
        val features = JSONObject(get("$BASE/Stations", mapOf("Ocp-Apim-Subscription-Key" to key)))
            .getJSONArray("features")
        val poole = (0 until features.length()).map { features.getJSONObject(it).getJSONObject("properties") }
            .filter { it.optString("Name").contains("POOLE", ignoreCase = true) }
        val best = poole.firstOrNull { it.optString("Id") == "0036A" }
            ?: poole.firstOrNull { it.optString("Name").contains("HARBOUR", true) || it.optString("Name").contains("QUAY", true) }
            ?: poole.firstOrNull()
            ?: error("No Poole station in UKHO list")
        return best.getString("Id") to best.getString("Name")
    }

    /** The UKHO station nearest to a gauge, from the station list's GeoJSON points. */
    fun findNearestStation(key: String, lat: Double, lon: Double): Pair<String, String> {
        val features = JSONObject(get("$BASE/Stations", mapOf("Ocp-Apim-Subscription-Key" to key)))
            .getJSONArray("features")
        val cosLat = kotlin.math.cos(Math.toRadians(lat))
        val best = (0 until features.length()).map { features.getJSONObject(it) }.minByOrNull { f ->
            val c = f.getJSONObject("geometry").getJSONArray("coordinates")
            val dx = (c.getDouble(0) - lon) * cosLat; val dy = c.getDouble(1) - lat
            dx * dx + dy * dy
        } ?: error("UKHO station list is empty")
        val p = best.getJSONObject("properties")
        return p.getString("Id") to p.getString("Name")
    }

    fun events(key: String, stationId: String): List<TidePoint> {
        val arr = JSONArray(get("$BASE/Stations/$stationId/TidalEvents?duration=7",
            mapOf("Ocp-Apim-Subscription-Key" to key)))
        return (0 until arr.length()).mapNotNull {
            val o = arr.getJSONObject(it)
            if (!o.has("Height") || o.isNull("Height")) return@mapNotNull null
            val dt = o.getString("DateTime").let { s -> if (s.endsWith("Z")) s.dropLast(1) else s }
            TidePoint(LocalDateTime.parse(dt).toEpochSecond(ZoneOffset.UTC), o.getDouble("Height"))
        }
    }
}

/**
 * WorldTides API v3 (paid, credit-based). Continuous heights every 10 min above chart
 * datum at Poole Town Quay. With lat/lon alone WorldTides uses its global model, which
 * smooths away Poole's double high water; stationDistance asks it to use a tide station
 * within that many km instead. https://www.worldtides.info/apidocs
 */
object WorldTides {
    class Result(val heights: List<TidePoint>, val station: String?)

    fun heights(key: String, startEpoch: Long, days: Int = 7, lat: Double = 50.7139, lon: Double = -1.9876): Result {
        val url = "https://www.worldtides.info/api/v3?heights&start=$startEpoch&length=${days * 86400}" +
            "&step=600&lat=$lat&lon=$lon&stationDistance=15&datum=CD&key=" + java.net.URLEncoder.encode(key, "UTF-8")
        val o = JSONObject(get(url))
        if (o.optInt("status", 200) != 200) error(o.optString("error", "WorldTides error"))
        val h = o.getJSONArray("heights")
        val pts = (0 until h.length()).map { val x = h.getJSONObject(it); TidePoint(x.getLong("dt"), x.getDouble("height")) }
        return Result(pts, o.optString("station").takeIf { it.isNotBlank() })
    }
}

/** Removes any API key from an error message before it is shown on screen. */
fun redact(msg: String?, vararg keys: String): String {
    var m = msg ?: "request failed"
    for (k in keys) if (k.length >= 6) m = m.replace(k, "•••")
    return m.lines().first()
}

/** One forecast time from MET Norway: wind (m/s, direction it blows from) and air temperature. */
data class Forecast(val t: Long, val windMs: Double, val windFromDeg: Double, val tempC: Double?,
                    /** Gust speed, m/s (the complete forecast has it; null if not given). */
                    val gustMs: Double? = null,
                    /** MET Norway symbol for the next hour (or 6 hours), e.g. "partlycloudy_night", "lightrain". */
                    val symbol: String? = null)

/**
 * MET Norway Locationforecast 2.0 (complete, which adds gusts), free, no key, CC BY 4.0. Their terms ask for an
 * identifying User-Agent, coordinates to at most 4 decimals, no repeat request before the
 * Expires time, and If-Modified-Since with the previous Last-Modified. The last answer is
 * kept per place in the app's preferences so a refresh within its lifetime costs nothing.
 * https://api.met.no/weatherapi/locationforecast/2.0/documentation
 */
object MetNorway {
    private val HTTP_DATE = java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME

    fun forecast(prefs: android.content.SharedPreferences, key: String, lat: Double, lon: Double): List<Forecast> {
        val now = System.currentTimeMillis()
        val body0 = prefs.getString("${key}_body", null)
        val expires = prefs.getLong("${key}_expires", 0)
        if (body0 != null && now < expires) return parse(body0)
        val url = "https://api.met.no/weatherapi/locationforecast/2.0/complete?lat=%.4f&lon=%.4f"
            .format(java.util.Locale.ROOT, lat, lon)
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 15000
        c.setRequestProperty("User-Agent", MapTiles.USER_AGENT)
        val lastMod = prefs.getString("${key}_lastmod", null)
        if (body0 != null && lastMod != null) c.setRequestProperty("If-Modified-Since", lastMod)
        try {
            val exp = c.getHeaderField("Expires")?.let {
                runCatching { java.time.ZonedDateTime.parse(it, HTTP_DATE).toInstant().toEpochMilli() }.getOrNull()
            } ?: (now + 30 * 60_000L)
            // never ask again within 10 minutes, whatever the header says
            val nextOk = maxOf(exp, now + 10 * 60_000L)
            when (c.responseCode) {
                304 -> { prefs.edit().putLong("${key}_expires", nextOk).apply(); return parse(body0!!) }
                in 200..299 -> {
                    val body = c.inputStream.bufferedReader().readText()
                    prefs.edit().putString("${key}_body", body).putLong("${key}_expires", nextOk)
                        .putString("${key}_lastmod", c.getHeaderField("Last-Modified")).apply()
                    return parse(body)
                }
                else -> error("HTTP ${c.responseCode} from api.met.no")
            }
        } finally { c.disconnect() }
    }

    /** The saved forecast for a place, without any network. */
    fun saved(prefs: android.content.SharedPreferences, key: String): List<Forecast> =
        prefs.getString("${key}_body", null)?.let { runCatching { parse(it) }.getOrNull() } ?: emptyList()

    fun parse(body: String): List<Forecast> {
        val ts = JSONObject(body).getJSONObject("properties").getJSONArray("timeseries")
        return (0 until ts.length()).mapNotNull { i ->
            val o = ts.getJSONObject(i)
            val d = o.getJSONObject("data").getJSONObject("instant").getJSONObject("details")
            if (!d.has("wind_speed") || !d.has("wind_from_direction")) return@mapNotNull null
            val data = o.getJSONObject("data")
            val sym = listOf("next_1_hours", "next_6_hours", "next_12_hours").firstNotNullOfOrNull { k ->
                data.optJSONObject(k)?.optJSONObject("summary")?.optString("symbol_code")?.takeIf { it.isNotBlank() }
            }
            Forecast(Instant.parse(o.getString("time")).epochSecond, d.getDouble("wind_speed"),
                d.getDouble("wind_from_direction"), if (d.has("air_temperature")) d.getDouble("air_temperature") else null,
                if (d.has("wind_speed_of_gust")) d.getDouble("wind_speed_of_gust") else null, sym)
        }
    }
}
