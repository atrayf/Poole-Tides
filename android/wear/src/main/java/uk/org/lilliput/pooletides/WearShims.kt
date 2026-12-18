package uk.org.lilliput.pooletides

/*
 * The phone app's model files (TideModel.kt, Gauges.kt, Store.kt, Sources.kt) are compiled
 * into the watch app unchanged. These are the few names they use from phone-only files.
 */

/** How far back saved gauge readings and weather are kept on the watch, in days (the phone keeps 14). */
const val DAYS_BACK = 3

/** Sources.kt sends this to MET Norway; the watch doesn't call MET Norway, but it must compile. */
object MapTiles {
    val USER_AGENT = "ActualTidesUK-Wear/${uk.org.lilliput.pooletides.wear.BuildConfig.VERSION_NAME} " +
        "(Lilliput Sailing Club tides app; https://github.com/atrayf/poole-tides)"
}
