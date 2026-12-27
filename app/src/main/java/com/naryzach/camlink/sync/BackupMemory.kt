package com.naryzach.camlink.sync

import com.naryzach.camlink.sync.BackupRun.Stop

/** What the backup has to remember when the app is closed in between. */
data class BackupMemory(
    /** Photos may have been taken since the last complete look at the camera's cards. */
    val somethingNew: Boolean = false,
    /** How often in a row a run failed, or an automatic one found nothing. */
    val failures: Int = 0,
    val emptyRuns: Int = 0,
    /** No automatic run before this (milliseconds since 1970). */
    val notBefore: Long = 0L,
    /** How many files on the cards are older than the backup, and how large they are together. */
    val leftOut: Int = 0,
    val leftOutBytes: Long = 0L,
    /** When the camera was last heard or connected (milliseconds since 1970). */
    val lastContact: Long = 0L,
    val lastSentSec: Long = 0L,
    /** The start date was chosen, and the camera's cards have not been looked at since. */
    val newStart: Boolean = false,
    /** The start date was chosen, and nobody has looked since whether the server has photos that this phone knows nothing of. */
    val unsureOfServer: Boolean = false,
) {
    /**
     * How it goes on after a run that ended at [now]. [shotMeanwhile]: the camera has taken a photo since the run looked at its cards.
     * [otherStart]: the user has chosen another start date since the run began, so it looked for the wrong photos.
     */
    fun after(result: BackupRun.Result, byHand: Boolean, shotMeanwhile: Boolean, now: Long, otherStart: Boolean = false): BackupMemory {
        val seen = if (result.leftOut == null || otherStart) this else copy(leftOut = result.leftOut, leftOutBytes = result.leftOutBytes, newStart = false)
        return when {
            otherStart -> seen.copy(somethingNew = true, notBefore = 0L)
            result.stop != null -> seen.copy(somethingNew = true, notBefore = now + pauseAfter(result.stop))
            result.problem != null -> seen.copy(somethingNew = true, failures = failures + 1, notBefore = now + BackupTrigger.pauseAfter(failures + 1))
            else -> seen.copy(somethingNew = shotMeanwhile, failures = 0, notBefore = 0L, emptyRuns = if (byHand || result.fetched > 0) 0 else emptyRuns + 1)
        }
    }

    /** With another start date. Of the files that were left alone, [before] were to be fetched anyway with the former one, and [now] are with this one. */
    fun startingAnew(before: BackupLedger.Amount, now: BackupLedger.Amount): BackupMemory = copy(
        newStart = true, unsureOfServer = true, somethingNew = true, failures = 0, emptyRuns = 0, notBefore = 0L,
        leftOut = (leftOut + before.files - now.files).coerceAtLeast(0), leftOutBytes = (leftOutBytes + before.bytes - now.bytes).coerceAtLeast(0L),
    )

    /** What [startingAnew] would fetch in addition. Files that are no longer on the cards still have their line in the ledger, so not more than was left out last. */
    fun moreWhenStarting(before: BackupLedger.Amount, now: BackupLedger.Amount) =
        BackupLedger.Amount((now.files - before.files).coerceIn(0, leftOut), (now.bytes - before.bytes).coerceIn(0L, leftOutBytes))

    private fun pauseAfter(stop: Stop): Long = when (stop) {
        Stop.ByHand -> 3 * 60
        Stop.PhoneInUse, Stop.CameraInUse -> 2
        Stop.CameraBattery -> 12 * 60
        Stop.PhoneBattery, Stop.PhoneFull -> 0 // it starts again when there is enough
    } * 60_000L
}

/** Decides when a run that began by itself has to stop: it must not be in anybody's way, or empty a battery. Times are in milliseconds. */
class StopRule(private val began: Long) {
    private var inUseSince: Long? = null

    /** Null means: go on. [cameraBattery] and [phoneBattery] are in percent; the camera does not always say. */
    fun decide(now: Long, phoneInUse: Boolean, cameraBattery: Int?, phoneBattery: Int, charging: Boolean): Stop? {
        inUseSince = if (phoneInUse) inUseSince ?: now else null
        val battery = cameraBattery ?: HALF
        return when {
            inUseSince.let { it != null && now - it >= IN_USE_MS } -> Stop.PhoneInUse
            battery <= LOW || (battery <= HALF && now - began >= AT_HALF_MS) -> Stop.CameraBattery
            !charging && phoneBattery < BackupTrigger.MIN_BATTERY - 5 -> Stop.PhoneBattery
            else -> null
        }
    }

    private companion object {
        /** Long enough to look at the time or a message. */
        const val IN_USE_MS = 15_000L

        /** A camera whose battery is half full gives a long transfer in several parts. */
        const val HALF = 50
        const val LOW = 25
        const val AT_HALF_MS = 20 * 60_000L
    }
}
