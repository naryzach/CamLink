package com.naryzach.camlink.sync

import com.naryzach.camlink.eos.CameraMediaItem
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Which files on the camera's cards the backup fetches. */
class BackupPlan(
    /** To be copied, newest first. */
    val fetch: List<CameraMediaItem>,
    /** Seen for the first time and left alone, because they are older than the backup. */
    val skip: List<CameraMediaItem>,
    /** How many files on the cards are too old for the backup, [skip] included, and how large they are together. */
    val leftOut: Int,
    val leftOutBytes: Long,
) {
    /** What is known about a file on the card. */
    enum class Known { OnServer, Waiting, LeftOut }

    companion object {
        /** The start date of a backup that leaves nothing out. */
        val EVERYTHING: LocalDate = LocalDate.ofEpochDay(0)

        /** The start date when the user has not chosen one: the day on which the backup is switched on, and the day before too as long as it is morning. */
        fun firstDay(now: LocalDateTime): LocalDate = now.minusHours(12).toLocalDate()

        /** When [day] begins, in seconds since 1970, or 0 for [EVERYTHING]. The camera's clock is read in the phone's time zone, and so is this. */
        fun startOf(day: LocalDate, zone: ZoneId = ZoneId.systemDefault()): Long = if (day <= EVERYTHING) 0L else day.atStartOfDay(zone).toEpochSecond()

        /**
         * What the backup has not seen yet is new, unless it was taken before [sinceSec], when the backup starts (0 = everything is wanted).
         *
         * A camera whose clock was reset gives new photos an old date. So files with an older date are taken along when there are fewer of them than
         * files already known on the same card. When there are more, it is a card full of old photos. At the first look after the start date was
         * chosen ([newStart]) their number says nothing: they are what the user does not want.
         */
        fun of(files: List<CameraMediaItem>, sinceSec: Long, videos: Boolean, newStart: Boolean = false, known: (Shot) -> Known?): BackupPlan {
            val fetch = ArrayList<CameraMediaItem>()
            val skip = ArrayList<CameraMediaItem>()
            var leftOut = 0
            var leftOutBytes = 0L
            for ((_, group) in files.filter { it.isMedia && (videos || !it.isVideo) }.groupBy { it.storageId to it.isVideo }) {
                val byState = group.groupBy { known(it.shot()) }
                val (wanted, before) = byState[Known.LeftOut].orEmpty().partition { it.epochSeconds >= sinceSec }
                val (recent, older) = byState[null].orEmpty().partition { it.epochSeconds >= sinceSec }
                fetch += wanted + recent
                val news = !newStart && group.size - byState[null].orEmpty().size >= older.size
                if (news) fetch += older else skip += older
                for (item in if (news) before else before + older) {
                    leftOut++
                    leftOutBytes += item.sizeBytes
                }
            }
            return BackupPlan(onceEach(fetch).sortedWith(compareByDescending<CameraMediaItem> { it.epochSeconds }.thenBy { it.filename }), skip, leftOut, leftOutBytes)
        }

        /** A camera with two cards can be set to write every photo to both of them. */
        private fun onceEach(files: List<CameraMediaItem>): List<CameraMediaItem> {
            val seen = HashMap<String, MutableList<Shot>>()
            return files.filter { item ->
                val shot = item.shot()
                val same = seen.getOrPut(shot.name.lowercase()) { ArrayList(1) }
                same.none { it.sameAs(shot) }.also { if (it) same += shot }
            }
        }

        fun CameraMediaItem.shot(): Shot = Shot(filename, sizeBytes, epochSeconds)

        /** The folder on the server for a photo: one a day, for example /photos/2026/2026-12-23. */
        fun folder(base: String, takenSec: Long, zone: ZoneId = ZoneId.systemDefault()): String =
            SftpSession.join(base, if (takenSec <= 0) "undated" else DAY.format(Instant.ofEpochSecond(takenSec).atZone(zone)))

        /** Whether [name] is one of the folders made by [folder], for days before [day]. Two days are left for the time zones that the phone may have been in. */
        fun isBefore(name: String, day: LocalDate): Boolean {
            if (day <= EVERYTHING) return false
            val from = day.minusDays(2)
            if (YEAR.matches(name)) return name.toInt() in 1970 until from.year
            return runCatching { LocalDate.parse(name) }.getOrNull()?.isBefore(from) == true
        }

        private val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy/yyyy-MM-dd")
        private val YEAR = Regex("[0-9]{4}")
    }
}
