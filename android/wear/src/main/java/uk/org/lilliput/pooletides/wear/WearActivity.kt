package uk.org.lilliput.pooletides.wear

import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.ScalingLazyListScope
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.Chip
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material.CircularProgressIndicator
import androidx.wear.compose.material.ListHeader
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.TimeText
import androidx.wear.tiles.TileService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.org.lilliput.pooletides.POOLE_ID
import uk.org.lilliput.pooletides.TidePoint
import java.time.Instant

private val MODEL = Color(0xFF64B5F6)
private val OBS = Color(0xFF66BB6A)
private val GRID = Color(0xFF2A3A47)
private val DIM = Color(0xFFA9B8C4)
private val TEXT = Color(0xFFE3EAF0)

/** Asks the tile to redraw, e.g. after new readings or a new gauge. */
fun updateTile(ctx: Context) = runCatching { TileService.getUpdater(ctx).requestUpdate(TideTile::class.java) }

class WearActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { WearApp() } }
    }
}

@Composable
fun WearApp() {
    val ctx = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var gaugeId by remember { mutableStateOf<String?>(null) }
    var snap by remember { mutableStateOf<Snapshot?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }

    fun refresh(fetch: Boolean) = scope.launch {
        val id = gaugeId ?: withContext(Dispatchers.IO) { WearTides.selectedId(ctx) }.also { gaugeId = it }
        // draw from saved data straight away, then fetch and draw again
        snap = withContext(Dispatchers.Default) { WearTides.snapshot(ctx, id) }
        if (!fetch) return@launch
        busy = true
        status = withContext(Dispatchers.IO) { WearTides.fetch(ctx, id) }
        busy = false
        if (gaugeId == id) snap = withContext(Dispatchers.Default) { WearTides.snapshot(ctx, id) }
        updateTile(ctx)
    }

    LaunchedEffect(Unit) {
        refresh(fetch = true)
        // keep "now" moving while the screen is open; fetch again every 15 minutes
        var n = 0
        while (true) { delay(60_000); n++; refresh(fetch = n % 15 == 0) }
    }

    if (picking) {
        BackHandler { picking = false }
        GaugeList(gaugeId ?: POOLE_ID) { id ->
            picking = false
            if (id != gaugeId) {
                WearTides.select(ctx, id); gaugeId = id; snap = null; status = null
                refresh(fetch = true)
            }
        }
    } else TideScreen(snap, status, busy, onPick = { picking = true }, onRefresh = { refresh(fetch = true) })
}

@Composable
private fun TideScreen(s: Snapshot?, status: String?, busy: Boolean, onPick: () -> Unit, onRefresh: () -> Unit) {
    val list = rememberScalingLazyListState()
    Scaffold(timeText = { TimeText() }, positionIndicator = { PositionIndicator(scalingLazyListState = list) }) {
        ScalingLazyColumn(Modifier.fillMaxSize(), state = list) {
            item {
                Chip(
                    onClick = onPick,
                    label = { Text(s?.name ?: "Tides", maxLines = 1) },
                    secondaryLabel = { Text("Tap to change gauge", maxLines = 1) },
                    colors = ChipDefaults.secondaryChipColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (s == null) {
                item { CircularProgressIndicator(Modifier.padding(16.dp)) }
                return@ScalingLazyColumn
            }
            item {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(s.height?.let { "%.2f m".format(it) } ?: "–", fontSize = 34.sp, fontWeight = FontWeight.Bold, color = TEXT)
                    Text(
                        when (s.rising) { true -> "▲ rising"; false -> "▼ falling"; null -> "" },
                        color = if (s.rising == true) OBS else MODEL, fontSize = 15.sp,
                    )
                    Text(
                        if (s.gaugeAt != null) "Gauge at ${WearTides.hm(s.gaugeAt)}" else "Model at ${WearTides.hm(s.now)}",
                        color = DIM, fontSize = 12.sp,
                    )
                }
            }
            item { Curve(s, Modifier.fillMaxWidth().height(96.dp)) }
            eventRows(s)
            item {
                Text(
                    (if (busy) "Updating…" else status ?: "Above chart datum · UK time"),
                    color = DIM, fontSize = 11.sp, textAlign = TextAlign.Center,
                )
            }
            item {
                Chip(onClick = onRefresh, label = { Text("Refresh") }, colors = ChipDefaults.secondaryChipColors(),
                    enabled = !busy)
            }
        }
    }
}

private fun ScalingLazyListScope.eventRows(s: Snapshot) {
    val day = java.time.format.DateTimeFormatter.ofPattern("EEE")
    val today = Instant.ofEpochSecond(s.now).atZone(WearTides.LONDON).toLocalDate()
    for ((p, high) in s.events.take(4)) {
        item {
            val z = Instant.ofEpochSecond(p.t).atZone(WearTides.LONDON)
            val dayLabel = if (z.toLocalDate() == today) "" else z.format(day) + " "
            Text(
                "%s  %s%s  %.1f m".format(if (high) "HW" else "LW", dayLabel, WearTides.hm(p.t), p.h),
                color = if (high) TEXT else DIM, fontSize = 16.sp,
            )
        }
    }
    if (s.events.isEmpty()) item { Text("No tide data", color = DIM) }
}

/** Tide curve from 3 hours ago to 21 hours ahead: model blue, gauge green, dashed line at now. */
@Composable
private fun Curve(s: Snapshot, modifier: Modifier) {
    Canvas(modifier) {
        val from = s.now - 3 * 3600; val to = s.now + 21 * 3600
        val m = s.model.filter { it.t in from..to }
        val o = s.observed.filter { it.t in from..to }
        if (m.size < 2) return@Canvas
        val hi = maxOf(2.0, (m + o).maxOf { it.h } + 0.2)
        val lo = minOf(0.0, (m + o).minOf { it.h } - 0.1)
        val label = 11.sp.toPx()
        val top = 4.dp.toPx(); val bottom = size.height - label - 2.dp.toPx()
        // inset the sides a little: the screen is round
        val left = size.width * 0.06f; val right = size.width * 0.94f
        fun x(t: Long) = left + (right - left) * (t - from).toFloat() / (to - from)
        fun y(v: Double) = (bottom - (bottom - top) * (v - lo) / (hi - lo)).toFloat()

        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 10.sp.toPx(); color = DIM.toArgb(); textAlign = android.graphics.Paint.Align.CENTER
        }
        // a faint line every metre, and every 6 hours with the hour (day name at midnight)
        var d = 1.0
        while (d < hi) { drawLine(GRID, Offset(left, y(d)), Offset(right, y(d)), 1.dp.toPx()); d += 1.0 }
        var t = (from / 3600 + 1) * 3600
        while (t < to) {
            val z = Instant.ofEpochSecond(t).atZone(WearTides.LONDON)
            if (z.hour % 6 == 0) {
                drawLine(if (z.hour == 0) DIM else GRID, Offset(x(t), top), Offset(x(t), bottom), 1.dp.toPx())
                val txt = if (z.hour == 0) z.format(java.time.format.DateTimeFormatter.ofPattern("EEE")) else "%02d".format(z.hour)
                drawContext.canvas.nativeCanvas.drawText(txt, x(t), size.height - 1.dp.toPx(), paint)
            }
            t += 3600
        }
        line(m, ::x, ::y, MODEL)
        line(o, ::x, ::y, OBS)
        drawLine(TEXT, Offset(x(s.now), top), Offset(x(s.now), bottom), 1.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx())))
        for ((e, _) in s.events) if (e.t in from..to) drawCircle(MODEL, 3.dp.toPx(), Offset(x(e.t), y(e.h)))
    }
}

private fun DrawScope.line(pts: List<TidePoint>, x: (Long) -> Float, y: (Double) -> Float, color: Color) {
    if (pts.size < 2) return
    val path = Path(); var last = Long.MIN_VALUE
    for (p in pts) {
        if (last == Long.MIN_VALUE || p.t - last > 3600) path.moveTo(x(p.t), y(p.h)) else path.lineTo(x(p.t), y(p.h))
        last = p.t
    }
    drawPath(path, color, style = Stroke(2.dp.toPx()))
}

/** Poole Quay, then every gauge by region, as on the phone. */
@Composable
private fun GaugeList(selected: String, onPick: (String) -> Unit) {
    val ctx = LocalContext.current.applicationContext
    val gauges = remember { WearTides.gauges(ctx) }
    val list = rememberScalingLazyListState()
    Scaffold(timeText = { TimeText() }, positionIndicator = { PositionIndicator(scalingLazyListState = list) }) {
        ScalingLazyColumn(Modifier.fillMaxSize(), state = list) {
            item { ListHeader { Text("Choose a gauge") } }
            item { GaugeChip("Poole Quay", POOLE_ID == selected) { onPick(POOLE_ID) } }
            for ((region, gs) in gauges.groupBy { it.region }) {
                item { ListHeader { Text(region) } }
                for (g in gs) item { GaugeChip(g.name, g.id == selected) { onPick(g.id) } }
            }
        }
    }
}

@Composable
private fun GaugeChip(name: String, selected: Boolean, onClick: () -> Unit) {
    Chip(
        onClick = onClick,
        label = { Text(name, maxLines = 2) },
        colors = if (selected) ChipDefaults.primaryChipColors() else ChipDefaults.secondaryChipColors(),
        modifier = Modifier.fillMaxWidth(),
    )
}
