package uk.org.lilliput.pooletides

import android.content.Context
import android.content.SharedPreferences
import java.time.Instant

/**
 * Saved gauge readings and Bournemouth weather, shared by the app screen and the
 * home-screen widget. Both keep the last DAYS_BACK days.
 */
object Store {
    fun prefs(ctx: Context): SharedPreferences = ctx.getSharedPreferences("poole_tides", Context.MODE_PRIVATE)

    fun loadObs(prefs: SharedPreferences): List<TidePoint> = runCatching {
        val a = org.json.JSONArray(prefs.getString("obs_cache", "[]"))
        (0 until a.length()).map { val o = a.getJSONObject(it); TidePoint(o.getLong("t"), o.getDouble("h")) }
    }.getOrDefault(emptyList())

    /** Merge fresh gauge readings into the saved ones, keep the last two weeks, and save. */
    @Synchronized
    fun mergeObs(prefs: SharedPreferences, fresh: List<TidePoint>): List<TidePoint> {
        val cutoff = Instant.now().epochSecond - DAYS_BACK * 86400
        val merged = (loadObs(prefs) + fresh).associateBy { it.t }.values.filter { it.t >= cutoff }.sortedBy { it.t }
        if (fresh.isNotEmpty() || merged.size != loadObs(prefs).size) {
            val a = org.json.JSONArray(); merged.forEach { a.put(org.json.JSONObject().put("t", it.t).put("h", it.h)) }
            prefs.edit().putString("obs_cache", a.toString()).apply()
        }
        return merged
    }

    fun loadWeather(prefs: SharedPreferences): Map<Long, Weather> = runCatching {
        val a = org.json.JSONArray(prefs.getString("wx_cache", "[]"))
        (0 until a.length()).map { val o = a.getJSONObject(it)
            Weather(o.getLong("t"), o.getDouble("p"), o.getDouble("s"), o.getDouble("d")) }
    }.getOrDefault(emptyList()).associateBy { it.t }

    /** Same for Bournemouth weather: past hours are kept, forecast hours replaced by the newest fetch. */
    @Synchronized
    fun mergeWeather(prefs: SharedPreferences, fresh: Map<Long, Weather>): Map<Long, Weather> {
        val cutoff = Instant.now().epochSecond - DAYS_BACK * 86400
        val merged = (loadWeather(prefs) + fresh).filterKeys { it >= cutoff }
        val a = org.json.JSONArray()
        merged.values.sortedBy { it.t }.forEach {
            a.put(org.json.JSONObject().put("t", it.t).put("p", it.mslpHpa).put("s", it.windMs).put("d", it.windFromDeg))
        }
        prefs.edit().putString("wx_cache", a.toString()).apply()
        return merged
    }
}
