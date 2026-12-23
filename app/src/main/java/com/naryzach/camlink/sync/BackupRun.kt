package com.naryzach.camlink.sync

import com.naryzach.camlink.camera.RemoteCamera
import com.naryzach.camlink.eos.CameraMediaItem
import com.naryzach.camlink.sync.BackupPlan.Companion.shot
import kotlinx.coroutines.delay
import java.io.File
import java.io.IOException
import java.io.OutputStream

/** One look at the camera's cards: copies what is new on them to the phone, newest first. */
class BackupRun(
    private val camera: Session,
    private val queue: BackupQueue,
    private val ledger: BackupLedger,
    /** See [BackupPlan.of]. */
    private val sinceSec: Long,
    private val videos: Boolean,
    /** Free storage on the phone, in bytes. */
    private val room: () -> Long,
    /** Asked again and again, with the camera's battery in percent if it says: a reason to stop here, or null. */
    private val stop: (cameraBattery: Int?) -> Stop?,
    private val onProgress: (Progress) -> Unit = {},
    private val log: (String) -> Unit = {},
    private val nowSec: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    /** The way to the camera. A connection that was lost comes back by itself. */
    interface Session {
        /** Returns once the camera can be asked. Throws an IOException when that is not going to happen. */
        suspend fun ready()

        /** Throws an IOException when the connection is lost. */
        suspend fun <T> run(block: (RemoteCamera) -> T): T
    }

    enum class Stop(val words: String) {
        ByHand("Stopped. The rest follows later."),
        PhoneInUse("Paused while you use the phone. The rest follows when you put it away."),
        CameraInUse("Paused while the camera is in use. The rest follows later."),
        CameraBattery("Stopped to save the camera's battery. The rest follows later."),
        PhoneBattery("Stopped because the phone's battery is low. The rest follows later."),
        PhoneFull("The phone's storage is full. The rest follows when the photos waiting on the phone have been sent."),
    }

    class Progress(val name: String, val number: Int, val total: Int, val bytes: Long, val totalBytes: Long)

    class Result(
        val fetched: Int,
        /** How many are still on the card only, as far as this run has got to know. */
        val missing: Int,
        /** How many files are too old for the backup, and how large they are together. Null when the camera did not even list its files. */
        val leftOut: Int?,
        val leftOutBytes: Long,
        val stop: Stop?,
        /** What went wrong, in words, or null. */
        val problem: String?,
    ) {
        /** Everything the backup wants from the cards is on the phone or on the server. */
        val complete: Boolean get() = stop == null && problem == null

        /** The same, ended for this reason. Breaking off a connection looks like a problem otherwise. */
        fun because(stop: Stop) = Result(fetched, missing, leftOut, leftOutBytes, stop, null)
    }

    /** The camera answered, but not with what was asked for. */
    private class Unhelpful(message: String) : Exception(message)

    private enum class Copied { Yes, No, Stopped }

    private var why: Stop? = null
    private var battery: Int? = null

    suspend fun go(): Result {
        val files = try {
            look()
        } catch (e: IOException) {
            return Result(0, 0, null, 0, null, e.message ?: "The camera cannot be reached.")
        } catch (e: Unhelpful) {
            return Result(0, 0, null, 0, null, e.message)
        }
        val waiting = queue.items().map { it.shot }.groupBy { it.name.lowercase() }
        val plan = BackupPlan.of(files, sinceSec, videos) { shot ->
            val entry = ledger.find(shot)
            when {
                waiting[shot.name.lowercase()].orEmpty().any { it.sameAs(shot) } -> BackupPlan.Known.Waiting
                entry == null -> null
                entry.uploaded -> BackupPlan.Known.OnServer
                else -> BackupPlan.Known.LeftOut
            }
        }
        ledger.add(plan.skip.map { BackupLedger.Entry(it.shot(), "", nowSec()) })
        log("${files.size} files on the cards, ${plan.fetch.size} to fetch, ${plan.leftOut} older ones left out")

        var fetched = 0
        var failed = 0
        var inARow = 0
        var problem: String? = null
        fun result(stop: Stop?) = Result(
            fetched, plan.fetch.size - fetched, plan.leftOut, plan.leftOutBytes, stop,
            problem ?: if (failed > 0 && stop == null) "The camera did not hand over $failed of ${plan.fetch.size} files." else null,
        )
        for ((i, item) in plan.fetch.withIndex()) {
            stop(battery)?.let { return result(it) }
            if (room() < item.sizeBytes + ROOM_TO_KEEP) return result(Stop.PhoneFull)
            val progress = { bytes: Long -> onProgress(Progress(item.filename, i + 1, plan.fetch.size, bytes, item.sizeBytes)) }
            progress(0)
            val copied = try {
                again { copy(item, progress) }
            } catch (e: IOException) {
                problem = e.message ?: "The connection to the camera was lost."
                return result(null)
            } catch (e: Unhelpful) {
                problem = e.message
                return result(null)
            }
            when (copied) {
                Copied.Yes -> {
                    fetched++
                    inARow = 0
                }
                Copied.No -> {
                    log("the camera did not hand over ${item.filename}")
                    failed++
                    if (++inARow >= MAX_IN_A_ROW) return result(null)
                }
                Copied.Stopped -> return result(why)
            }
        }
        return result(null)
    }

    /** Every file on every card. */
    private suspend fun look(): List<CameraMediaItem> = again {
        var files: List<CameraMediaItem>? = null
        var cards = 0
        // right after it was woken up the camera may still be reading its card
        for (attempt in 1..LOOKS) {
            if (attempt > 1) delay(LOOK_AGAIN_MS)
            files = camera.run { cam ->
                battery = cam.batteryPercent
                val all = cam.listStorages()
                cards = all.size
                val lists = all.map { cam.readMedia(it.id) }
                if (lists.isEmpty() || null in lists) null else lists.flatMap { it.orEmpty() }
            }
            if (files != null) break
        }
        files ?: throw Unhelpful(if (cards == 0) "The camera shows no memory card." else "The camera did not say what is on its memory card.")
    }

    private suspend fun copy(item: CameraMediaItem, progress: (Long) -> Unit): Copied {
        val part = queue.begin(item.filename)
        var thumb: ByteArray? = null
        var phoneProblem: IOException? = null
        why = null
        val arrived = camera.run { cam ->
            battery = cam.batteryPercent
            try {
                val whole = part.outputStream().use { file ->
                    val out = Tattling(file) { phoneProblem = it }
                    cam.download(item, out, keepGoing = { stop(battery).also { why = it } == null }) { done, _ -> progress(done) }
                }
                if (whole) thumb = runCatching { cam.thumbnail(item) }.getOrNull()
                whole
            } catch (e: IOException) {
                // the phone's own trouble is no reason to give up the connection to the camera
                if (phoneProblem == null) throw e
                false
            }
        }
        phoneProblem?.let {
            part.delete()
            throw Unhelpful("The phone could not store ${item.filename}: ${it.message ?: "its storage may be full"}")
        }
        if (!arrived || (item.sizeBytes > 0 && part.length() != item.sizeBytes)) {
            if (arrived) log("${item.filename}: ${part.length()} bytes arrived instead of ${item.sizeBytes}")
            part.delete()
            return if (why != null) Copied.Stopped else Copied.No
        }
        queue.finish(part, item.filename, item.epochSeconds, thumb)
        return Copied.Yes
    }

    /** Waits for the connection and tries [block], and does so again when the connection is lost meanwhile. */
    private suspend fun <T> again(block: suspend () -> T): T {
        for (attempt in 1 until TRIES) {
            camera.ready()
            try {
                return block()
            } catch (e: IOException) {
                log("lost the camera: ${e.message ?: e.javaClass.simpleName}")
            }
        }
        camera.ready()
        return block()
    }

    /** Tells apart the phone failing to write from the camera failing to send: both are IOExceptions. */
    private class Tattling(private val out: OutputStream, private val failed: (IOException) -> Unit) : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) = try {
            out.write(b, off, len)
        } catch (e: IOException) {
            failed(e)
            throw e
        }
    }

    companion object {
        /** Storage the backup leaves free on the phone. */
        const val ROOM_TO_KEEP = 3_000_000_000L
        private const val MAX_IN_A_ROW = 3
        private const val TRIES = 3
        private const val LOOKS = 3
        private const val LOOK_AGAIN_MS = 2_000L
    }
}
