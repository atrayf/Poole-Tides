package uk.org.lilliput.pooletides

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.concurrent.thread

/**
 * Home-screen widget: the height at Poole Quay now (rising or falling), the next high and
 * low waters, and a small curve from 6 hours ago to 42 hours ahead (today and tomorrow) with
 * depth lines every 0.5 m.
 *
 * Everything is worked out on the phone from the Poole Tides model (our harmonics plus the
 * saved Bournemouth weather), so it works offline. The latest gauge reading is used for
 * "now" when it is under 45 minutes old. On each update (about every 30 minutes, the
 * shortest Android allows) it first draws from saved data, then fetches new gauge readings
 * and, if more than 3 hours old, new weather, and draws again. UKHO data is not used here,
 * so the 24-hour UKHO limit is unaffected.
 */
class TideWidget : AppWidgetProvider() {

    /**
     * Nothing here runs on the main thread: loading the model and drawing can take a moment,
     * and a slow gauge or weather fetch used to keep the broadcast open past Android's
     * limit, which shows as "Poole Tides isn't responding". The broadcast is released after
     * at most [BROADCAST_LIMIT_MS] even if a fetch is still going.
     */
    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        val pending = goAsync()
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        fun finish() { if (done.compareAndSet(false, true)) pending.finish() }
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ finish() }, BROADCAST_LIMIT_MS)
        thread(name = "tide-widget") {
            try {
                runCatching { drawAll(ctx, mgr, ids) }
                if (fetch(ctx)) runCatching { drawAll(ctx, mgr, ids) }
            } finally { finish() }
        }
    }

    override fun onAppWidgetOptionsChanged(ctx: Context, mgr: AppWidgetManager, id: Int, newOptions: Bundle) {
        val pending = goAsync()
        thread(name = "tide-widget") { try { runCatching { drawAll(ctx, mgr, intArrayOf(id)) } } finally { pending.finish() } }
    }

    companion object {
        private val LONDON = ZoneId.of("Europe/London")
        /** Well inside the 60 s Android gives a background broadcast. */
        private const val BROADCAST_LIMIT_MS = 40_000L
        private val HM = DateTimeFormatter.ofPattern("HH:mm")
        private val DAY = DateTimeFormatter.ofPattern("EEE")
        private const val OBS = 0xFF66BB6A.toInt()
        private const val MODEL = 0xFF64B5F6.toInt()
        private const val GRID = 0xFF2A3A47.toInt()
        private const val DIM = 0xFFA9B8C4.toInt()
        private const val TEXT = 0xFFE3EAF0.toInt()

        @Volatile private var astro: AstroTable? = null
        @Volatile private var surge: SurgeModel? = null

        /** Redraws every Poole Tides widget, e.g. after the app has fetched fresh data. */
        fun updateAll(ctx: Context) {
            val mgr = AppWidgetManager.getInstance(ctx)
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, TideWidget::class.java))
            if (ids.isNotEmpty()) thread(name = "tide-widget") { runCatching { drawAll(ctx, mgr, ids) } }
        }

        private fun hasNetwork(ctx: Context): Boolean = runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
            caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }.getOrDefault(true)

        /** Fetches new gauge readings (and weather every 3 h). True if anything new arrived. */
        private fun fetch(ctx: Context): Boolean {
            if (!hasNetwork(ctx)) return false
            val prefs = Store.prefs(ctx)
            val now = Instant.now().epochSecond
            var got = false
            val since = maxOf(now - DAYS_BACK * 86400L, (Store.loadObs(prefs).lastOrNull()?.t ?: 0) - 3600)
            runCatching { Store.mergeObs(prefs, PooleGauge.fetch(since, readTimeoutMs = 12000, retry = false)) }.onSuccess { got = true }
            if (now - prefs.getLong("widget_wx_at", 0) > 3 * 3600) {
                runCatching { Store.mergeWeather(prefs, BournemouthWeather.fetch()) }.onSuccess {
                    prefs.edit().putLong("widget_wx_at", now).apply(); got = true
                }
            }
            return got
        }

        private fun models(ctx: Context): Pair<AstroTable, SurgeModel> {
            val a = astro ?: AstroTable(ctx.assets.open("poole_astro_10min.bin").readBytes()).also { astro = it }
            val s = surge ?: SurgeModel(ctx.assets.open("surge_model.json").bufferedReader().readText()).also { surge = it }
            return a to s
        }

        @Synchronized
        private fun drawAll(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
            val (astro, surge) = models(ctx)
            val prefs = Store.prefs(ctx)
            val now = Instant.now().epochSecond
            val wx = Store.loadWeather(prefs)
            val obs = Store.loadObs(prefs).filter { it.t >= now - 8 * 3600 }
            val model = Curves.model(astro, surge, wx, now - 36 * 3600, now + 60 * 3600)
            val events = Curves.turningPoints(model, now, now + 48 * 3600)
            for (id in ids) mgr.updateAppWidget(id, views(ctx, mgr, id, now, obs, model, events))
        }

        private fun views(ctx: Context, mgr: AppWidgetManager, id: Int, now: Long, obs: List<TidePoint>,
                          model: List<TidePoint>, events: List<Pair<TidePoint, Boolean>>): RemoteViews {
            val v = RemoteViews(ctx.packageName, R.layout.widget_tide)
            fun hm(t: Long) = Instant.ofEpochSecond(t).atZone(LONDON).format(HM)

            // Height now: a recent gauge reading if there is one, else the model
            val gauge = obs.lastOrNull()?.takeIf { now - it.t <= 45 * 60 }
            val mNow = Curves.at(model, now, 1200)
            val rising = Curves.at(model, now + 1200, 1200)?.let { n -> mNow?.let { n > it } }
            val hNow = gauge?.h ?: mNow
            v.setTextViewText(R.id.w_height, hNow?.let { "%.2f m".format(it) } ?: "–")
            v.setTextViewText(R.id.w_trend, when (rising) { true -> "▲ rising"; false -> "▼ falling"; null -> "" })
            v.setTextViewText(R.id.w_source, if (gauge != null) "Gauge at ${hm(gauge.t)}" else "Model at ${hm(now)}")

            val lines = events.take(3).joinToString("\n") { (p, high) ->
                "%s  %s  %.1f m".format(if (high) "HW" else "LW", hm(p.t), p.h)
            }
            v.setTextViewText(R.id.w_events, lines.ifEmpty { "No tide data" })

            // Curve only when the widget is tall enough (2 rows or more)
            val opts = mgr.getAppWidgetOptions(id)
            val wDp = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH).takeIf { it > 0 } ?: 250
            val hDp = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT).takeIf { it > 0 } ?: 110
            if (hDp >= 100) {
                val dm = ctx.resources.displayMetrics
                val chartHdp = (hDp - 64).coerceIn(36, 160)
                val bw = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, (wDp - 16).toFloat(), dm).toInt().coerceIn(100, 1400)
                val bh = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, chartHdp.toFloat(), dm).toInt().coerceIn(40, 600)
                v.setImageViewBitmap(R.id.w_chart, chart(bw, bh, dm.density, now, obs, model, events))
                v.setViewVisibility(R.id.w_chart, View.VISIBLE)
            } else v.setViewVisibility(R.id.w_chart, View.GONE)

            val open = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            v.setOnClickPendingIntent(R.id.w_root, open)
            return v
        }

        /** Curve from 6 h ago to 42 h ahead: model in blue, gauge in green, a line at now, day names at midnight. */
        private fun chart(w: Int, h: Int, density: Float, now: Long, obs: List<TidePoint>,
                          model: List<TidePoint>, events: List<Pair<TidePoint, Boolean>>): Bitmap {
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val from = now - 6 * 3600; val to = now + 42 * 3600
            val m = model.filter { it.t in from..to }
            val o = obs.filter { it.t in from..to }
            if (m.isEmpty()) return bmp
            val lo = 0.0; val hi = maxOf(2.4, (m + o).maxOf { it.h } + 0.1)
            val labelH = 11 * density
            val top = labelH + 2 * density; val bottom = h - labelH - 2 * density
            fun x(t: Long) = w * (t - from).toFloat() / (to - from)
            fun y(v: Double) = (bottom - (bottom - top) * (v - lo) / (hi - lo)).toFloat()
            val p = Paint(Paint.ANTI_ALIAS_FLAG)
            p.textSize = 10 * density

            // depth lines every 0.5 m, labelled down the left edge (every 1 m if the chart is short)
            val labelEvery = if ((bottom - top) / (hi / 0.5) >= 12 * density) 1 else 2
            p.textAlign = Paint.Align.LEFT
            var k = 1
            while (k * 0.5 <= hi) {
                val yy = y(k * 0.5)
                if (yy >= top) {
                    p.color = GRID; p.strokeWidth = density
                    c.drawLine(0f, yy, w.toFloat(), yy, p)
                    if (k % labelEvery == 0) { p.color = DIM; c.drawText("%.1f".format(k * 0.5), 2 * density, yy - 2 * density, p) }
                }
                k++
            }
            p.color = GRID; c.drawLine(0f, y(0.0), w.toFloat(), y(0.0), p)

            // hour ticks every 6 h along the bottom, labelled in UK time
            p.textAlign = Paint.Align.CENTER
            var t = (from / 3600 + 1) * 3600
            while (t < to) {
                val z = Instant.ofEpochSecond(t).atZone(LONDON)
                if (z.hour % 6 == 0) {
                    // midnight gets a brighter line and the day's name
                    p.color = if (z.hour == 0) DIM else GRID; p.strokeWidth = density
                    c.drawLine(x(t), top, x(t), bottom, p)
                    p.color = DIM
                    c.drawText(if (z.hour == 0) z.format(DAY) else "%02d".format(z.hour), x(t), h - 2 * density, p)
                }
                t += 3600
            }

            fun line(pts: List<TidePoint>, color: Int, width: Float) {
                if (pts.size < 2) return
                val path = Path(); var gap = true; var last = 0L
                for (pt in pts) {
                    if (gap || pt.t - last > 3600) path.moveTo(x(pt.t), y(pt.h)) else path.lineTo(x(pt.t), y(pt.h))
                    gap = false; last = pt.t
                }
                p.style = Paint.Style.STROKE; p.color = color; p.strokeWidth = width
                c.drawPath(path, p); p.style = Paint.Style.FILL
            }
            line(m, MODEL, 2 * density)
            line(o, OBS, 2 * density)

            // now
            p.color = TEXT; p.strokeWidth = density
            p.pathEffect = DashPathEffect(floatArrayOf(3 * density, 3 * density), 0f)
            c.drawLine(x(now), top, x(now), bottom, p)
            p.pathEffect = null

            // high and low water dots with their times
            p.textSize = 10 * density
            // over two days the two peaks of a double high water sit close: label only one if they would overlap
            val lastEnd = mutableMapOf(true to -1e9f, false to -1e9f)
            for ((e, high) in events) {
                if (e.t !in from..to) continue
                p.color = MODEL; c.drawCircle(x(e.t), y(e.h), 3 * density, p)
                val half = p.measureText("00:00") / 2 + 2 * density
                if (x(e.t) - half < lastEnd.getValue(high)) continue
                lastEnd[high] = x(e.t) + half
                p.color = TEXT
                p.textAlign = when { x(e.t) < 20 * density -> Paint.Align.LEFT; x(e.t) > w - 20 * density -> Paint.Align.RIGHT; else -> Paint.Align.CENTER }
                val ty = if (high) y(e.h) - 5 * density else y(e.h) + 13 * density
                c.drawText(Instant.ofEpochSecond(e.t).atZone(LONDON).format(HM), x(e.t), ty.coerceIn(labelH, h.toFloat() - labelH), p)
            }
            return bmp
        }
    }
}
