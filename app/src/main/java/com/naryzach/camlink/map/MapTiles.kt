package com.naryzach.camlink.map

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.http.HttpResponseCache
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.naryzach.camlink.BuildConfig
import com.naryzach.camlink.eos.EosConnector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * The pictures that the map is made of. They come from OpenStreetMap, whose rules ask for an app to say its name, to fetch only what is on the screen, and
 * to keep it for as long as the server says (https://operations.osmfoundation.org/policies/tiles/). Android's own cache does the latter.
 *
 * For the main thread only, except for the downloads themselves. They end with [scope].
 */
class MapTiles(context: Context, private val scope: CoroutineScope) {
    private val app = context.applicationContext

    /** The tiles that can be drawn. */
    val ready = mutableStateMapOf<Tile, ImageBitmap>()

    /** Why the last tile did not arrive, in words for the user. */
    var problem by mutableStateOf<String?>(null)
        private set

    private val coming = HashMap<Tile, Job>()
    private val turns = Semaphore(AT_ONCE)

    /** Has [tiles] fetched, the first ones first, and nothing else anymore. */
    fun want(tiles: List<Tile>) {
        val wanted = tiles.toSet()
        coming.keys.filter { it !in wanted }.forEach { coming.remove(it)?.cancel() }
        if (ready.size > KEEP) ready.keys.filter { it !in wanted }.take(ready.size - KEEP).forEach(ready::remove)
        for (tile in tiles) if (tile !in ready && tile !in coming) coming[tile] = scope.launch { bring(tile) }
    }

    private suspend fun bring(tile: Tile) {
        for (pause in PAUSES_MS) {
            val picture = turns.withPermit { withContext(Dispatchers.IO) { runCatching { fetch(tile) } } }
            val error = picture.exceptionOrNull()
            problem = when (error) {
                null -> null
                is Refused -> "The map server hands out no more of the map at the moment."
                else -> "Parts of the map are missing: there is no internet at the moment."
            }
            if (error == null) picture.getOrNull()?.let { ready[tile] = it }
            if (error == null || error is Refused) break // a server that says no is not asked again
            delay(PAUSES_MS[0])
            // as soon as one tile gets through, all the others try again too
            withTimeoutOrNull(pause) { snapshotFlow { problem }.first { it == null } }
        }
        coming.remove(tile)
    }

    private class Refused(code: Int) : IOException("HTTP $code")

    /** Null when the server has no such tile. */
    private fun fetch(tile: Tile): ImageBitmap? {
        val url = URL("$server/${tile.level}/${tile.x}/${tile.y}.png")
        val bytes = try {
            get(url, onlyFromCache = false)
        } catch (e: Refused) {
            throw e
        } catch (e: IOException) {
            // without the internet an old one is better than none
            get(url, onlyFromCache = true) ?: throw e
        }
        // half the memory, and a map has few colors
        return bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 })?.asImageBitmap() }
    }

    private fun get(url: URL, onlyFromCache: Boolean): ByteArray? {
        cache()
        val connection = open(url)
        try {
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.setRequestProperty("User-Agent", "CamLink/${BuildConfig.VERSION_NAME}")
            if (onlyFromCache) connection.setRequestProperty("Cache-Control", "only-if-cached, max-stale=${Int.MAX_VALUE}")
            return when (val code = connection.responseCode) {
                HttpURLConnection.HTTP_OK -> connection.inputStream.use { it.readBytes() }
                HttpURLConnection.HTTP_NOT_FOUND -> null
                HttpURLConnection.HTTP_GATEWAY_TIMEOUT -> if (onlyFromCache) null else throw IOException("HTTP $code")
                else -> throw if (code < 500) Refused(code) else IOException("HTTP $code")
            }
        } finally {
            connection.disconnect()
        }
    }

    /** While the app is bound to the camera's network, the internet is only there on another one. */
    private fun open(url: URL): HttpURLConnection {
        val isBound = app.getSystemService(ConnectivityManager::class.java).boundNetworkForProcess != null
        val other = if (isBound) EosConnector.findInternetNetwork(app) ?: throw IOException("no internet") else null
        return (other?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
    }

    @Synchronized
    private fun cache() {
        if (HttpResponseCache.getInstalled() == null) HttpResponseCache.install(File(app.cacheDir, "map"), CACHE_BYTES)
    }

    companion object {
        const val OPEN_STREET_MAP = "https://tile.openstreetmap.org"

        /** Another one only for tests. */
        @Volatile
        var server = OPEN_STREET_MAP

        private const val AT_ONCE = 2
        private const val KEEP = 120
        private const val TIMEOUT_MS = 10_000
        private const val CACHE_BYTES = 60_000_000L
        private val PAUSES_MS = longArrayOf(1_000, 3_000, 10_000, 30_000, 60_000)
    }
}
