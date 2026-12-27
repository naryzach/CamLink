package com.naryzach.camlink

import com.naryzach.camlink.canon.CameraPower
import com.naryzach.camlink.eos.CameraMediaItem
import com.naryzach.camlink.sync.BackupLedger
import com.naryzach.camlink.sync.BackupMemory
import com.naryzach.camlink.sync.BackupPlan
import com.naryzach.camlink.sync.BackupPlan.Known
import com.naryzach.camlink.sync.BackupQueue
import com.naryzach.camlink.sync.BackupRun
import com.naryzach.camlink.sync.BackupRun.Stop
import com.naryzach.camlink.sync.BackupTrigger
import com.naryzach.camlink.sync.BackupTrigger.Wait
import com.naryzach.camlink.sync.Shot
import com.naryzach.camlink.sync.StopRule
import com.naryzach.camlink.sync.startDateOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/** The parts of the backup that need neither a camera nor a server. */
class BackupPartsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val today = Instant.parse("2026-12-23T15:00:00Z").epochSecond
    private val day = 24 * 3600L

    // --- recognizing files

    @Test
    fun `a file is recognized by name, size and time`() {
        val shot = Shot("L59A0001.CR3", 30_000_000, today)
        assertTrue(shot.sameAs(Shot("l59a0001.cr3", 30_000_000, today)))
        assertTrue("another time zone", shot.sameAs(shot.copy(takenSec = today - 9 * 3600)))
        assertTrue("size not known", shot.sameAs(shot.copy(sizeBytes = 0)))
        assertFalse("the numbers have started again", shot.sameAs(shot.copy(takenSec = today - 400 * day)))
        assertFalse(shot.sameAs(shot.copy(sizeBytes = 30_000_001)))
        assertFalse(shot.sameAs(shot.copy(name = "L59A0002.CR3")))
    }

    @Test
    fun `the ledger is still there after a restart`() {
        val file = File(folder.root, "ledger.txt")
        val sent = Shot("L59A0001.CR3", 30_000_000, today)
        val old = Shot("L59A0000.CR3", 29_000_000, today - 90 * day)
        BackupLedger(file).add(listOf(BackupLedger.Entry(sent, "/photos/2026/2026-12-23/L59A0001.CR3", today + 60), BackupLedger.Entry(old, "", today + 60)))

        val again = BackupLedger(file)
        assertEquals("/photos/2026/2026-12-23/L59A0001.CR3", again.find(sent)?.remotePath)
        assertEquals(false, again.find(old)?.uploaded)
        assertNull(again.find(sent.copy(name = "L59A0002.CR3")))
        assertEquals(1, again.uploaded)
        assertEquals(BackupLedger.Amount(1, 29_000_000), again.leftAlone(0))
    }

    @Test
    fun `an old file that was backed up later counts as backed up`() {
        val ledger = BackupLedger(File(folder.root, "ledger.txt"))
        val shot = Shot("L59A0000.CR3", 29_000_000, today)
        ledger.add(BackupLedger.Entry(shot, "", today))
        ledger.add(BackupLedger.Entry(shot, "/photos/x/L59A0000.CR3", today))
        assertEquals(true, ledger.find(shot)?.uploaded)
        assertEquals(2, ledger.changes.value)
    }

    @Test
    fun `counts what was left alone since a day`() {
        val ledger = BackupLedger(File(folder.root, "ledger.txt"))
        val shots = (1..5).map { Shot("L59A000$it.CR3", 1000, today - it * day) }
        ledger.add(shots.map { BackupLedger.Entry(it, "", today) })
        assertEquals(BackupLedger.Amount(3, 3000), ledger.leftAlone(today - 3 * day))
        ledger.add(BackupLedger.Entry(shots[1], "/photos/2026/2026-12-21/L59A0002.CR3", today)) // backed up later
        assertEquals(BackupLedger.Amount(2, 2000), ledger.leftAlone(today - 3 * day))
        assertEquals(BackupLedger.Amount(), ledger.leftAlone(today))
    }

    @Test
    fun `a line that was cut off does not spoil the next one`() {
        val file = File(folder.root, "ledger.txt")
        val first = Shot("L59A0001.CR3", 1, today)
        val next = Shot("L59A0003.CR3", 3, today)
        BackupLedger(file).add(BackupLedger.Entry(first, "/a", today))
        file.appendText("L59A0002.CR3\t2\t17") // the app was killed here
        BackupLedger(file).add(BackupLedger.Entry(next, "/c", today))

        val again = BackupLedger(file)
        assertNotNull(again.find(first))
        assertNotNull(again.find(next))
        assertNull(again.find(Shot("L59A0002.CR3", 2, 0)))
    }

    // --- the files waiting on the phone

    @Test
    fun `what was fetched waits across restarts, newest first, and half a file does not count`() {
        val dir = File(folder.root, "queue")
        val queue = BackupQueue(dir)
        queue.begin("OLD_1.JPG").let { it.writeBytes(ByteArray(10)); queue.finish(it, "OLD_1.JPG", today - day) }
        queue.begin("NEW_1.CR3").let { it.writeBytes(ByteArray(20)); queue.finish(it, "NEW_1.CR3", today, thumb = byteArrayOf(1, 2)) }
        queue.begin("HALF.CR3").writeBytes(ByteArray(5))

        val items = BackupQueue(dir).items()
        assertEquals(listOf(Shot("NEW_1.CR3", 20, today), Shot("OLD_1.JPG", 10, today - day)), items.map { it.shot })
        assertTrue(items.first().thumb.isFile)

        BackupQueue(dir).clean()
        assertEquals(3, dir.listFiles()!!.size) // two photos and a thumbnail; the half one is gone
        items.forEach(queue::remove)
        assertEquals(0, dir.listFiles()!!.size)
    }

    // --- what to fetch

    private fun item(name: String, taken: Long, size: Long = 1000, card: Int = 1) = CameraMediaItem(name.hashCode() xor card, card, 0, size, 0, name, taken)

    private fun plan(files: List<CameraMediaItem>, since: Long, videos: Boolean = false, known: Map<String, Known> = emptyMap()) =
        BackupPlan.of(files, since, videos) { known[it.name] }

    @Test
    fun `the first look at a full card fetches only what is new`() {
        val old = List(50) { item("OLD_$it.CR3", today - 30 * day - it) }
        val new = listOf(item("NEW_1.CR3", today - 60), item("NEW_1.JPG", today - 60), item("NEW_2.CR3", today))
        val plan = plan(old + new, since = today - day)
        assertEquals(listOf("NEW_2.CR3", "NEW_1.CR3", "NEW_1.JPG"), plan.fetch.map { it.filename })
        assertEquals(50, plan.skip.size)
        assertEquals(50, plan.leftOut)
    }

    @Test
    fun `new photos with an old date are fetched from a card that is known`() {
        val known = List(50) { item("OLD_$it.CR3", today - 30 * day) }
        val resetClock = List(4) { item("NEW_$it.CR3", 1_704_067_200L) } // the first of January 2024
        val plan = plan(known + resetClock, since = today, known = known.associate { it.filename to Known.LeftOut })
        assertEquals(4, plan.fetch.size)
        assertEquals(0, plan.skip.size)
        assertEquals(50, plan.leftOut)
    }

    @Test
    fun `another card full of old photos is left alone`() {
        val first = List(500) { item("A_$it.CR3", today - 30 * day, card = 1) }
        val second = List(300) { item("B_$it.CR3", today - 60 * day, card = 2) } + item("B_NEW.CR3", today, card = 2)
        val plan = plan(first + second, since = today - day, known = first.associate { it.filename to Known.OnServer })
        assertEquals(listOf("B_NEW.CR3"), plan.fetch.map { it.filename })
        assertEquals(300, plan.leftOut)
    }

    @Test
    fun `asking for everything fetches what was left out, but nothing twice`() {
        val files = listOf(item("A.CR3", today - 99 * day), item("B.CR3", today - 98 * day), item("C.CR3", today - 97 * day), item("D.CR3", today))
        val plan = plan(files, since = 0, known = mapOf("A.CR3" to Known.LeftOut, "B.CR3" to Known.OnServer, "C.CR3" to Known.Waiting))
        assertEquals(listOf("D.CR3", "A.CR3"), plan.fetch.map { it.filename })
        assertEquals(0, plan.leftOut)
    }

    @Test
    fun `an earlier start date fetches what was left out since then`() {
        val files = (1..10).map { item("P_$it.CR3", today - it * day) }
        val plan = plan(files, since = today - 3 * day, known = files.associate { it.filename to Known.LeftOut })
        assertEquals(listOf("P_1.CR3", "P_2.CR3", "P_3.CR3"), plan.fetch.map { it.filename })
        assertEquals(7, plan.leftOut)
    }

    @Test
    fun `a later start date leaves out what was not fetched yet, however much of the card is known`() {
        val files = List(50) { item("SENT_$it.CR3", today - 5 * day) } + List(4) { item("WAITING_$it.CR3", today - 2 * day) } + item("NEW.CR3", today)
        fun fetched(newStart: Boolean) = BackupPlan.of(files, today - day, videos = false, newStart) { shot -> Known.OnServer.takeIf { shot.name.startsWith("SENT") } }
        assertEquals("they look like photos from a camera whose clock was reset", 5, fetched(newStart = false).fetch.size)
        val plan = fetched(newStart = true)
        assertEquals(listOf("NEW.CR3"), plan.fetch.map { it.filename })
        assertEquals(4, plan.skip.size)
        assertEquals(4, plan.leftOut)
    }

    @Test
    fun `starts on the day on which it is switched on, or on the day before when it is morning`() {
        assertEquals(LocalDate.of(2026, 12, 26), BackupPlan.firstDay(LocalDateTime.of(2026, 12, 26, 23, 59)))
        assertEquals(LocalDate.of(2026, 12, 26), BackupPlan.firstDay(LocalDateTime.of(2026, 12, 26, 12, 0)))
        assertEquals(LocalDate.of(2026, 12, 25), BackupPlan.firstDay(LocalDateTime.of(2026, 12, 26, 11, 59)))
    }

    @Test
    fun `a start date begins at midnight where the phone is`() {
        val west = ZoneId.of("America/Los_Angeles")
        assertEquals(Instant.parse("2026-12-23T08:00:00Z").epochSecond, BackupPlan.startOf(LocalDate.of(2026, 12, 23), west))
        assertEquals("also photos without a time", 0L, BackupPlan.startOf(BackupPlan.EVERYTHING, west))
    }

    @Test
    fun `what an older version stored becomes a start date`() {
        val midnightInTheWest = Instant.parse("2026-12-23T08:00:00Z").epochSecond
        assertEquals(LocalDate.of(2026, 12, 23), startDateOf(midnightInTheWest, ZoneId.of("America/Los_Angeles")))
        assertEquals(LocalDate.of(2026, 12, 23), startDateOf(midnightInTheWest, ZoneId.of("America/New_York")))
        assertEquals(BackupPlan.EVERYTHING, startDateOf(0, ZoneId.of("America/New_York")))
        assertNull(startDateOf(-1, ZoneId.of("America/New_York")))
    }

    @Test
    fun `folders from long before the start date need not be looked into`() {
        val start = LocalDate.of(2027, 1, 1)
        val names = listOf("2025", "2026", "2027", "2026-12-29", "2026-12-30", "2027-01-01", "undated", "Holidays", "2026-02-31", "1080")
        assertEquals(listOf("2025", "2026-12-29"), names.filter { BackupPlan.isBefore(it, start) })
        assertEquals(emptyList<String>(), names.filter { BackupPlan.isBefore(it, BackupPlan.EVERYTHING) })
    }

    @Test
    fun `videos only when they are wanted, and old ones never by accident`() {
        val photos = List(100) { item("P_$it.JPG", today - 30 * day) }
        val videos = List(20) { item("V_$it.MP4", today - 30 * day) } + item("V_NEW.MP4", today)
        val known = photos.associate { it.filename to Known.LeftOut }
        assertEquals(0, plan(photos + videos, since = today - day, videos = false, known = known).fetch.size)
        // the hundred known photos say nothing about whether the twenty old videos are new
        assertEquals(listOf("V_NEW.MP4"), plan(photos + videos, since = today - day, videos = true, known = known).fetch.map { it.filename })
    }

    @Test
    fun `every day has its folder, in the phone's time`() {
        val evening = Instant.parse("2027-01-01T05:30:00Z").epochSecond
        assertEquals("/photos/2026/2026-12-31", BackupPlan.folder("/photos", evening, ZoneId.of("America/Denver")))
        assertEquals("/2027/2027-01-01", BackupPlan.folder("/", evening, ZoneId.of("Europe/Berlin")))
        assertEquals("photos/undated", BackupPlan.folder("photos", 0, ZoneId.of("UTC")))
    }

    // --- when to start

    private val hour = 3_600_000L
    private val ready = BackupTrigger.Moment(
        now = 10 * hour, somethingNew = true, camera = CameraPower.SwitchedOff, cameraSince = 10 * hour - 90_000, cameraHeard = 10 * hour - 2_000,
        cameraSignal = -60, linked = false, sleepsWhenOff = false, phoneInUse = false, charging = false, batteryPercent = 80, onlyWhileCharging = false, notBefore = 0, room = true,
    )

    // --- when to stop, and what happens after that

    private fun ended(stop: Stop? = null, problem: String? = null, fetched: Int = 0) = BackupRun.Result(fetched, 0, 7, 700, stop, problem)

    @Test
    fun `a complete run settles it, and every failure in a row makes the pause longer`() {
        val now = 1_000_000_000_000L
        val used = BackupMemory(somethingNew = true, failures = 2, notBefore = now, emptyRuns = 3)
        assertEquals(BackupMemory(leftOut = 7, leftOutBytes = 700), used.after(ended(fetched = 4), byHand = false, shotMeanwhile = false, now))
        assertEquals("found nothing", 4, used.after(ended(), byHand = false, shotMeanwhile = false, now).emptyRuns)
        assertEquals("asked for by the user", 0, used.after(ended(), byHand = true, shotMeanwhile = false, now).emptyRuns)
        assertTrue("a photo was taken in the meantime", used.after(ended(fetched = 4), byHand = false, shotMeanwhile = true, now).somethingNew)

        var memory = BackupMemory(somethingNew = true, leftOut = 5)
        val pauses = List(3) {
            memory = memory.after(BackupRun.Result(0, 0, null, 0, null, "no Wi-Fi"), byHand = false, shotMeanwhile = false, now)
            (memory.notBefore - now) / 60_000
        }
        assertEquals(listOf(2L, 10L, 30L), pauses)
        assertEquals(3, memory.failures)
        assertTrue(memory.somethingNew)
        assertEquals("the cards were not looked at", 5, memory.leftOut)
    }

    @Test
    fun `another start date is kept in mind until the cards have been looked at`() {
        val now = 1_000_000_000_000L
        // 600 photos were left out, and 100 of them are from after the new start date
        val chosen = BackupMemory(leftOut = 600, leftOutBytes = 6000, failures = 3, emptyRuns = 2, notBefore = now + 1)
            .startingAnew(before = BackupLedger.Amount(), now = BackupLedger.Amount(100, 1000))
        assertEquals(BackupMemory(somethingNew = true, leftOut = 500, leftOutBytes = 5000, newStart = true, unsureOfServer = true), chosen)
        val back = chosen.startingAnew(before = BackupLedger.Amount(100, 1000), now = BackupLedger.Amount())
        assertEquals("changed one's mind", 600 to 6000L, back.leftOut to back.leftOutBytes)

        val unreachable = chosen.after(BackupRun.Result(0, 0, null, 0, null, "no Wi-Fi"), byHand = false, shotMeanwhile = false, now)
        assertTrue(unreachable.newStart)
        assertFalse("the rest is known by then", chosen.after(ended(Stop.CameraBattery), byHand = false, shotMeanwhile = false, now).newStart)
        assertEquals("only a look at the server changes that", BackupMemory(leftOut = 7, leftOutBytes = 700, unsureOfServer = true), chosen.after(ended(fetched = 4), byHand = false, shotMeanwhile = false, now))

        val meanwhile = chosen.after(ended(fetched = 4), byHand = false, shotMeanwhile = false, now, otherStart = true)
        assertEquals("the run had the former date, so another one follows at once", chosen, meanwhile)
    }

    @Test
    fun `says how much more an earlier start date fetches`() {
        val memory = BackupMemory(leftOut = 600, leftOutBytes = 6000)
        assertEquals(BackupLedger.Amount(90, 900), memory.moreWhenStarting(before = BackupLedger.Amount(10, 100), now = BackupLedger.Amount(100, 1000)))
        assertEquals("a later one", BackupLedger.Amount(), memory.moreWhenStarting(before = BackupLedger.Amount(10, 100), now = BackupLedger.Amount()))
        assertEquals("the card was erased", BackupLedger.Amount(), BackupMemory().moreWhenStarting(before = BackupLedger.Amount(), now = BackupLedger.Amount(100, 1000)))
    }

    @Test
    fun `a run that was stopped is no failure and goes on later`() {
        val now = 1_000_000_000_000L
        fun minutes(stop: Stop) = BackupMemory(somethingNew = true).after(ended(stop), byHand = false, shotMeanwhile = false, now).let {
            assertTrue(it.somethingNew)
            assertEquals(0, it.failures)
            (it.notBefore - now) / 60_000
        }
        assertEquals(2, minutes(Stop.PhoneInUse))
        assertEquals("the user does not want it now", 180, minutes(Stop.ByHand))
        assertEquals(720, minutes(Stop.CameraBattery))
        assertEquals("a button was pressed while the connection broke", Stop.ByHand, ended(problem = "lost").because(Stop.ByHand).stop)
        assertNull(ended(problem = "lost").because(Stop.ByHand).problem)
    }

    @Test
    fun `an automatic run gives way when the phone is in use, but not for a glance at it`() {
        val rule = StopRule(began = 0)
        fun at(second: Int, inUse: Boolean) = rule.decide(second * 1000L, inUse, cameraBattery = 100, phoneBattery = 80, charging = false)
        assertNull(at(0, true))
        assertNull(at(14, true))
        assertNull(at(20, false))
        assertNull("counted from the start again", at(21, true))
        assertNull(at(35, true))
        assertEquals(Stop.PhoneInUse, at(36, true))
    }

    @Test
    fun `an automatic run spares the batteries`() {
        fun after(minutes: Int, camera: Int?, phone: Int = 80, charging: Boolean = false) = StopRule(0).decide(minutes * 60_000L, false, camera, phone, charging)
        assertNull(after(300, camera = 75))
        assertNull(after(19, camera = 50))
        assertEquals(Stop.CameraBattery, after(20, camera = 50))
        assertEquals("the camera does not say", Stop.CameraBattery, after(20, camera = null))
        assertEquals(Stop.CameraBattery, after(0, camera = 25))
        assertEquals(Stop.PhoneBattery, after(0, camera = 100, phone = 14))
        assertNull(after(0, camera = 100, phone = 14, charging = true))
    }

    @Test
    fun `starts by itself once the camera is switched off and the phone put away`() {
        assertNull(BackupTrigger.decide(ready))
        assertEquals(Wait.NothingNew, BackupTrigger.decide(ready.copy(somethingNew = false)))
        assertEquals(Wait.PhoneInUse, BackupTrigger.decide(ready.copy(phoneInUse = true)))
        assertEquals("only switched off for a moment", Wait.CameraOn, BackupTrigger.decide(ready.copy(cameraSince = ready.now - 20_000)))
        assertEquals(Wait.CameraOn, BackupTrigger.decide(ready.copy(camera = CameraPower.On)))
        assertEquals(Wait.CameraOn, BackupTrigger.decide(ready.copy(linked = true)))
        assertEquals(Wait.CameraAway, BackupTrigger.decide(ready.copy(cameraHeard = ready.now - 5 * 60_000)))
        assertEquals(Wait.CameraAway, BackupTrigger.decide(ready.copy(camera = null)))
        assertEquals("Bluetooth reaches farther than its Wi-Fi", Wait.CameraAway, BackupTrigger.decide(ready.copy(cameraSignal = -92)))
        assertEquals(Wait.Storage, BackupTrigger.decide(ready.copy(room = false)))
        assertEquals("waking the camera would be for nothing", Wait.Vpn, BackupTrigger.decide(ready.copy(vpnInTheWay = true)))
        assertEquals("nobody would answer Android's question", Wait.FirstTime, BackupTrigger.decide(ready.copy(wouldAsk = true)))
        assertEquals(Wait.Retry, BackupTrigger.decide(ready.copy(notBefore = ready.now + 1)))
    }

    @Test
    fun `a camera that fell asleep by itself is left alone longer`() {
        val asleep = ready.copy(camera = CameraPower.AutoPowerOff)
        assertEquals(Wait.CameraOn, BackupTrigger.decide(asleep))
        assertNull(BackupTrigger.decide(asleep.copy(cameraSince = ready.now - 11 * 60_000)))
        assertNull("a GoPro says asleep when it is switched off", BackupTrigger.decide(asleep.copy(sleepsWhenOff = true)))
    }

    @Test
    fun `spares the phone's battery`() {
        assertEquals(Wait.Battery, BackupTrigger.decide(ready.copy(batteryPercent = 12)))
        assertNull(BackupTrigger.decide(ready.copy(batteryPercent = 12, charging = true)))
        assertEquals(Wait.Charger, BackupTrigger.decide(ready.copy(onlyWhileCharging = true)))
        assertNull(BackupTrigger.decide(ready.copy(onlyWhileCharging = true, charging = true)))
    }

    @Test
    fun `waits longer after every failure`() {
        assertEquals(listOf(2L, 10L, 30L, 60L, 180L, 720L, 720L), (1..7).map { BackupTrigger.pauseAfter(it) / 60_000 })
    }

    @Test
    fun `looks again after the camera was out of reach, less often when that was no use`() {
        val hour = 3_600_000L
        assertFalse(BackupTrigger.mayHaveBeenUsed(20 * 60_000L, emptyRuns = 0))
        assertTrue(BackupTrigger.mayHaveBeenUsed(hour, emptyRuns = 0))
        assertFalse(BackupTrigger.mayHaveBeenUsed(hour, emptyRuns = 2))
        assertTrue(BackupTrigger.mayHaveBeenUsed(9 * hour, emptyRuns = 4))
        assertFalse(BackupTrigger.mayHaveBeenUsed(9 * hour, emptyRuns = 100))
        assertTrue("once a day in any case", BackupTrigger.mayHaveBeenUsed(24 * hour, emptyRuns = 100))
    }
}
