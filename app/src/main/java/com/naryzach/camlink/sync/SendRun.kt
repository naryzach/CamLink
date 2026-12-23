package com.naryzach.camlink.sync

import com.jcraft.jsch.JSchException
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

/** Sends files to the server, all of them over one connection. */
class SendRun(
    private val session: SftpSession,
    /** The folder on the server that the folders by date go into. */
    private val base: String,
    private val ledger: BackupLedger,
    private val keepGoing: () -> Boolean = { true },
    private val onProgress: (Progress) -> Unit = {},
    private val log: (String) -> Unit = {},
    private val nowSec: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    /** Something to be sent. [open] gives it from its beginning; [sent] is called once it is on the server. */
    class Job(val shot: Shot, val open: () -> InputStream, val sent: (remotePath: String) -> Unit)

    class Progress(val name: String, val number: Int, val total: Int, val bytes: Long, val totalBytes: Long)

    /** [gone]: files that are no longer on the phone. [problem]: why files that are still there were not sent. */
    class Result(val sent: Int, val gone: Int, val problem: Exception?)

    /** Throws an [UploadStopped] when it was asked to stop, and whatever broke the connection when it breaks. */
    fun go(jobs: List<Job>): Result {
        var sent = 0
        var gone = 0
        var inARow = 0
        var problem: Exception? = null
        for ((i, job) in jobs.withIndex()) {
            if (!keepGoing()) throw UploadStopped()
            val shot = job.shot
            try {
                val stored = session.store(
                    BackupPlan.folder(base, shot.takenSec), shot.name, shot.sizeBytes, shot.takenSec, keepGoing,
                    onProgress = { onProgress(Progress(shot.name, i + 1, jobs.size, it, shot.sizeBytes)) },
                    open = job.open,
                )
                ledger.add(BackupLedger.Entry(shot, stored.path, nowSec()))
                job.sent(stored.path)
                sent++
                inARow = 0
                log(if (stored.wasThere) "${shot.name} was on the server already" else "sent ${shot.name} to ${stored.path}")
            } catch (e: UploadStopped) {
                throw e
            } catch (e: FileNotFoundException) {
                gone++
                log("${shot.name} is no longer on the phone")
            } catch (e: Exception) {
                log("could not send ${shot.name}: ${e.message ?: e.javaClass.simpleName}")
                // one file the server does not want is no reason to keep the others back, but a lost connection is
                if (!session.alive || e is JSchException || ++inARow >= MAX_IN_A_ROW) throw e
                problem = e
            }
        }
        return Result(sent, gone, problem)
    }

    companion object {
        private const val MAX_IN_A_ROW = 3

        /** The waiting files of [queue] as jobs. A file is deleted from the phone once it is on the server; before that [keep] gets its small picture. */
        fun jobsOf(queue: BackupQueue, keep: (remotePath: String, thumb: File) -> Unit = { _, _ -> }): List<Job> = queue.items().map { item ->
            Job(item.shot, open = { item.file.inputStream() }) { path ->
                if (item.thumb.isFile) runCatching { keep(path, item.thumb) }
                queue.remove(item)
            }
        }
    }
}
