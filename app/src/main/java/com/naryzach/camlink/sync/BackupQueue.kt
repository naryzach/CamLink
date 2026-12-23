package com.naryzach.camlink.sync

import java.io.File
import java.io.IOException

/**
 * The files that have been fetched from the camera and still have to go to the server. The folder is the whole truth: what has to be known about a
 * file is in its name, so there is no list that could disagree with it.
 */
class BackupQueue(private val dir: File) {
    class Item(val shot: Shot, val file: File) {
        /** A small picture of it, when the camera gave one. */
        val thumb: File get() = File(file.path + THUMB)
    }

    /** What is waiting, newest first. */
    fun items(): List<Item> = dir.listFiles().orEmpty()
        .mapNotNull { f -> if (f.name.endsWith(PART) || f.name.endsWith(THUMB)) null else shotOf(f.name)?.let { Item(it, f) } }
        .sortedWith(compareByDescending<Item> { it.shot.takenSec }.thenBy { it.shot.name })

    /** Room for a file to be written into. It counts only once it has been handed to [finish]. */
    fun begin(name: String): File {
        dir.mkdirs()
        return File(dir, SftpSession.safeName(name) + PART)
    }

    fun finish(part: File, name: String, takenSec: Long, thumb: ByteArray? = null): Item {
        val shot = Shot(SftpSession.safeName(name), part.length(), takenSec)
        val item = Item(shot, File(dir, "${shot.takenSec}_${shot.sizeBytes}_${shot.name}"))
        if (thumb != null && thumb.isNotEmpty()) runCatching { item.thumb.writeBytes(thumb) }
        if (!part.renameTo(item.file)) throw IOException("The phone could not keep ${shot.name}.")
        return item
    }

    /** Takes a file out that has arrived on the server. */
    fun remove(item: Item) {
        item.file.delete()
        item.thumb.delete()
    }

    /** Deletes what is left of copies that were broken off. Only while nothing is being fetched. */
    fun clean() {
        val waiting = items().mapTo(HashSet()) { it.file.name }
        dir.listFiles().orEmpty().filter { it.name.endsWith(PART) || (it.name.endsWith(THUMB) && it.name.removeSuffix(THUMB) !in waiting) }.forEach { it.delete() }
    }

    private fun shotOf(fileName: String): Shot? {
        val f = fileName.split('_', limit = 3)
        if (f.size != 3 || f[2].isEmpty()) return null
        return Shot(f[2], f[1].toLongOrNull() ?: return null, f[0].toLongOrNull() ?: return null)
    }

    private companion object {
        const val PART = ".part"
        const val THUMB = ".thumb"
    }
}
