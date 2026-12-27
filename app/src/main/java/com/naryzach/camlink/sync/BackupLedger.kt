package com.naryzach.camlink.sync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs

/** A file on a camera's card, as far as it takes to recognize it again. */
data class Shot(val name: String, /** 0 when the camera does not say. */ val sizeBytes: Long, /** Seconds since 1970, 0 when unknown. */ val takenSec: Long) {
    /**
     * Cameras start their numbers again after 9999, so the name alone is not enough. The time may differ by the hours between two time zones: the
     * camera only knows its own clock, and the phone may have traveled in the meantime.
     */
    fun sameAs(other: Shot): Boolean = name.equals(other.name, ignoreCase = true) &&
        (sizeBytes <= 0 || other.sizeBytes <= 0 || sizeBytes == other.sizeBytes) &&
        (takenSec <= 0 || other.takenSec <= 0 || abs(takenSec - other.takenSec) <= ZONES_SEC)

    private companion object {
        const val ZONES_SEC = 26 * 3600L
    }
}

/**
 * Remembers what became of the camera's files: copied to the server, or left alone because they are older than the backup. Every file is a line at
 * the end of [file], so nothing that was written before is lost when the app is killed in the middle of writing.
 */
class BackupLedger(private val file: File) {
    class Entry(val shot: Shot, /** Where it is on the server; empty for a file that was left alone. */ val remotePath: String, val atSec: Long) {
        val uploaded: Boolean get() = remotePath.isNotEmpty()
    }

    /** How many files, and how large they are together. */
    data class Amount(val files: Int = 0, val bytes: Long = 0L)

    private val byName = HashMap<String, MutableList<Entry>>()
    private var loaded = false

    /** The last line was cut off, so the next one must not be glued to it. */
    private var cut = false

    private val _changes = MutableStateFlow(0)

    /** Counts up whenever something was added, so that a screen knows when to look again. */
    val changes: StateFlow<Int> = _changes.asStateFlow()

    var uploaded = 0
        private set
        @Synchronized get() {
            load()
            return field
        }

    /** What is known about [shot], or null when it has never been seen. */
    @Synchronized
    fun find(shot: Shot): Entry? {
        load()
        val same = byName[shot.name.lowercase()]?.filter { it.shot.sameAs(shot) } ?: return null
        return same.firstOrNull { it.uploaded } ?: same.firstOrNull()
    }

    /** The files that were left alone although they are from [fromSec] or later. */
    @Synchronized
    fun leftAlone(fromSec: Long): Amount {
        load()
        var files = 0
        var bytes = 0L
        for (same in byName.values) for (entry in same) {
            if (entry.uploaded || entry.shot.takenSec < fromSec || same.any { it.uploaded && it.shot.sameAs(entry.shot) }) continue
            files++
            bytes += entry.shot.sizeBytes
        }
        return Amount(files, bytes)
    }

    @Synchronized
    fun add(entries: List<Entry>) {
        if (entries.isEmpty()) return
        load()
        file.parentFile?.mkdirs()
        FileOutputStream(file, true).use { out ->
            out.write(entries.joinToString("", prefix = if (cut) "\n" else "") { line(it) }.toByteArray())
            out.fd.sync()
        }
        cut = false
        entries.forEach(::remember)
        _changes.value++
    }

    fun add(entry: Entry) = add(listOf(entry))

    private fun load() {
        if (loaded) return
        loaded = true
        val text = runCatching { file.readText() }.getOrNull() ?: return
        cut = text.isNotEmpty() && !text.endsWith("\n")
        for (line in text.lineSequence()) parse(line)?.let(::remember)
    }

    private fun remember(entry: Entry) {
        byName.getOrPut(entry.shot.name.lowercase()) { ArrayList(1) } += entry
        if (entry.uploaded) uploaded++
    }

    private fun line(e: Entry): String =
        listOf(e.shot.name, e.shot.sizeBytes, e.shot.takenSec, e.atSec, e.remotePath).joinToString("\t") { it.toString().replace('\t', ' ').replace('\n', ' ') } + "\n"

    private fun parse(line: String): Entry? {
        val f = line.split('\t')
        if (f.size != 5 || f[0].isEmpty()) return null
        return Entry(Shot(f[0], f[1].toLongOrNull() ?: return null, f[2].toLongOrNull() ?: return null), f[4], f[3].toLongOrNull() ?: return null)
    }
}
