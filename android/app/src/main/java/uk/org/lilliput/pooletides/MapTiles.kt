package uk.org.lilliput.pooletides

import android.content.Context
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Map tiles for the flow screen, the gauge map and the weather place picker: OpenStreetMap as the base and the OpenSeaMap
 * seamark layer on top. Following the OSM tile usage policy, only the tiles on
 * screen are fetched, with this app's own User-Agent, two at a time, and kept on
 * the phone for at least 7 days (then checked again with If-Modified-Since).
 */
class MapTiles private constructor(ctx: Context) {
    enum class Layer(val dir: String, val url: String, val maxZoom: Int) {
        OSM("osm", "https://tile.openstreetmap.org/%d/%d/%d.png", 19),
        SEAMARK("seamark", "https://tiles.openseamap.org/seamark/%d/%d/%d.png", 18),
    }

    /** Bumped whenever a tile arrives, so the map redraws. */
    val version = mutableIntStateOf(0)

    private val root = File(ctx.cacheDir, "tiles")
    private val memory = object : LruCache<String, ImageBitmap>(48 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
    }
    private val empty = HashSet<String>()       // tiles the server has nothing for (seamarks at sea)
    private val pending = HashSet<String>()
    private val failed = HashMap<String, Long>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Semaphore(2)

    /** The tile if it is ready; otherwise starts loading it and returns null. */
    @Synchronized
    fun get(layer: Layer, z: Int, x: Int, y: Int): ImageBitmap? {
        val key = "${layer.dir}/$z/$x/$y"
        memory.get(key)?.let { return it }
        if (key in empty || key in pending) return null
        failed[key]?.let { if (System.currentTimeMillis() - it < 60_000) return null }
        pending += key
        scope.launch { load(layer, key, z, x, y) }
        return null
    }

    /** A tile already in memory, without loading anything. */
    @Synchronized
    fun peek(layer: Layer, z: Int, x: Int, y: Int): ImageBitmap? = memory.get("${layer.dir}/$z/$x/$y")

    /** True when the server said there is nothing to draw there. */
    @Synchronized
    fun isEmpty(layer: Layer, z: Int, x: Int, y: Int) = "${layer.dir}/$z/$x/$y" in empty

    private suspend fun load(layer: Layer, key: String, z: Int, x: Int, y: Int) {
        val file = File(root, "$key.png")
        val none = File(root, "$key.none")
        var ok = false
        try {
            val age = if (file.exists()) System.currentTimeMillis() - file.lastModified() else Long.MAX_VALUE
            if (none.exists() && System.currentTimeMillis() - none.lastModified() < WEEK) {
                synchronized(this) { empty += key }; ok = true; return
            }
            if (age < WEEK) { ok = decode(key, file); if (ok) return }
            gate.withPermit {
                val c = URL(layer.url.format(z, x, y)).openConnection() as HttpURLConnection
                c.setRequestProperty("User-Agent", USER_AGENT)
                c.connectTimeout = 10_000; c.readTimeout = 15_000
                if (file.exists()) c.ifModifiedSince = file.lastModified()
                when (c.responseCode) {
                    200 -> {
                        val bytes = c.inputStream.use { it.readBytes() }
                        file.parentFile?.mkdirs(); file.writeBytes(bytes)
                        ok = decode(key, file)
                    }
                    304 -> { file.setLastModified(System.currentTimeMillis()); ok = decode(key, file) }
                    404 -> {
                        none.parentFile?.mkdirs(); none.writeText("")
                        synchronized(this) { empty += key }; ok = true
                    }
                }
                c.disconnect()
            }
        } catch (_: Exception) {
            // offline: an old cached copy is better than nothing
            if (file.exists()) ok = decode(key, file)
        } finally {
            synchronized(this) {
                pending -= key
                if (!ok) failed[key] = System.currentTimeMillis()
            }
            version.intValue++
        }
    }

    private fun decode(key: String, file: File): Boolean {
        val bmp = BitmapFactory.decodeFile(file.path) ?: return false
        synchronized(this) { memory.put(key, bmp.asImageBitmap()) }
        return true
    }

    companion object {
        @Volatile private var instance: MapTiles? = null

        /** One set of tiles for every map in the app, so they share the memory cache and the two-at-a-time limit. */
        fun shared(ctx: Context): MapTiles = instance ?: synchronized(this) {
            instance ?: MapTiles(ctx.applicationContext).also { instance = it }
        }

        private const val WEEK = 7L * 86400 * 1000
        val USER_AGENT = "ActualTidesUK/${BuildConfig.VERSION_NAME} (Lilliput Sailing Club tides app; https://github.com/atrayf/poole-tides)"
    }
}
