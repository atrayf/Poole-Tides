package uk.org.lilliput.pooletides

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.tan

private val ZONE = ZoneId.of("Europe/London")
private const val KN = 1.943844 // knots per m/s
private val SEA = Color(0xFF0E2233)
private val LAND = Color(0xFF3A3F36)
private val SHORE = Color(0xFF8A9080)
private val OUTLINE = Color(0xCC000000)
private val HOUR_RED = Color(0xFFD32F2F)

const val COPERNICUS_CREDIT = "Tidal streams generated using E.U. Copernicus Marine Service Information " +
    "(NW European Shelf model, doi:10.48670/moi-00054)."

/** Web Mercator in radians: x = longitude, y grows northwards. */
private fun mx(lon: Double) = lon * PI / 180
private fun my(lat: Double) = ln(tan(PI / 4 + lat * PI / 360))
private fun lonOf(x: Double) = x * 180 / PI
private fun latOf(y: Double) = (2 * atan(exp(y)) - PI / 2) * 180 / PI

/** A place to jump to: centre and the span of longitude to fit across the screen width. */
private data class View(val lon: Double, val lat: Double, val spanLon: Double)

private val PRESETS = listOf(
    "UK" to View(-3.5, 54.6, 16.0),
    "Channel" to View(-2.0, 50.3, 6.0),
    "Poole" to View(-1.95, 50.64, 0.9),
)

/** Speed colour, light blue for slack to red for 3 knots and more. */
private fun speedColor(kn: Double): Color = when {
    kn < 0.5 -> Color(0xFF7FA7C9)
    kn < 1.0 -> Color(0xFF4FC3F7)
    kn < 1.5 -> Color(0xFF4DD0A1)
    kn < 2.0 -> Color(0xFF9CCC65)
    kn < 2.5 -> Color(0xFFFFEE58)
    kn < 3.0 -> Color(0xFFFFA726)
    else -> Color(0xFFEF5350)
}

@Composable
fun TidalFlowScreen(onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val ctx = LocalContext.current
    var streams by remember { mutableStateOf<TidalStreams?>(null) }
    var coast by remember { mutableStateOf<Coastline?>(null) }
    var astro by remember { mutableStateOf<AstroTable?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    val tiles = remember { MapTiles.shared(ctx) }
    val prefs = remember { Store.prefs(ctx) }
    var chart by remember { mutableStateOf(prefs.getBoolean("flow_chart", true)) }
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            coast = runCatching { Coastline(ctx.assets.open("coast.bin").readBytes()) }.getOrNull()
            astro = runCatching { AstroTable(ctx.assets.open("poole_astro_10min.bin").readBytes()) }.getOrNull()
            streams = runCatching { TidalStreams(ctx.assets.open("tidal_streams.bin").readBytes()) }
                .onFailure { loadError = "Tidal stream data is not in this build yet." }.getOrNull()
        }
    }

    // time: day offset from today and minute of the day (UK local)
    var dayOffset by remember { mutableIntStateOf(0) }
    var minute by remember { mutableFloatStateOf(LocalTime.now(ZONE).let { it.hour * 60f + it.minute } ) }
    var playing by remember { mutableStateOf(false) }
    val day = Instant.now().atZone(ZONE).toLocalDate().plusDays(dayOffset.toLong())
    val dayStart = day.atStartOfDay(ZONE).toEpochSecond()
    val t = dayStart + (minute * 60).toLong()
    LaunchedEffect(playing) {
        while (playing) {
            delay(90)
            minute += 5f
            if (minute >= 1440f) { minute -= 1440f; if (dayOffset < 30) dayOffset++ else playing = false }
        }
    }

    // map view: centre in Mercator radians and pixels per radian
    var cx by remember { mutableStateOf(mx(-3.5)) }
    var cy by remember { mutableStateOf(my(54.6)) }
    var k by remember { mutableStateOf(0.0) }       // 0 until the size is known
    var size by remember { mutableStateOf(androidx.compose.ui.geometry.Size.Zero) }
    var tapped by remember { mutableStateOf<Pair<Double, Double>?>(null) }
    fun go(v: View) {
        if (size.width == 0f) return
        cx = mx(v.lon); cy = my(v.lat); k = size.width / (v.spanLon * PI / 180)
    }

    val coastPath = remember(coast) {
        coast?.let { c ->
            c.polygons.map { rings ->
                Path().apply {
                    fillType = PathFillType.EvenOdd
                    for (r in rings) {
                        for (i in 0 until r.size / 2) {
                            val x = mx(r[2 * i].toDouble()).toFloat(); val y = -my(r[2 * i + 1].toDouble()).toFloat()
                            if (i == 0) moveTo(x, y) else lineTo(x, y)
                        }
                        close()
                    }
                }
            }
        } ?: emptyList()
    }

    // Poole low waters near the chosen time, from the gauge harmonics, as the reference
    val lows = remember(astro, dayStart) {
        val a = astro ?: return@remember emptyList<Long>()
        val pts = (dayStart - 2 * 86400 until dayStart + 3 * 86400 step 600L)
            .mapNotNull { tt -> a.heightAt(tt)?.let { TidePoint(tt, it) } }
        Curves.turningPoints(pts, dayStart - 86400, dayStart + 2 * 86400).filter { !it.second }.map { it.first.t }
    }
    val refText = lows.minByOrNull { abs(it - t) }?.let { lw ->
        val d = ((t - lw) / 60.0).roundToInt()
        val sign = if (d < 0) "−" else "+"
        "LW Poole $sign${abs(d) / 60}h${"%02d".format(abs(d) % 60)}"
    } ?: ""

    val density = LocalDensity.current
    val minSpacing = with(density) { 26.dp.toPx() }
    val stroke = with(density) { 1.6.dp.toPx() }
    val terms = remember(t) { Astro.terms(t) }

    Scaffold(topBar = {
        @OptIn(ExperimentalMaterial3Api::class)
        TopAppBar(title = { Text("Tidal flow") }, navigationIcon = {
            TextButton(onClick = onBack) { Text("◀ Tides") }
        })
    }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { dayOffset-- }, enabled = dayOffset > -14) { Text("◀") }
                Column(Modifier.weight(1f)) {
                    Text(Instant.ofEpochSecond(t).atZone(ZONE).format(DateTimeFormatter.ofPattern("EEE d MMM")),
                        fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                }
                TextButton(onClick = { dayOffset++ }, enabled = dayOffset < 30) { Text("▶") }
            }
            // clipped, so a zoomed or panned map never draws over the controls below
            Box(Modifier.fillMaxWidth().weight(1f).clipToBounds()) {
                Canvas(Modifier.fillMaxSize()
                    .pointerInput(Unit) {
                        detectTransformGestures { centroid, pan, zoom, _ ->
                            if (k == 0.0) return@detectTransformGestures
                            // keep the point under the fingers fixed while zooming
                            val px = cx + (centroid.x - size.width / 2) / k
                            val py = cy - (centroid.y - size.height / 2) / k
                            val nk = (k * zoom).coerceIn(size.width / (40 * PI / 180), size.width / (0.15 * PI / 180))
                            cx = px - (centroid.x - size.width / 2) / nk - pan.x / nk
                            cy = py + (centroid.y - size.height / 2) / nk + pan.y / nk
                            k = nk
                        }
                    }
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onTap = { o ->
                                if (k != 0.0) tapped = lonOf(cx + (o.x - size.width / 2) / k) to latOf(cy - (o.y - size.height / 2) / k)
                            },
                            onDoubleTap = { o ->
                                if (k != 0.0) {
                                    cx += (o.x - size.width / 2) / k; cy -= (o.y - size.height / 2) / k
                                    k = min(k * 2, size.width / (0.15 * PI / 180))
                                }
                            })
                    }
                ) {
                    if (size != this.size) { size = this.size; if (k == 0.0) go(PRESETS[0].second) }
                    if (k == 0.0) return@Canvas
                    val w = this.size.width; val h = this.size.height
                    fun sx(lon: Double) = ((mx(lon) - cx) * k + w / 2).toFloat()
                    fun sy(lat: Double) = (-(my(lat) - cy) * k + h / 2).toFloat()
                    drawRect(SEA)
                    withTransform({
                        translate((w / 2 - cx * k).toFloat(), (h / 2 + cy * k).toFloat())
                        scale(k.toFloat(), k.toFloat(), Offset.Zero)
                    }) {
                        for (p in coastPath) {
                            drawPath(p, LAND)
                            drawPath(p, SHORE, style = Stroke(width = (1.0 / k).toFloat()))
                        }
                    }
                    if (chart) {
                        tiles.version.intValue  // redraw when a tile arrives
                        drawTiles(tiles, cx, cy, k, w, h, density.density)
                    }
                    val st = streams ?: return@Canvas
                    // view bounds in degrees
                    val west = lonOf(cx - w / 2 / k); val east = lonOf(cx + w / 2 / k)
                    val south = latOf(cy - h / 2 / k); val north = latOf(cy + h / 2 / k)
                    // pixels per cell for each level (latitude spacing, at the view centre)
                    fun cellPx(lv: TidalStreams.Level) = min(
                        lv.dlon * PI / 180 * k,
                        lv.dlat * PI / 180 / kotlin.math.cos(latOf(cy) * PI / 180) * k)
                    val visible = st.levels.filter { it.lon0 < east && it.lon1 > west && it.lat0 < north && it.lat1 > south }
                    // the finest level that can be drawn with every cell or every other cell
                    val fine = visible.lastOrNull { cellPx(it) * 2 >= minSpacing } ?: visible.firstOrNull() ?: return@Canvas
                    val drawList = visible.filter { it === fine || st.levels.indexOf(it) < st.levels.indexOf(fine) }
                    for (lv in drawList) {
                        val cp = cellPx(lv)
                        val stride = max(1, ceil(minSpacing / cp).toInt())
                        val spacing = cp * stride
                        val fineBox = if (lv === fine) null else fine
                        val i0 = max(0, ((west - lv.lon0) / lv.dlon).toInt() / stride * stride)
                        val i1 = min(lv.nx - 1, ((east - lv.lon0) / lv.dlon).toInt() + 1)
                        val j0 = max(0, ((south - lv.lat0) / lv.dlat).toInt() / stride * stride)
                        val j1 = min(lv.ny - 1, ((north - lv.lat0) / lv.dlat).toInt() + 1)
                        var j = j0
                        while (j <= j1) {
                            val lat = lv.lat0 + j * lv.dlat
                            var i = i0
                            while (i <= i1) {
                                val lon = lv.lon0 + i * lv.dlon
                                if (fineBox != null && lon in fineBox.lon0..fineBox.lon1 && lat in fineBox.lat0..fineBox.lat1) { i += stride; continue }
                                val vel = st.velocity(lv, i, j, terms)
                                if (vel != null) {
                                    val sp = hypot(vel.first, vel.second) * KN
                                    if (sp >= 0.05) {
                                        val len = (spacing * 0.95 * min(1.0, 0.25 + sp / 3.0)).toFloat()
                                        val ang = atan2(vel.second, vel.first)
                                        val dx = (kotlin.math.cos(ang) * len).toFloat(); val dy = (-kotlin.math.sin(ang) * len).toFloat()
                                        val x0 = sx(lon) - dx / 2; val y0 = sy(lat) - dy / 2
                                        val hl = min(len * 0.4f, minSpacing * 0.3f)
                                        val tip = Offset(x0 + dx, y0 + dy)
                                        val heads = listOf(2.6, -2.6).map { s ->
                                            val a2 = ang + s
                                            Offset(tip.x + (kotlin.math.cos(a2) * hl).toFloat(), tip.y - (kotlin.math.sin(a2) * hl).toFloat())
                                        }
                                        // dark outline first, so arrows show on the light chart too
                                        for ((col, wid) in listOf(OUTLINE to stroke * 2.4f, speedColor(sp) to stroke)) {
                                            drawLine(col, Offset(x0, y0), tip, wid, cap = StrokeCap.Round)
                                            for (hd in heads) drawLine(col, tip, hd, wid, cap = StrokeCap.Round)
                                        }
                                    }
                                }
                                i += stride
                            }
                            j += stride
                        }
                    }
                    tapped?.let { (lon, lat) ->
                        drawCircle(Color.White, radius = stroke * 3, center = Offset(sx(lon), sy(lat)), style = Stroke(stroke))
                    }
                }
                Column(Modifier.align(Alignment.TopEnd).padding(6.dp)) {
                    OutlinedButton(onClick = { chart = !chart; prefs.edit().putBoolean("flow_chart", chart).apply() },
                        contentPadding = PaddingValues(horizontal = 10.dp),
                        modifier = Modifier.height(34.dp).padding(bottom = 4.dp)) { Text(if (chart) "Plain" else "Chart", fontSize = 12.sp) }
                    for ((name, v) in PRESETS) {
                        OutlinedButton(onClick = { go(v) }, contentPadding = PaddingValues(horizontal = 10.dp),
                            modifier = Modifier.height(34.dp).padding(bottom = 4.dp)) { Text(name, fontSize = 12.sp) }
                    }
                }
                SpeedKey(Modifier.align(Alignment.BottomStart).padding(6.dp))
                Column(Modifier.align(Alignment.TopStart).padding(6.dp)
                    .background(Color(0xCC0E2233), RoundedCornerShape(8.dp)).padding(horizontal = 10.dp, vertical = 4.dp)) {
                    Text(Instant.ofEpochSecond(t).atZone(ZONE).format(DateTimeFormatter.ofPattern("HH:mm")),
                        fontSize = 26.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    Text(Instant.ofEpochSecond(t).atZone(ZONE).format(DateTimeFormatter.ofPattern("EEE d MMM")),
                        fontSize = 12.sp, color = Color.White)
                    if (refText.isNotEmpty()) Text(refText, fontSize = 12.sp, color = Color.White)
                }
                if (chart) MapCredit(Modifier.align(Alignment.BottomEnd))
                loadError?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.align(Alignment.Center).padding(24.dp))
                }
            }
            val readout = tapped?.let { (lon, lat) ->
                streams?.velocityAt(lon, lat, terms)?.let { (u, v) ->
                    val sp = hypot(u, v) * KN
                    val dir = ((Math.toDegrees(atan2(u, v)) + 360) % 360).roundToInt()
                    "%.1f kn towards %03d°  (%.3f°N %.3f°%s)".format(sp, dir, lat, abs(lon), if (lon < 0) "W" else "E")
                } ?: "No model data at that point"
            } ?: "Tap the sea for the speed and direction there."
            // controls on a solid panel; the data credits are on the About page
            Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).padding(bottom = 8.dp)) {
            Text(readout, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = { minute = ((minute / 60f).toInt() - (if (minute % 60f == 0f) 1 else 0)) * 60f
                    if (minute < 0) { minute += 1440f; dayOffset-- } }, colors = ButtonDefaults.buttonColors(containerColor = HOUR_RED, contentColor = Color.White), contentPadding = PaddingValues(horizontal = 10.dp)) { Text("−1h", fontWeight = FontWeight.Bold) }
                Slider(value = minute, onValueChange = { minute = it; playing = false }, valueRange = 0f..1435f,
                    modifier = Modifier.weight(1f))
                Button(onClick = { minute = ((minute / 60f).toInt() + 1) * 60f
                    if (minute >= 1440f) { minute -= 1440f; dayOffset++ } }, colors = ButtonDefaults.buttonColors(containerColor = HOUR_RED, contentColor = Color.White), contentPadding = PaddingValues(horizontal = 10.dp)) { Text("+1h", fontWeight = FontWeight.Bold) }
            }
            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = { playing = !playing }) { Text(if (playing) "Pause" else "Play") }
                Spacer(Modifier.width(8.dp))
                OutlinedButton(onClick = {
                    playing = false; dayOffset = 0
                    minute = LocalTime.now(ZONE).let { it.hour * 60f + it.minute }
                }) { Text("Now") }
                Spacer(Modifier.width(12.dp))
                Text("Model prediction, not for navigation.", fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
            }
            }
        }
    }
}

@Composable
private fun SpeedKey(modifier: Modifier) {
    Column(modifier) {
        for ((kn, label) in listOf(0.2 to "<0.5", 0.7 to "0.5", 1.2 to "1", 1.7 to "1.5", 2.2 to "2", 2.7 to "2.5", 3.5 to "3+")) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Canvas(Modifier.size(14.dp, 8.dp)) { drawRect(speedColor(kn)) }
                Spacer(Modifier.width(4.dp))
                Text(label, fontSize = 10.sp, color = Color.White)
            }
        }
        Text("knots", fontSize = 10.sp, color = Color.White)
    }
}

/** The credit the OpenStreetMap and OpenSeaMap licences ask for, shown on every map that uses their tiles. */
@Composable
internal fun MapCredit(modifier: Modifier) {
    val ctx = LocalContext.current
    Text("© OpenStreetMap contributors · OpenSeaMap", fontSize = 10.sp, color = Color.Black,
        modifier = modifier.background(Color(0xCCFFFFFF))
            .clickable { openUrl(ctx, "https://www.openstreetmap.org/copyright") }
            .padding(horizontal = 4.dp, vertical = 2.dp))
}

/**
 * OSM tiles with the OpenSeaMap seamarks on top. The tile zoom keeps map text about
 * its intended size; a tile not loaded yet is stood in for by a cut of its parent.
 */
internal fun DrawScope.drawTiles(tiles: MapTiles, cx: Double, cy: Double, k: Double, w: Float, h: Float, density: Float) {
    val tilePx = 256.0 * density.coerceIn(1f, 2f)
    val z = kotlin.math.round(kotlin.math.log2(k * 2 * PI / tilePx)).toInt().coerceIn(2, 18)
    val n = 1 shl z
    val size = 2 * PI / n * k                        // tile size on screen
    fun tx(x: Int) = ((x * 2 * PI / n - PI - cx) * k + w / 2)
    fun ty(y: Int) = (-(PI - y * 2 * PI / n - cy) * k + h / 2)
    val x0 = kotlin.math.floor((cx - w / 2 / k + PI) / (2 * PI) * n).toInt().coerceAtLeast(0)
    val x1 = kotlin.math.floor((cx + w / 2 / k + PI) / (2 * PI) * n).toInt().coerceAtMost(n - 1)
    val y0 = kotlin.math.floor((PI - (cy + h / 2 / k)) / (2 * PI) * n).toInt().coerceAtLeast(0)
    val y1 = kotlin.math.floor((PI - (cy - h / 2 / k)) / (2 * PI) * n).toInt().coerceAtMost(n - 1)
    val sz = kotlin.math.ceil(size).toInt() + 1
    for (layer in MapTiles.Layer.entries) {
        if (layer == MapTiles.Layer.SEAMARK && z < 9) continue      // seamarks are clutter further out
        for (y in y0..y1) for (x in x0..x1) {
            val dst = IntOffset(tx(x).toInt(), ty(y).toInt())
            val img = tiles.get(layer, z, x, y)
            if (img != null) { drawImage(img, dstOffset = dst, dstSize = IntSize(sz, sz)); continue }
            if (layer == MapTiles.Layer.SEAMARK) continue
            // stand-in: the part of a loaded parent tile covering this one
            for (up in 1..4) {
                val pz = z - up; if (pz < 0) break
                val p = tiles.peek(layer, pz, x shr up, y shr up) ?: continue
                val part = 256 shr up
                drawImage(p, srcOffset = IntOffset((x and ((1 shl up) - 1)) * part, (y and ((1 shl up) - 1)) * part),
                    srcSize = IntSize(part, part), dstOffset = dst, dstSize = IntSize(sz, sz))
                break
            }
        }
    }
}
