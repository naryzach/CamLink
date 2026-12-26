package com.naryzach.camlink.eos

import com.naryzach.camlink.edit.EditStore
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Keeps the pictures of the camera's photos on the phone, so that the next look at them needs no camera. Of each photo there can be a small and a large one.
 * When they take up more than [limit] bytes, the ones that have not been used for the longest time go.
 *
 * A photo is known by its name and size: the camera's own numbers for its photos begin anew when a card is formatted.
 */
class PictureStore(private val folder: File, private val limit: Long) {
    /** The files and their sizes, the one that was used last at the end. */
    private val files: LinkedHashMap<String, Long> by lazy {
        val (pictures, unfinished) = folder.listFiles().orEmpty().partition { it.name.endsWith(JPG) }
        unfinished.forEach { it.delete() }
        LinkedHashMap<String, Long>(64, 0.75f, true).also { map -> pictures.sortedBy { it.lastModified() }.forEach { map[it.name] = it.length() } }
    }
    private val number = AtomicInteger()

    /** The picture if it is there. */
    @Synchronized
    fun find(item: CameraMediaItem, large: Boolean): File? = nameOf(item, large).let { name -> if (files[name] == null) null else File(folder, name) }

    /** Keeps a picture. [write] makes the file; it is not kept if that fails or says no. Null when it could not be kept. */
    fun keep(item: CameraMediaItem, large: Boolean, write: (File) -> Boolean): File? {
        val name = nameOf(item, large)
        val part = File(folder, "$name.${number.incrementAndGet()}")
        try {
            folder.mkdirs()
            if (!write(part)) return null
            synchronized(this) {
                val file = File(folder, name)
                file.delete()
                if (!part.renameTo(file)) return null
                files[name] = file.length()
                makeRoom()
                return file
            }
        } catch (e: IOException) {
            return null // the phone is full
        } finally {
            part.delete()
        }
    }

    @Synchronized
    fun forget(item: CameraMediaItem, large: Boolean) {
        val name = nameOf(item, large)
        files.remove(name)
        File(folder, name).delete()
    }

    private fun makeRoom() {
        var left = files.values.sum()
        while (left > limit && files.size > 1) {
            val (name, size) = files.entries.first()
            files.remove(name)
            File(folder, name).delete()
            left -= size
        }
    }

    private fun nameOf(item: CameraMediaItem, large: Boolean) = EditStore.keyOf(item.filename, item.sizeBytes) + if (large) "-large$JPG" else JPG

    private companion object {
        const val JPG = ".jpg"
    }
}
