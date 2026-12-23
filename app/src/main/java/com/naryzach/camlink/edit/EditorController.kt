package com.naryzach.camlink.edit

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** The settings of one photo, to use on others. */
class Look(private val settings: EditSettings, private val fromRaw: Boolean) {
    /** On top of [now]: how the photo is cropped stays. */
    fun on(now: EditSettings, isRaw: Boolean): EditSettings {
        val next = settings.withFramingOf(now)
        // The color of the light is absolute for a RAW photo and a shift for a finished picture, and only a RAW photo starts out unsharpened.
        return if (isRaw == fromRaw) next else next.copy(
            temperature = now.temperature, tint = now.tint, sharpening = now.sharpening, sharpenRadius = now.sharpenRadius, sharpenMasking = now.sharpenMasking,
            noise = now.noise, colorNoise = now.colorNoise,
        )
    }
}

/** Which photo is in the editor. It lives here, not in a screen, so that turning the phone does not open the photo anew. */
object EditorController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _session = MutableStateFlow<EditSession?>(null)
    val session: StateFlow<EditSession?> = _session.asStateFlow()

    var copied by mutableStateOf<Look?>(null)

    /** Done when none of the photos that were in the editor are in memory anymore. */
    private var released: Job? = null

    fun open(context: Context, photo: PhotoFile) {
        close()
        _session.value = EditSession(context, photo, released) // there may not be room for two of them
    }

    fun close() {
        val session = _session.value ?: return
        _session.value = null
        session.close()
        val before = released
        released = scope.launch {
            before?.join()
            session.release()
        }
    }
}
