package uk.org.lilliput.pooletides

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.tan

private fun mercX(lon: Double) = lon * PI / 180
private fun mercY(lat: Double) = ln(tan(PI / 4 + lat * PI / 360))
private const val POOLE_LAT = 50.7139
private const val POOLE_LON = -1.9876

/** Natural Earth coastline paths in Mercator radians, loaded once off the main thread. */
private object MapCoast {
    @Volatile var paths: List<Path>? = null
    fun build(c: Coastline): List<Path> = c.polygons.map { rings ->
        Path().apply {
            fillType = PathFillType.EvenOdd
            for (r in rings) {
                for (i in 0 until r.size / 2) {
                    val x = mercX(r[2 * i].toDouble()).toFloat(); val y = -mercY(r[2 * i + 1].toDouble()).toFloat()
                    if (i == 0) moveTo(x, y) else lineTo(x, y)
                }
                close()
            }
        }
    }
}

/**
 * Map of the UK with a dot for every gauge: pinch to zoom, drag to pan, tap a dot to pick
 * that gauge. Names appear once zoomed in. Favourites are gold, the chosen gauge is ringed.
 */
@Composable
fun GaugeMap(gauges: List<Gauge>, selected: String, favourites: Set<String>, modifier: Modifier, onPick: (String) -> Unit) {
    val ctx = LocalContext.current
    var coast by remember { mutableStateOf(MapCoast.paths) }
    LaunchedEffect(Unit) {
        if (coast == null) coast = withContext(Dispatchers.Default) {
            runCatching { MapCoast.build(Coastline(ctx.assets.open("coast.bin").readBytes())) }.getOrNull()
                ?.also { MapCoast.paths = it }
        }
    }
    // every place on the map: id, name, lat, lon
    val places = remember(gauges) {
        listOf(Triple(POOLE_ID, "Poole Quay", POOLE_LAT to POOLE_LON)) + gauges.map { Triple(it.id, it.name, it.lat to it.lon) }
    }
    val sel = places.firstOrNull { it.first == selected }?.third ?: (POOLE_LAT to POOLE_LON)
    var cx by remember { mutableStateOf(mercX(-3.2)) }
    var cy by remember { mutableStateOf(mercY(55.0)) }
    var k by remember { mutableStateOf(0.0) }
    var size by remember { mutableStateOf(androidx.compose.ui.geometry.Size.Zero) }
    val density = LocalDensity.current
    val hit = with(density) { 28.dp.toPx() }
    val dotR = with(density) { 5.dp.toPx() }
    val textPx = with(density) { 11.sp.toPx() }
    val sea = Color(0xFF0E2233); val land = Color(0xFF2C3A33); val shore = Color(0xFF6C8579)
    val dot = Color(0xFF7FD1F0); val gold = Color(0xFFFFCA28)

    Box(modifier.clipToBounds()) {
        Canvas(Modifier.fillMaxSize()
            .pointerInput(Unit) {
                detectTransformGestures { centroid, pan, zoom, _ ->
                    if (k == 0.0) return@detectTransformGestures
                    val px = cx + (centroid.x - size.width / 2) / k
                    val py = cy - (centroid.y - size.height / 2) / k
                    val nk = (k * zoom).coerceIn(size.width / (25 * PI / 180), size.width / (0.3 * PI / 180))
                    cx = px - (centroid.x - size.width / 2) / nk - pan.x / nk
                    cy = py + (centroid.y - size.height / 2) / nk + pan.y / nk
                    k = nk
                }
            }
            .pointerInput(places) {
                detectTapGestures { o ->
                    if (k == 0.0) return@detectTapGestures
                    val best = places.minByOrNull { (_, _, ll) ->
                        val x = (mercX(ll.second) - cx) * k + size.width / 2
                        val y = -(mercY(ll.first) - cy) * k + size.height / 2
                        hypot(x - o.x, y - o.y)
                    } ?: return@detectTapGestures
                    val bx = (mercX(best.third.second) - cx) * k + size.width / 2
                    val by = -(mercY(best.third.first) - cy) * k + size.height / 2
                    if (hypot(bx - o.x, by - o.y) <= hit) onPick(best.first)
                }
            }
        ) {
            if (size != this.size) {
                size = this.size
                // start on the whole UK: about 12 degrees of longitude across
                if (k == 0.0 && size.width > 0) k = size.width / (12 * PI / 180)
            }
            if (k == 0.0) return@Canvas
            val w = this.size.width; val h = this.size.height
            drawRect(sea)
            coast?.let { paths ->
                withTransform({
                    translate((w / 2 - cx * k).toFloat(), (h / 2 + cy * k).toFloat())
                    scale(k.toFloat(), k.toFloat(), Offset.Zero)
                }) {
                    for (p in paths) { drawPath(p, land); drawPath(p, shore, style = Stroke(width = (1.0 / k).toFloat())) }
                }
            }
            fun sx(lon: Double) = ((mercX(lon) - cx) * k + w / 2).toFloat()
            fun sy(lat: Double) = (-(mercY(lat) - cy) * k + h / 2).toFloat()
            val spanDeg = w / k * 180 / PI
            val paint = android.graphics.Paint().apply { color = Color.White.toArgb(); textSize = textPx; isAntiAlias = true }
            val halo = android.graphics.Paint(paint).apply {
                color = sea.toArgb(); style = android.graphics.Paint.Style.STROKE; strokeWidth = textPx / 4
            }
            val placed = mutableListOf<android.graphics.RectF>()
            for ((id, name, ll) in places) {
                val x = sx(ll.second); val y = sy(ll.first)
                if (x < -50 || x > w + 50 || y < -50 || y > h + 50) continue
                drawCircle(Color.Black, dotR + 1.5f, Offset(x, y))
                drawCircle(if (id in favourites) gold else dot, dotR, Offset(x, y))
                // names once zoomed in, skipping any that would overlap one already drawn
                if (spanDeg < 6 || id == selected || id in favourites) {
                    val r = android.graphics.RectF(x + dotR + 3, y - textPx, x + dotR + 3 + paint.measureText(name), y + 3)
                    if (placed.none { android.graphics.RectF.intersects(it, r) }) {
                        placed += r
                        drawContext.canvas.nativeCanvas.drawText(name, r.left, y + textPx / 3, halo)
                        drawContext.canvas.nativeCanvas.drawText(name, r.left, y + textPx / 3, paint)
                    }
                }
            }
            drawCircle(Color.White, dotR * 2.2f, Offset(sx(sel.second), sy(sel.first)), style = Stroke(width = dotR / 2))
        }
    }
}
