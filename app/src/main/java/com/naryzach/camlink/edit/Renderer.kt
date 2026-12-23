package com.naryzach.camlink.edit

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.opengl.GLUtils
import android.view.Surface
import com.naryzach.camlink.raw.RawPicture
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import java.util.concurrent.Executors

/** Something the graphics chip could not do, in words that can be shown. */
class GraphicsException(message: String) : Exception(message)

/**
 * Carries out [Drawing]s with the phone's graphics chip, on a thread of its own. Pictures stay on the chip between drawings, and a step whose
 * numbers have not changed is not done again: moving the exposure does not find the photo's pixels anew.
 */
class Renderer(private val readShader: (String) -> String) : Closeable {
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "photo-editor") }
    private val thread = executor.asCoroutineDispatcher()

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private lateinit var config: EGLConfig
    private var nowhere: EGLSurface = EGL14.EGL_NO_SURFACE // a pixel to hold on to while nothing is on the screen
    private var screen: Surface? = null
    private var window: EGLSurface = EGL14.EGL_NO_SURFACE // on the screen, for pictures of this size
    private var windowWidth = 0
    private var windowHeight = 0
    private var frame = 0
    private var largest = 0
    private var versions = 0

    private class Picture(val id: Int, val width: Int, val height: Int, val format: Format?) {
        /** Goes up whenever the pixels change. */
        var version = 0
        /** What the pixels were made from: the numbers of a [Table], or the key of a [Pass]. */
        var numbers: FloatArray? = null
        var key: List<Any>? = null
    }

    private class Program(val id: Int) {
        val places = HashMap<String, Int>()
    }

    private val pictures = HashMap<String, Picture>()
    private val programs = HashMap<String, Program>()

    private suspend fun <T> onThread(work: () -> T): T = withContext(thread) {
        if (context == EGL14.EGL_NO_CONTEXT) start()
        work()
    }

    /** The longest side a picture may have. */
    suspend fun largestSide(): Int = onThread { largest }

    /** Gets the shaders ready while the photo is still being read. */
    suspend fun warmUp() = onThread { for (name in SHADERS) program(name) }

    /** Puts the photosites of a RAW photo on the chip. */
    suspend fun load(raw: RawPicture) = onThread {
        val w = raw.crop.width
        val h = raw.crop.height
        val picture = newPicture("mosaic", w, h, null, 1, GLES30.GL_R16UI)
        filter(GLES30.GL_NEAREST, GLES30.GL_NEAREST)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 2)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, raw.width)
        for (y in 0 until h step STRIP) {
            val rows = minOf(STRIP, h - y)
            val from = (raw.crop.top + y) * raw.width + raw.crop.left
            GLES30.glTexSubImage2D(
                GLES30.GL_TEXTURE_2D, 0, 0, y, w, rows, GLES30.GL_RED_INTEGER, GLES30.GL_UNSIGNED_SHORT,
                ShortBuffer.wrap(raw.samples, from, (rows - 1) * raw.width + w),
            )
        }
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0)
        check("the photo could not be put on the graphics chip")
        picture.version = ++versions
    }

    /** Puts the pixels of a finished picture on the chip. */
    suspend fun load(bitmap: Bitmap) = onThread {
        val picture = newPicture("photo", bitmap.width, bitmap.height, null, sizes(bitmap.width, bitmap.height), GLES30.GL_SRGB8_ALPHA8)
        filter(GLES30.GL_LINEAR_MIPMAP_LINEAR, GLES30.GL_LINEAR)
        GLUtils.texSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, bitmap)
        makeSmaller(picture)
        check("the photo could not be put on the graphics chip")
        picture.version = ++versions
    }

    /** From now on [show] draws on [surface]. */
    suspend fun attach(surface: Surface) = onThread {
        leaveWindow()
        screen = surface
    }

    /** Lets go of the surface. It must not be used after it has been taken away. */
    suspend fun detach() = onThread {
        leaveWindow()
        screen = null
    }

    /**
     * Makes the window ready for pictures of this size. When the size changes there has to be a new one: the old one already holds the memory for
     * its next picture, still in the old size, and what is drawn there ends up too high or too low. False when there is nothing to draw on.
     */
    private fun openWindow(width: Int, height: Int): Boolean {
        val surface = screen ?: return false
        if (window != EGL14.EGL_NO_SURFACE && width == windowWidth && height == windowHeight) return true
        leaveWindow()
        val made = try {
            EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
        } catch (e: IllegalArgumentException) { // what it throws for a surface that has been taken away
            null
        }
        if (made == null || made == EGL14.EGL_NO_SURFACE) {
            if (surface.isValid) throw GraphicsException("The picture could not be put on the screen.")
            return false
        }
        window = made
        windowWidth = width
        windowHeight = height
        return true
    }

    private fun leaveWindow() {
        EGL14.eglMakeCurrent(display, nowhere, nowhere, context)
        if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window)
        window = EGL14.EGL_NO_SURFACE
    }

    /** Draws on the screen. [make] is called on the renderer's thread. */
    suspend fun show(make: () -> Drawing) = onThread {
        val drawing = make()
        val size = drawing.passes.last()
        if (openWindow(size.width, size.height)) {
            if (!EGL14.eglMakeCurrent(display, window, window, context)) throw lost()
            draw(drawing, "", 0)
            if (!EGL14.eglSwapBuffers(display, window)) {
                val error = EGL14.eglGetError()
                if (error == EGL14.EGL_CONTEXT_LOST) throw lost()
                leaveWindow() // the surface is gone; a new one will come
            }
        }
    }

    /**
     * Draws into memory: four bytes for each pixel, red first, row by row from the top. Drawings of different kinds do not disturb what is kept
     * for each other when they have different [names].
     */
    suspend fun read(names: String, into: ByteBuffer? = null, make: () -> Drawing): ByteBuffer = onThread {
        val drawing = make()
        val last = drawing.passes.last()
        val out = picture(names + "out", last.width, last.height, Format.RGBA8, false)
        draw(drawing, names, out.id)
        val pixels = into?.takeIf { it.capacity() >= 4 * last.width * last.height } ?: ByteBuffer.allocateDirect(4 * last.width * last.height).order(ByteOrder.nativeOrder())
        pixels.clear()
        pixels.limit(4 * last.width * last.height)
        GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 1)
        GLES30.glReadPixels(0, 0, last.width, last.height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixels)
        check("the picture could not be read back")
        pixels.rewind()
        pixels
    }

    /** Forgets the pictures kept under [names]. */
    suspend fun forget(names: String) = onThread {
        for (name in pictures.keys.filter { it.startsWith(names) }) remove(name)
    }

    override fun close() {
        executor.execute {
            if (context != EGL14.EGL_NO_CONTEXT) {
                leaveWindow()
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroySurface(display, nowhere)
                EGL14.eglDestroyContext(display, context) // takes the pictures and shaders with it
                EGL14.eglReleaseThread()
            }
            context = EGL14.EGL_NO_CONTEXT
        }
        executor.shutdown()
    }

    private fun draw(drawing: Drawing, names: String, target: Int) {
        for (t in drawing.tables) {
            val picture = pictures[t.name]?.takeIf { it.width == t.width && it.height == t.height } ?: newPicture(t.name, t.width, t.height, t.format, 1, t.format.inside)
            if (picture.numbers === t.values) continue
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, picture.id)
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
            GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, t.width, t.height, t.format.outside, GLES30.GL_FLOAT, FloatBuffer.wrap(t.values))
            picture.numbers = t.values
            picture.version = ++versions
        }
        for (pass in drawing.passes) {
            val inputs = pass.inputs.map { (place, name) -> place to (pictures[if (name in SHARED) name else names + name] ?: error("${pass.shader} needs $name")) }
            if (pass.slot.isEmpty()) {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, if (target == 0) 0 else frame)
                if (target != 0) GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, target, 0)
                run(pass, inputs)
                continue
            }
            val picture = picture(if (pass.slot in SHARED) pass.slot else names + pass.slot, pass.width, pass.height, pass.format, pass.mips)
            val key = buildList {
                add(pass.shader)
                for ((_, input) in inputs) add(input.version)
                for ((name, numbers) in pass.uniforms) { add(name); add(numbers.toList()) }
            }
            if (picture.key == key) continue
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, frame)
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, picture.id, 0)
            if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                throw GraphicsException("This phone's graphics chip can't do what the editor needs.")
            }
            run(pass, inputs)
            if (pass.mips) makeSmaller(picture)
            picture.key = key
            picture.version = ++versions
        }
        check("the photo could not be drawn")
    }

    private fun run(pass: Pass, inputs: List<Pair<String, Picture>>) {
        val program = program(pass.shader)
        GLES30.glUseProgram(program.id)
        GLES30.glViewport(0, 0, pass.width, pass.height)
        // nothing of what was there before is needed, which saves some chips the work of loading it
        GLES30.glInvalidateFramebuffer(GLES30.GL_FRAMEBUFFER, 1, intArrayOf(if (pass.slot.isEmpty() && isScreen()) GLES30.GL_COLOR else GLES30.GL_COLOR_ATTACHMENT0), 0)
        inputs.forEachIndexed { unit, (name, picture) ->
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, picture.id)
            GLES30.glUniform1i(place(program, name), unit)
        }
        for ((name, v) in pass.uniforms) {
            val place = place(program, name)
            when (v.size) {
                1 -> GLES30.glUniform1f(place, v[0])
                2 -> GLES30.glUniform2f(place, v[0], v[1])
                3 -> GLES30.glUniform3f(place, v[0], v[1], v[2])
                4 -> GLES30.glUniform4f(place, v[0], v[1], v[2], v[3])
                9 -> GLES30.glUniformMatrix3fv(place, 1, false, v, 0)
                else -> error("$name has ${v.size} numbers")
            }
        }
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
    }

    /**
     * Fills the smaller sizes of a picture, which are read when it is shown smaller than it is. Graphics chips have a function for that, but the one
     * in the OnePlus 12 misses the right rows for some sizes, GoPro photos among them, and fine lines in them got rough.
     */
    private fun makeSmaller(picture: Picture) {
        val program = program("smaller")
        GLES30.glUseProgram(program.id)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, frame)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, picture.id)
        GLES30.glUniform1i(place(program, "image"), 0)
        for (size in 1 until sizes(picture.width, picture.height)) {
            // the size that is being drawn must not be one that could be read
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAX_LEVEL, size - 1)
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, picture.id, size)
            GLES30.glInvalidateFramebuffer(GLES30.GL_FRAMEBUFFER, 1, intArrayOf(GLES30.GL_COLOR_ATTACHMENT0), 0)
            GLES30.glViewport(0, 0, maxOf(1, picture.width shr size), maxOf(1, picture.height shr size))
            GLES30.glUniform1f(place(program, "from"), size - 1f)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        }
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAX_LEVEL, 1000) // all of them
    }

    /** How often a picture can be halved until one pixel is left, itself included. */
    private fun sizes(width: Int, height: Int) = 32 - Integer.numberOfLeadingZeros(maxOf(width, height))

    private fun isScreen(): Boolean {
        val bound = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_DRAW_FRAMEBUFFER_BINDING, bound, 0)
        return bound[0] == 0
    }

    private fun place(program: Program, name: String) = program.places.getOrPut(name) { GLES30.glGetUniformLocation(program.id, name) }

    private fun picture(name: String, width: Int, height: Int, format: Format, mips: Boolean): Picture {
        pictures[name]?.let { if (it.width == width && it.height == height && it.format == format) return it }
        val made = newPicture(name, width, height, format, if (mips) sizes(width, height) else 1, format.inside)
        if (mips) filter(GLES30.GL_LINEAR_MIPMAP_LINEAR, GLES30.GL_LINEAR)
        return made
    }

    private fun newPicture(name: String, width: Int, height: Int, format: Format?, levels: Int, inside: Int): Picture {
        remove(name)
        if (maxOf(width, height) > largest) throw GraphicsException("This photo is too large for this phone's graphics chip.")
        val id = IntArray(1)
        GLES30.glGenTextures(1, id, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, id[0])
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, levels, inside, width, height)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        filter(GLES30.GL_LINEAR, GLES30.GL_LINEAR)
        check("there is not enough graphics memory for this photo")
        return Picture(id[0], width, height, format).also { pictures[name] = it }
    }

    private fun filter(smaller: Int, larger: Int) {
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, smaller)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, larger)
    }

    private fun remove(name: String) {
        pictures.remove(name)?.let { GLES30.glDeleteTextures(1, intArrayOf(it.id), 0) }
    }

    private fun program(name: String): Program = programs.getOrPut(name) {
        val vertex = shader(GLES30.GL_VERTEX_SHADER, readShader("full.vert"), "full.vert")
        val fragment = shader(GLES30.GL_FRAGMENT_SHADER, readShader("common.glsl") + readShader("$name.frag"), name)
        val id = GLES30.glCreateProgram()
        GLES30.glAttachShader(id, vertex)
        GLES30.glAttachShader(id, fragment)
        GLES30.glLinkProgram(id)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(id, GLES30.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) throw GraphicsException("The graphics chip refused a step ($name): ${GLES30.glGetProgramInfoLog(id)}")
        GLES30.glDeleteShader(vertex)
        GLES30.glDeleteShader(fragment)
        Program(id)
    }

    private fun shader(kind: Int, source: String, name: String): Int {
        val id = GLES30.glCreateShader(kind)
        GLES30.glShaderSource(id, source)
        GLES30.glCompileShader(id)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(id, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) throw GraphicsException("The graphics chip refused a step ($name): ${GLES30.glGetShaderInfoLog(id)}")
        return id
    }

    private fun start() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) throw GraphicsException("The graphics chip can't be used right now.")
        val wanted = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, 0x40 /* OpenGL ES 3 */, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE,
        )
        val found = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        EGL14.eglChooseConfig(display, wanted, 0, found, 0, 1, count, 0)
        config = found[0] ?: throw GraphicsException("This phone's graphics chip can't do what the editor needs.")
        nowhere = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        val made = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        if (made == EGL14.EGL_NO_CONTEXT || !EGL14.eglMakeCurrent(display, nowhere, nowhere, made)) throw GraphicsException("The graphics chip can't be used right now.")
        context = made
        val one = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, one, 0)
        largest = one[0]
        GLES30.glGenFramebuffers(1, one, 0)
        frame = one[0]
        GLES30.glDisable(GLES30.GL_DITHER)
    }

    private fun check(what: String) {
        val error = GLES30.glGetError()
        if (error == GLES30.GL_NO_ERROR) return
        while (GLES30.glGetError() != GLES30.GL_NO_ERROR) Unit
        throw GraphicsException(what.replaceFirstChar { it.uppercase() } + " (error 0x${Integer.toHexString(error)}).")
    }

    private fun lost() = GraphicsException("The graphics chip was needed elsewhere. Open the photo again to go on.")

    private val Format.inside: Int
        get() = when (this) {
            Format.RGBA16F -> GLES30.GL_RGBA16F
            Format.RG16F -> GLES30.GL_RG16F
            Format.R16F -> GLES30.GL_R16F
            Format.RGBA8 -> GLES30.GL_RGBA8
        }
    private val Format.outside: Int
        get() = when (this) {
            Format.RG16F -> GLES30.GL_RG
            Format.R16F -> GLES30.GL_RED
            else -> GLES30.GL_RGBA
        }

    private companion object {
        const val STRIP = 512

        /** Pictures that are the same for every drawing of a photo. */
        val SHARED = setOf("mosaic", "photo", "half", "noise", "blur", "fine", "curve", "lift", "tones", "hues")
        val SHADERS = listOf("half", "source", "develop", "finish", "split", "quiet", "join", "slopes", "green", "colors", "smaller")
    }
}
