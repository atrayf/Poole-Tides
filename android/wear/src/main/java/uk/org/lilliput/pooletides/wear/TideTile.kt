package uk.org.lilliput.pooletides.wear

import androidx.concurrent.futures.CallbackToFutureAdapter
import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.ColorBuilders.argb
import androidx.wear.protolayout.DeviceParametersBuilders.DeviceParameters
import androidx.wear.protolayout.DimensionBuilders
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.ModifiersBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.TimelineBuilders
import androidx.wear.protolayout.material.Text
import androidx.wear.protolayout.material.Typography
import androidx.wear.protolayout.material.layouts.PrimaryLayout
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.ListenableFuture
import kotlin.concurrent.thread

/**
 * Tile (swipe from the watch face): the gauge's name, the height now with rising or falling,
 * and the next three high and low waters. Worked out on the watch from the model and the
 * last saved gauge reading, so it needs no connection; it asks to be redrawn every 15
 * minutes, and the app redraws it after each fetch. Tap to open the app.
 */
class TideTile : TileService() {

    override fun onTileRequest(requestParams: RequestBuilders.TileRequest): ListenableFuture<TileBuilders.Tile> =
        CallbackToFutureAdapter.getFuture { done ->
            thread(name = "tide-tile") {
                runCatching { tile(requestParams.deviceConfiguration) }
                    .onSuccess { done.set(it) }.onFailure { done.setException(it) }
            }
            "tide-tile"
        }

    override fun onTileResourcesRequest(requestParams: RequestBuilders.ResourcesRequest): ListenableFuture<ResourceBuilders.Resources> =
        CallbackToFutureAdapter.getFuture { done ->
            done.set(ResourceBuilders.Resources.Builder().setVersion(RESOURCES).build()); "tide-tile-res"
        }

    private fun tile(device: DeviceParameters): TileBuilders.Tile {
        val s = WearTides.snapshot(this)
        val text = { t: String, typo: Int, color: Int ->
            Text.Builder(this, t).setTypography(typo).setColor(argb(color)).setMaxLines(1).build()
        }
        val trend = when (s.rising) { true -> "▲ rising"; false -> "▼ falling"; null -> "" }
        val src = if (s.gaugeAt != null) "gauge ${WearTides.hm(s.gaugeAt)}" else "model"
        val body = LayoutElementBuilders.Column.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .addContent(text(s.height?.let { "%.2f m".format(it) } ?: "–", Typography.TYPOGRAPHY_DISPLAY3, 0xFFE3EAF0.toInt()))
            .addContent(text("$trend · $src", Typography.TYPOGRAPHY_CAPTION2,
                if (s.rising == true) 0xFF66BB6A.toInt() else 0xFF64B5F6.toInt()))
        for ((p, high) in s.events.take(3)) {
            body.addContent(text("%s %s  %.1f m".format(if (high) "HW" else "LW", WearTides.hm(p.t), p.h),
                Typography.TYPOGRAPHY_CAPTION1, if (high) 0xFFE3EAF0.toInt() else 0xFFA9B8C4.toInt()))
        }
        val layout = PrimaryLayout.Builder(device)
            .setPrimaryLabelTextContent(text(s.name, Typography.TYPOGRAPHY_CAPTION1, 0xFF7FD1F0.toInt()))
            .setContent(body.build())
            .build()
        val open = ModifiersBuilders.Clickable.Builder()
            .setId("open")
            .setOnClick(ActionBuilders.LaunchAction.Builder().setAndroidActivity(
                ActionBuilders.AndroidActivity.Builder().setPackageName(packageName)
                    .setClassName(WearActivity::class.java.name).build()).build())
            .build()
        val root = LayoutElementBuilders.Box.Builder()
            .setWidth(DimensionBuilders.expand()).setHeight(DimensionBuilders.expand())
            .setModifiers(ModifiersBuilders.Modifiers.Builder().setClickable(open).build())
            .addContent(layout)
            .build()
        return TileBuilders.Tile.Builder()
            .setResourcesVersion(RESOURCES)
            .setFreshnessIntervalMillis(15 * 60_000L)
            .setTileTimeline(TimelineBuilders.Timeline.fromLayoutElement(root))
            .build()
    }

    companion object { private const val RESOURCES = "1" }
}
