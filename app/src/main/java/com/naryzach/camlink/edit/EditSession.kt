package com.naryzach.camlink.edit

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import android.view.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntSize
import com.naryzach.camlink.data.SavedPhoto
import com.naryzach.camlink.raw.Light
import com.naryzach.camlink.raw.RawException
import com.naryzach.camlink.sync.SyncController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * One photo in the editor: its settings and the way back through them, what is on the screen, and the drawing of it. The settings are kept as they
 * change, so nothing is lost when the app goes away. The photo is read once [before] is done.
 */
class EditSession(context: Context, val photo: PhotoFile, before: Job? = null) {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val renderer = Renderer { name -> app.assets.open("edit/$name").bufferedReader().use { it.readText() } }
    private var planner: Planner? = null
    private var history = EditHistory(EditSettings())

    /** The photo, once it is open. */
    var scene by mutableStateOf<Scene?>(null)
        private set

    /** Why it can't be edited, in words to show. */
    var problem by mutableStateOf<String?>(null)
        private set
    var settings by mutableStateOf(EditSettings())
        private set
    var canUndo by mutableStateOf(false)
        private set
    var canRedo by mutableStateOf(false)
        private set

    /** Whether the photo has been drawn at least once. */
    var drawn by mutableStateOf(false)
        private set
    var histogram by mutableStateOf<Histogram?>(null)
        private set

    /** How far a finished picture is on its way to the gallery, from 0 to 1. */
    var saving by mutableStateOf<Float?>(null)
        private set

    /** What each preset makes of this photo. */
    val presetPictures = mutableStateMapOf<String, ImageBitmap>()

    var viewport by mutableStateOf(Viewport())
        private set
    var screen by mutableStateOf(IntSize.Zero)
        private set
    private var surfaces by mutableIntStateOf(0)
    private var attached = false

    /** The picture is being moved with the fingers. */
    var moving by mutableStateOf(false)

    /** Shows the photo without the edits, for comparing. */
    var original by mutableStateOf(false)

    /** Marks what is pure white or black. */
    var warn by mutableStateOf(false)
    var showHistogram by mutableStateOf(true)

    /** The crop tool is open, which shows the whole photo. */
    var cropping by mutableStateOf(false)

    /** The shape the crop has to keep, as width over height. */
    var ratio by mutableStateOf<Float?>(null)

    /** The frame as it was drawn. Turning the photo can leave no room for all of it, and gives it back when it is turned back. */
    private var wish: Crop? = null

    /** Pixels of the screen for one dp. */
    val density = app.resources.displayMetrics.density

    /** The settings as they were last written down, and those of the last [leavePicture]. */
    private var kept: EditSettings? = null
    private var pictured: EditSettings? = null

    init {
        scope.launch {
            try {
                before?.join()
                coroutineScope {
                    launch { renderer.warmUp() }
                    val opened = PhotoLoader.load(app, photo, renderer)
                    val earlier = withContext(Dispatchers.IO) {
                        EditStore.init(app)
                        EditStore.load(photo.key).also { if (EditStore.isPictured(photo.key)) pictured = it }
                    }
                    planner = Planner(opened)
                    history = EditHistory(earlier ?: opened.defaults)
                    kept = history.now
                    settings = history.now
                    scene = opened
                    ratio = ratioOf(history.now)
                }
                launch { drawScreen() }
                launch { countBrightness() }
                launch { keepSettings() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) { // running out of memory is an Error
                fail(e)
            }
        }
    }

    private fun fail(e: Throwable) {
        Log.w("CamLink", "photo editor: $e")
        problem = when (e) {
            is RawException, is GraphicsException -> e.message
            is FileNotFoundException, is SecurityException -> "This photo isn't on the phone anymore."
            is OutOfMemoryError -> "There isn't enough free memory for this photo. Close some apps and try again."
            else -> "The photo couldn't be opened (${e.javaClass.simpleName})."
        }
    }

    // ---- the settings

    /** Changes the settings and shows them. While a slider moves nothing is [finished] yet: all of it becomes one step to undo. */
    fun change(next: EditSettings, finished: Boolean = true) {
        wish = null
        set(next, finished)
    }

    fun finish() {
        history.finish()
        show()
    }

    private fun set(next: EditSettings, finished: Boolean) {
        history.change(next, finished)
        show()
    }

    fun undo() = step { history.undo() }

    fun redo() = step { history.redo() }

    private fun step(go: () -> Unit) {
        wish = null
        val crop = settings.crop
        go()
        show()
        if (settings.crop != crop) ratio = ratioOf(settings)
    }

    private fun show() {
        settings = history.now
        canUndo = history.canUndo
        canRedo = history.canRedo
    }

    val isEdited: Boolean get() = scene?.let { settings != it.defaults } ?: false

    /** Back to the photo as the camera took it. */
    fun reset() = scene?.let {
        ratio = null
        change(it.defaults)
    }

    fun autoLight() {
        val scene = scene ?: return
        scope.launch {
            val now = settings
            val next = withContext(Dispatchers.Default) { Auto.light(scene, now) }
            change(next)
        }
    }

    fun autoColor() {
        val scene = scene ?: return
        scope.launch { useLight(withContext(Dispatchers.Default) { scene.guessLight() }) }
    }

    fun useLight(light: Light?) = change(
        settings.copy(temperature = light?.let { ((it.temperature / 50).roundToInt() * 50f).coerceIn(2000f, 15000f) }, tint = light?.tint?.roundToInt()?.toFloat()?.coerceIn(-150f, 150f)),
    )

    /** Makes the spot of the photo at [at] on the screen grey. False when that is not on the photo. */
    fun pickGrey(at: Offset): Boolean {
        val scene = scene ?: return false
        val framing = framing() ?: return false
        val (x, y) = viewport.within(framing, screen.width, screen.height).pictureAt(framing, screen.width, screen.height, at.x, at.y)
        if (x < 0 || y < 0 || x >= framing.width || y >= framing.height) return false
        // the same way as the shaders: from the finished picture to the photo as it is stored, with the lens correction
        val sx = framing.toStored.x(x, y) - scene.width / 2f
        val sy = framing.toStored.y(x, y) - scene.height / 2f
        val r2 = (sx * sx + sy * sy) / (0.25f * (scene.width.toFloat() * scene.width + scene.height.toFloat() * scene.height))
        val lens = (1 + framing.lens[0] * r2) * framing.lens[1]
        val small = scene.overview
        val cx = ((sx * lens / scene.width + 0.5f) * small.width).toInt()
        val cy = ((sy * lens / scene.height + 0.5f) * small.height).toInt()
        val sum = FloatArray(3)
        var count = 0
        for (py in cy - 2..cy + 2) for (px in cx - 2..cx + 2) {
            if (px !in 0 until small.width || py !in 0 until small.height) continue
            val i = py * small.width + px
            sum[0] += small.r[i]
            sum[1] += small.g[i]
            sum[2] += small.b[i]
            count++
        }
        if (count == 0) return false
        useLight(scene.lightThatGreys(sum[0] / count, sum[1] / count, sum[2] / count))
        return true
    }

    // ---- the frame

    fun framing(of: EditSettings = settings): Framing? = scene?.let { Framing(it.width, it.height, it.orientation, of) }

    private val upright: Pair<Float, Float> get() = framing()?.let { it.uprightWidth / it.unit to it.uprightHeight / it.unit } ?: (1f to 1f)

    fun straighten(angle: Float, finished: Boolean = false) {
        val frame = wish ?: settings.crop
        val (w, h) = upright
        set(settings.copy(angle = angle, crop = frame?.let { Framing.inside(it, w, h, angle) }), finished)
        wish = frame
    }

    fun turn() {
        change(settings.turnedRight())
        ratio = ratio?.let { 1 / it }
    }

    fun mirror() = change(settings.mirrored())

    /** The shape the crop was made with, as far as it can be seen from the crop. */
    private fun ratioOf(settings: EditSettings): Float? = if (settings.crop == null) null else framing(settings)?.shape

    /** Keeps the crop in a shape, or lets it have any when [shape] is null. */
    fun shape(shape: Float?) {
        ratio = shape
        val now = framing()?.crop ?: return
        val (w, h) = upright
        if (shape != null) change(settings.copy(crop = now.shaped(shape, w, h, settings.angle)))
    }

    fun resetFrame() {
        ratio = null
        change(settings.copy(crop = null, angle = 0f, turns = 0, flipped = false))
    }

    // ---- the screen

    fun move(dx: Float, dy: Float, factor: Float, at: Offset) {
        val framing = framing() ?: return
        viewport = viewport.within(framing, screen.width, screen.height).moved(framing, screen.width, screen.height, dx, dy, factor, at.x, at.y)
    }

    fun toggleZoom(at: Offset) {
        val framing = framing() ?: return
        viewport = viewport.within(framing, screen.width, screen.height).toggled(framing, screen.width, screen.height, at.x, at.y)
    }

    suspend fun surfaceCreated(surface: Surface, width: Int, height: Int) {
        attached = true // before it is, so that [surfaceDestroyed] is sure to wait for it
        try {
            renderer.attach(surface)
            screen = IntSize(width, height)
            surfaces++
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // turning the phone can take the surface away again at any moment, and the next one is on its way
            if (surface.isValid) fail(e)
        }
    }

    fun surfaceChanged(width: Int, height: Int) {
        screen = IntSize(width, height)
    }

    /** Returns when nothing draws on the surface anymore. */
    fun surfaceDestroyed() {
        if (!attached) return
        attached = false
        runBlocking { runCatching { renderer.detach() } }
    }

    /** Everything that decides what is on the screen. */
    private data class Shown(val settings: EditSettings, val viewport: Viewport, val size: IntSize, val cropping: Boolean, val warn: Boolean, val quick: Boolean, val surface: Int)

    private suspend fun drawScreen() {
        val scene = scene ?: return
        val planner = planner ?: return
        snapshotFlow {
            val look = if (original) scene.defaults.withFramingOf(settings) else settings
            Shown(look, viewport, screen, cropping, warn && !original, moving, surfaces)
        }.conflate().collect { now ->
            if (now.surface == 0 || now.size.width < 1 || now.size.height < 1) return@collect
            try {
                renderer.show {
                    val framing = Framing(scene.width, scene.height, scene.orientation, now.settings)
                    val (w, h) = now.size
                    val view = if (now.cropping) CropView(framing, w, h, density).view(framing, now.quick, AROUND) else
                        now.viewport.within(framing, w, h).view(framing, w, h, now.warn, now.quick, toScreen = true, around = AROUND)
                    planner.plan(now.settings, view)
                }
                drawn = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(e)
            }
        }
    }

    private suspend fun countBrightness() {
        val scene = scene ?: return
        val planner = planner ?: return
        snapshotFlow { if (showHistogram) if (original) scene.defaults.withFramingOf(settings) else settings else null }.conflate().collect { now ->
            if (now == null) return@collect
            val framing = Framing(scene.width, scene.height, scene.orientation, now)
            val scale = 220f / max(framing.width, framing.height)
            val w = max(1, (framing.width * scale).toInt())
            val h = max(1, (framing.height * scale).toInt())
            val pixels = try {
                renderer.read("count/") { planner.plan(now, View(scale, 0, 0, w, h, quick = true)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) { // whatever is wrong shows when the photo itself is drawn
                return@collect
            }
            histogram = withContext(Dispatchers.Default) { Histogram.of(ByteArray(4 * w * h).also { pixels.get(it) }) }
            delay(60)
        }
    }

    suspend fun drawPresets() {
        val scene = scene ?: return
        val planner = planner ?: return
        try {
            for (preset in Preset.ALL) {
                presetPictures[preset.name] = renderer.picture("preset/", scene, planner, preset.on(settings, scene.defaults), PRESET_SIZE).asImageBitmap()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("CamLink", "photo editor, presets: $e")
        } finally {
            renderer.forget("preset/")
        }
    }

    // ---- keeping and saving

    private suspend fun keepSettings() {
        snapshotFlow { settings }.drop(1).collectLatest {
            delay(400)
            store()
        }
    }

    /** Writes the settings down if they have changed. An unedited photo leaves nothing behind. */
    private fun store() {
        val scene = scene ?: return
        val now = settings
        if (now == kept) return
        runCatching { EditStore.save(photo.key, now.takeIf { it != scene.defaults }) }.onSuccess { kept = now }.onFailure { Log.w("CamLink", "photo editor, keeping: $it") }
    }

    /** Leaves a picture of the edited photo for the rest of the app. */
    private suspend fun leavePicture() {
        val scene = scene ?: return
        val planner = planner ?: return
        val now = settings
        if (now == pictured || now == scene.defaults) return
        val picture = renderer.picture("save/", scene, planner, now, PICTURE_SIZE, crisp = true)
        withContext(Dispatchers.IO) {
            val file = EditStore.previewFile(photo.key)
            val next = File(file.path + ".new")
            FileOutputStream(next).use { picture.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            next.renameTo(file)
            picture.recycle()
            EditStore.touch(photo.key)
        }
        pictured = now
    }

    /** The app is leaving the screen, and may not come back. */
    fun pause() {
        history.finish()
        show()
        store()
        scope.launch { runCatching { leavePicture() } }
    }

    /** Makes a finished picture and puts it in the gallery; [saved] says how that went. The original stays as it is. */
    fun save(options: SaveOptions, share: Boolean) {
        val scene = scene ?: return
        val planner = planner ?: return
        if (saving != null) return
        history.finish()
        show()
        saving = 0f
        saved = null
        scope.launch {
            val result = try {
                // the last part of the way is packing the picture into a file
                val picture = renderer.picture("save/", scene, planner, settings, options.longest, crisp = true) { done -> saving = done * 0.8f }
                renderer.forget("save/")
                Result.success(PhotoSaver.save(app, photo, picture, options).also { picture.recycle() })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w("CamLink", "photo editor, saving: $e")
                Result.failure(e)
            }
            saving = null
            saved = Saved(result.getOrNull(), share)
            if (result.isSuccess) SyncController.scheduleAutoSync(app)
        }
    }

    /** What became of saving: the new photo, or null if it failed, and whether it was meant to be shared. */
    class Saved(val photo: SavedPhoto?, val share: Boolean)

    var saved by mutableStateOf<Saved?>(null)

    /** Ends the session. What was changed is kept. [release] has to follow. */
    fun close() {
        history.finish()
        show()
        store()
        scope.cancel()
    }

    /** Lets go of the photo. It takes a lot of memory until this returns. */
    suspend fun release() {
        scope.coroutineContext.job.join() // reading a photo stops soon, but not at once
        runCatching { leavePicture() }
        renderer.close()
    }

    companion object {
        /** The color around the photo. */
        val AROUND = floatArrayOf(0.055f, 0.063f, 0.078f)
        private const val PRESET_SIZE = 240
        private const val PICTURE_SIZE = 1800
    }
}
