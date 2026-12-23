package com.naryzach.camlink.edit

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File

/**
 * Remembers how each photo was edited. The photo itself never changes: this keeps the settings, and a small picture of the result to show in the
 * app. In `files/edits/`, one of each for every edited photo.
 */
object EditStore {
    private val _edited = MutableStateFlow<Map<String, Long>>(emptyMap())

    /** The keys of the edited photos, with the time of the last edit. */
    val edited: StateFlow<Map<String, Long>> = _edited.asStateFlow()

    private lateinit var folder: File
    private var ready = false

    /** The same file has the same key wherever it is. */
    fun keyOf(filename: String, sizeBytes: Long): String = filename.lowercase().map { if (it.isLetterOrDigit() || it == '.' || it == '-') it else '_' }.joinToString("") + "-$sizeBytes"

    @Synchronized
    fun init(context: Context) {
        if (ready) return
        folder = File(context.applicationContext.filesDir, "edits").apply { mkdirs() }
        _edited.value = folder.listFiles().orEmpty().filter { it.name.endsWith(".json") }.associate { it.name.removeSuffix(".json") to it.lastModified() }
        ready = true
    }

    fun load(key: String): EditSettings? = runCatching { EditSettings.fromJson(JSONObject(File(folder, "$key.json").readText())) }.getOrNull()

    /** Keeps [settings], or forgets the photo when they are null. */
    @Synchronized
    fun save(key: String, settings: EditSettings?) {
        val file = File(folder, "$key.json")
        if (settings == null) {
            file.delete()
            previewFile(key).delete()
            _edited.value -= key
            return
        }
        // a crash halfway must not leave half a file
        val next = File(folder, "$key.json.new")
        next.writeText(settings.toJson().toString())
        next.renameTo(file)
        _edited.value += key to System.currentTimeMillis()
    }

    /** What the edited photo looks like, small. May not exist (yet). */
    fun previewFile(key: String): File = File(folder, "$key.jpg")

    /** Whether the [previewFile] shows the photo with the last edits. */
    fun isPictured(key: String): Boolean = previewFile(key).lastModified().let { it > 0 && it >= File(folder, "$key.json").lastModified() }

    /** Tells the app that there is a new [previewFile]. */
    @Synchronized
    fun touch(key: String) {
        if (key in _edited.value) _edited.value += key to System.currentTimeMillis()
    }
}
