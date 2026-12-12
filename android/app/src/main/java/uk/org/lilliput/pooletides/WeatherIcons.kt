package uk.org.lilliput.pooletides

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.sin

private val SUN = Color(0xFFFFCA28)
private val MOON = Color(0xFFE0E6EA)
private val CLOUD = Color(0xFFB0BEC5)
private val DARK_CLOUD = Color(0xFF78909C)
private val RAIN = Color(0xFF4FC3F7)
private val SNOW = Color(0xFFFFFFFF)
private val BOLT = Color(0xFFFFEE58)

/**
 * Weather symbols above the tide curve, one per 3-hour block on the chart's time axis, from
 * the MET Norway symbol codes (drawn here, not their icon set): sun or moon, cloud, rain,
 * sleet, snow, thunder and fog.
 */
@Composable
fun WeatherIconBand(fc: List<Forecast>, from: Long, to: Long, modifier: Modifier) {
    Canvas(modifier) {
        val left = 36.dp.toPx(); val w = size.width - left
        fun x(t: Long) = left + w * (t - from).toFloat() / (to - from)
        val inDay = fc.filter { it.symbol != null && it.t in from - 3 * 3600..to + 3 * 3600 }
        val s = minOf(size.height, w / 8 * 0.8f)
        for (b in 0 until 8) {
            val t = from + (b * 3 + 1) * 3600L + 1800
            val f = inDay.minByOrNull { kotlin.math.abs(it.t - t) }?.takeIf { kotlin.math.abs(it.t - t) <= 3 * 3600 } ?: continue
            weatherIcon(f.symbol!!, Offset(x(t), size.height / 2), s)
        }
    }
}

/** Draws one symbol centred on [c], about [s] across. */
fun DrawScope.weatherIcon(code: String, c: Offset, s: Float) {
    val night = code.endsWith("_night") || code.endsWith("_polartwilight")
    val base = code.substringBefore('_')
    val clear = base == "clearsky"
    val partSky = base == "fair" || base == "partlycloudy" || base.contains("showers")
    val rain = base.contains("rain")
    val sleet = base.contains("sleet")
    val snow = base.contains("snow")
    val thunder = base.contains("thunder")
    val fog = base == "fog"
    val cloudy = !clear && !partSky || rain || sleet || snow
    if (clear) { if (night) moon(c, s * 0.36f) else sun(c, s * 0.26f); return }
    if (fog) { fogLines(c, s); return }
    if (partSky) {
        val o = Offset(c.x - s * 0.18f, c.y - s * 0.16f)
        if (night) moon(o, s * 0.26f) else sun(o, s * 0.18f)
    }
    val wet = rain || sleet || snow || thunder
    val cc = Offset(c.x + (if (partSky) s * 0.06f else 0f), c.y + (if (wet) -s * 0.1f else s * 0.04f))
    if (cloudy || partSky) cloud(cc, s * (if (partSky && !wet) 0.62f else 0.7f), if (base.startsWith("heavy") || thunder) DARK_CLOUD else CLOUD)
    if (wet) {
        val y0 = cc.y + s * 0.2f
        val xs = listOf(-0.18f, 0f, 0.18f).map { cc.x + it * s }
        val drops = if (base.startsWith("light")) xs.take(2) else xs
        for ((i, dx) in drops.withIndex()) {
            val sn = snow || (sleet && i % 2 == 1)
            if (sn) drawCircle(SNOW, s * 0.045f, Offset(dx, y0 + s * 0.12f))
            else drawLine(RAIN, Offset(dx + s * 0.03f, y0 + s * 0.04f), Offset(dx - s * 0.03f, y0 + s * 0.2f), s * 0.06f, cap = StrokeCap.Round)
        }
        if (thunder) {
            val p = Path().apply {
                moveTo(cc.x + s * 0.02f, y0); lineTo(cc.x - s * 0.08f, y0 + s * 0.14f); lineTo(cc.x + s * 0.01f, y0 + s * 0.14f)
                lineTo(cc.x - s * 0.06f, y0 + s * 0.28f); lineTo(cc.x + s * 0.1f, y0 + s * 0.1f); lineTo(cc.x + s * 0.01f, y0 + s * 0.1f); close()
            }
            drawPath(p, BOLT)
        }
    }
}

private fun DrawScope.sun(c: Offset, r: Float) {
    drawCircle(SUN, r, c)
    for (i in 0 until 8) {
        val a = i * Math.PI / 4
        drawLine(SUN, Offset(c.x + (cos(a) * r * 1.35).toFloat(), c.y + (sin(a) * r * 1.35).toFloat()),
            Offset(c.x + (cos(a) * r * 1.8).toFloat(), c.y + (sin(a) * r * 1.8).toFloat()), r * 0.25f, cap = StrokeCap.Round)
    }
}

/** A crescent: a disc with a background-coloured disc cut out by drawing the shadow part as a path. */
private fun DrawScope.moon(c: Offset, r: Float) {
    val outer = Path().apply { addOval(androidx.compose.ui.geometry.Rect(c, r)) }
    val inner = Path().apply { addOval(androidx.compose.ui.geometry.Rect(Offset(c.x + r * 0.45f, c.y - r * 0.3f), r * 0.85f)) }
    val crescent = Path().apply { op(outer, inner, androidx.compose.ui.graphics.PathOperation.Difference) }
    drawPath(crescent, MOON)
}

private fun DrawScope.cloud(c: Offset, s: Float, col: Color) {
    val h = s * 0.32f
    drawCircle(col, h * 0.62f, Offset(c.x - s * 0.2f, c.y + h * 0.1f))
    drawCircle(col, h * 0.85f, Offset(c.x + s * 0.02f, c.y - h * 0.2f))
    drawCircle(col, h * 0.6f, Offset(c.x + s * 0.24f, c.y + h * 0.12f))
    drawRoundRect(col, Offset(c.x - s * 0.28f, c.y), Size(s * 0.6f, h * 0.62f),
        cornerRadius = androidx.compose.ui.geometry.CornerRadius(h * 0.3f))
}

private fun DrawScope.fogLines(c: Offset, s: Float) {
    for (k in -1..1) drawLine(CLOUD, Offset(c.x - s * 0.3f + k * s * 0.05f, c.y + k * s * 0.16f),
        Offset(c.x + s * 0.3f + k * s * 0.05f, c.y + k * s * 0.16f), s * 0.07f, cap = StrokeCap.Round)
}
