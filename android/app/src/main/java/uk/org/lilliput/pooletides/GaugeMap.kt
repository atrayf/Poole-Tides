package uk.org.lilliput.pooletides

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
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
import androidx.compose.ui.graphics.drawscope.DrawScope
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

/** What a map overlay needs: screen position of a lat/lon, and how wide the view is in degrees. */
class MapFrame(val sx: (Double) -> Float, val sy: (Double) -> Float, val spanDeg: Double)

/**
 * Zoomable, pannable UK map: OpenStreetMap with the OpenSeaMap seamarks, over a built-in
 * Natural Earth coastline that shows until the tiles arrive or when offline. [onTap] gets the
 * tapped position and a function giving the on-screen distance from it to any lat/lon,
 * so a caller can pick the nearest marker. [overlay] draws markers on top.
 */
@Composable
fun UkMap(modifier: Modifier, startLat: Double = 55.0, startLon: Double = -3.2, startSpanDeg: Double = 12.0,
          onTap: (lat: Double, lon: Double, screenDist: (Double, Double) -> Double) -> Unit,
          overlay: androidx.compose.ui.graphics.drawscope.DrawScope.(MapFrame) -> Unit) {
    val ctx = LocalContext.current
    val tiles = remember { MapTiles.shared(ctx) }
    val density = LocalDensity.current.density
    var coast by remember { mutableStateOf(MapCoast.paths) }
    LaunchedEffect(Unit) {
        if (coast == null) coast = withContext(Dispatchers.Default) {
            runCatching { MapCoast.build(Coastline(ctx.assets.open("coast.bin").readBytes())) }.getOrNull()
                ?.also { MapCoast.paths = it }
        }
    }
    var cx by remember { mutableStateOf(mercX(startLon)) }
    var cy by remember { mutableStateOf(mercY(startLat)) }
    var k by remember { mutableStateOf(0.0) }
    var size by remember { mutableStateOf(androidx.compose.ui.geometry.Size.Zero) }
    val sea = Color(0xFF0E2233); val land = Color(0xFF2C3A33); val shore = Color(0xFF6C8579)
    val tap by rememberUpdatedState(onTap)
    // the credit sits under the map, not on it, so it never hides a marker or takes its taps
    Column(modifier) {
        Canvas(Modifier.fillMaxWidth().weight(1f).clipToBounds()
            .pointerInput(Unit) {
                detectTransformGestures { centroid, pan, zoom, _ ->
                    if (k == 0.0) return@detectTransformGestures
                    val px = cx + (centroid.x - size.width / 2) / k
                    val py = cy - (centroid.y - size.height / 2) / k
                    val nk = (k * zoom).coerceIn(size.width / (25 * PI / 180), size.width / (0.05 * PI / 180))
                    cx = px - (centroid.x - size.width / 2) / nk - pan.x / nk
                    cy = py + (centroid.y - size.height / 2) / nk + pan.y / nk
                    k = nk
                }
            }
            .pointerInput(Unit) {
                detectTapGestures { o ->
                    if (k == 0.0) return@detectTapGestures
                    val lon = (cx + (o.x - size.width / 2) / k) * 180 / PI
                    val my = cy - (o.y - size.height / 2) / k
                    val lat = (2 * kotlin.math.atan(kotlin.math.exp(my)) - PI / 2) * 180 / PI
                    tap(lat, lon) { la, lo ->
                        val x = (mercX(lo) - cx) * k + size.width / 2
                        val y = -(mercY(la) - cy) * k + size.height / 2
                        hypot(x - o.x, y - o.y)
                    }
                }
            }
        ) {
            if (size != this.size) {
                size = this.size
                if (k == 0.0 && size.width > 0) k = size.width / (startSpanDeg * PI / 180)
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
            tiles.version.intValue  // redraw when a tile arrives
            drawTiles(tiles, cx, cy, k, w, h, density)
            overlay(MapFrame({ lon -> ((mercX(lon) - cx) * k + w / 2).toFloat() },
                { lat -> (-(mercY(lat) - cy) * k + h / 2).toFloat() }, w / k * 180 / PI))
        }
        MapCredit(Modifier.align(Alignment.End))
    }
}

/**
 * Map of the UK with a dot for every gauge: pinch to zoom, drag to pan, tap a dot to pick
 * that gauge. Names appear once zoomed in. Favourites are gold, the chosen gauge is ringed.
 */
@Composable
fun GaugeMap(gauges: List<Gauge>, selected: String, favourites: Set<String>, modifier: Modifier, onPick: (String) -> Unit) {
    val places = remember(gauges) {
        listOf(Triple(POOLE_ID, "Poole Quay", POOLE_LAT to POOLE_LON)) + gauges.map { Triple(it.id, it.name, it.lat to it.lon) }
    }
    val sel = places.firstOrNull { it.first == selected }?.third ?: (POOLE_LAT to POOLE_LON)
    val density = LocalDensity.current
    val hit = with(density) { 28.dp.toPx() }
    val dotR = with(density) { 5.dp.toPx() }
    val textPx = with(density) { 11.sp.toPx() }
    val sea = Color(0xFF0E2233); val dot = Color(0xFF1565C0); val gold = Color(0xFFFFCA28)
    UkMap(modifier, onTap = { _, _, dist ->
        val best = places.minByOrNull { dist(it.third.first, it.third.second) }
        if (best != null && dist(best.third.first, best.third.second) <= hit) onPick(best.first)
    }) { f ->
        val w = size.width; val h = size.height
        val paint = android.graphics.Paint().apply { color = Color.White.toArgb(); textSize = textPx; isAntiAlias = true }
        val halo = android.graphics.Paint(paint).apply {
            color = sea.toArgb(); style = android.graphics.Paint.Style.STROKE; strokeWidth = textPx / 4
        }
        val placed = mutableListOf<android.graphics.RectF>()
        for ((id, name, ll) in places) {
            val x = f.sx(ll.second); val y = f.sy(ll.first)
            if (x < -50 || x > w + 50 || y < -50 || y > h + 50) continue
            // dark then white rim, so dots show on the light chart and the dark offline map
            drawCircle(Color.Black, dotR * 1.5f, Offset(x, y))
            drawCircle(Color.White, dotR * 1.3f, Offset(x, y))
            drawCircle(if (id in favourites) gold else dot, dotR, Offset(x, y))
            // names once zoomed in, skipping any that would overlap one already drawn
            if (f.spanDeg < 6 || id == selected || id in favourites) {
                val r = android.graphics.RectF(x + dotR + 3, y - textPx, x + dotR + 3 + paint.measureText(name), y + 3)
                if (placed.none { android.graphics.RectF.intersects(it, r) }) {
                    placed += r
                    drawContext.canvas.nativeCanvas.drawText(name, r.left, y + textPx / 3, halo)
                    drawContext.canvas.nativeCanvas.drawText(name, r.left, y + textPx / 3, paint)
                }
            }
        }
        val ring = Offset(f.sx(sel.second), f.sy(sel.first))
        drawCircle(Color.White, dotR * 2.4f, ring, style = Stroke(width = dotR))
        drawCircle(Color(0xFFD32F2F), dotR * 2.4f, ring, style = Stroke(width = dotR / 2))
    }
}

/** Tap the map to set a point; shown as a red pin. */
@Composable
fun PointPickerMap(lat: Double?, lon: Double?, modifier: Modifier, onPoint: (Double, Double) -> Unit) {
    val r = with(LocalDensity.current) { 7.dp.toPx() }
    UkMap(modifier, startLat = lat ?: 55.0, startLon = lon ?: -3.2, startSpanDeg = if (lat != null) 4.0 else 12.0,
        onTap = { la, lo, _ -> onPoint(la, lo) }) { f ->
        if (lat != null && lon != null) {
            val p = Offset(f.sx(lon), f.sy(lat))
            drawCircle(Color.Black, r + 2, p)
            drawCircle(Color(0xFFEF5350), r, p)
            drawCircle(Color.White, r / 3, p)
        }
    }
}
