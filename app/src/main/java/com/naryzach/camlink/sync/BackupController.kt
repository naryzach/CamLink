package com.naryzach.camlink.sync

import android.app.KeyguardManager
import android.content.Context
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import com.naryzach.camlink.MainActivity
import com.naryzach.camlink.camera.CameraBrand
import com.naryzach.camlink.camera.RemoteCamera
import com.naryzach.camlink.canon.CameraPower
import com.naryzach.camlink.data.CameraPrefs
import com.naryzach.camlink.edit.PhotoFile
import com.naryzach.camlink.edit.PhotoPicture
import com.naryzach.camlink.eos.CameraMediaItem
import com.naryzach.camlink.eos.CameraWifiHub
import com.naryzach.camlink.eos.PhotosController
import com.naryzach.camlink.gopro.GoProConnector
import com.naryzach.camlink.link.CameraCommand
import com.naryzach.camlink.link.Heard
import com.naryzach.camlink.link.LinkBus
import com.naryzach.camlink.link.VpnPause
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.math.abs

/**
 * The backup of the camera's photos. It fetches what is new from the camera when neither the camera nor the phone is in use, and [BackupSender] takes
 * it to the user's server. When to do that is decided in [BackupTrigger], what to fetch in [BackupPlan] and [BackupRun].
 */
object BackupController {
    data class State(
        val fetching: Boolean = false,
        /** What it is doing, or what came of the last time. */
        val message: String = "",
        val isProblem: Boolean = false,
        /** The how manieth file of how many. */
        val number: Int = 0,
        val total: Int = 0,
        val bytes: Long = 0,
        val totalBytes: Long = 0,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var app: Context

    /** What has been fetched and not been sent yet. */
    lateinit var queue: BackupQueue
        private set
    lateinit var ledger: BackupLedger
        private set
    private lateinit var queueDir: File

    private val _ui = MutableStateFlow(State())
    val ui: StateFlow<State> = _ui.asStateFlow()

    private var job: Job? = null
    private var after: Job? = null

    @Volatile
    private var stopAsked = false

    /** The camera has taken a photo since the run began. */
    @Volatile
    private var shotMeanwhile = false
    private var lookedAt = 0L

    /** When the camera last said that it is on, as far as that is known here. */
    private var seenOnAt = 0L

    /** When everything on the cards was last known to be backed up. */
    @Volatile
    private var completeAt = -STILL_AWAKE_MS

    fun init(context: Context) {
        app = context.applicationContext
        queueDir = File(app.filesDir, "backup_queue").apply { mkdirs() }
        queue = BackupQueue(queueDir)
        ledger = BackupLedger(File(app.filesDir, "backup_ledger.txt"))
        scope.launch { LinkBus.heard.filterNotNull().collect(::onHeard) }
        // a link that is up, and not only for the backup, means that the camera is in use
        scope.launch {
            combine(LinkBus.status.map { it.connected }, LinkBus.quiet) { connected, quiet -> connected && !quiet }.distinctUntilChanged()
                .collectLatest { if (it) whileInUse() }
        }
        scope.launch { LinkBus.status.map { it.connected }.distinctUntilChanged().drop(1).collect { noteContact() } }
        scope.launch {
            CameraWifiHub.newPhotos.collect {
                shotMeanwhile = true
                somethingNew("a photo was taken")
            }
        }
        scope.launch { CameraPrefs.settings.map { it.camera?.address }.distinctUntilChanged().drop(1).collect { somethingNew("another camera") } }
    }

    private fun log(line: String) = LinkBus.log("backup: $line")

    /** Photos may be taken as long as the camera is in use, also after a look at its cards. Only right after it, the camera may just not be asleep yet. */
    private suspend fun whileInUse() {
        fun used() {
            if (SystemClock.elapsedRealtime() - completeAt > STILL_AWAKE_MS) somethingNew("the camera is in use")
        }
        delay(3_000) // the two things that make "in use" change one after the other
        SyncPrefs.remember { it.copy(notBefore = 0) } // whatever was in the way the last time, the battery for example, may be different now
        try {
            while (true) {
                used()
                delay(30_000)
            }
        } finally {
            used()
        }
    }

    // --- what the user asks for

    fun setAutomatic(on: Boolean) {
        if (on) {
            decideStart()
            SyncPrefs.setOptions { it.copy(automatic = true) }
            SyncPrefs.remember { it.copy(somethingNew = true, failures = 0, emptyRuns = 0, notBefore = 0) }
        } else {
            SyncPrefs.setOptions { it.copy(automatic = false) }
            BackupAlert.clear(app)
        }
        _ui.update { if (it.fetching) it else State() }
    }

    fun setVideos(on: Boolean) {
        SyncPrefs.setOptions { it.copy(videos = on) }
        if (on) somethingNew("videos too")
    }

    /** Fetches now, whatever else is going on. */
    fun getNow() {
        decideStart()
        if (!vpnInTheWay()) start(byHand = true)
    }

    /** Says so when connecting to the camera would be for nothing. */
    private fun vpnInTheWay(): Boolean {
        if (_ui.value.fetching || !VpnPause.needsConsent(app)) return false
        _ui.value = State(message = BackupTrigger.Wait.Vpn.words, isProblem = true)
        return true
    }

    /** Backs up the photos from [day] on. Older ones stay on the cards, also those that were to be fetched until now. */
    fun startFrom(day: LocalDate) {
        val former = SyncPrefs.options.value.since
        if (day == former) return
        log(if (day == BackupPlan.EVERYTHING) "without a start date" else "starts on $day")
        val before = if (former == null) BackupLedger.Amount() else ledger.leftAlone(BackupPlan.startOf(former))
        val now = ledger.leftAlone(BackupPlan.startOf(day))
        SyncPrefs.setOptions { it.copy(since = day) }
        SyncPrefs.remember { it.startingAnew(before, now) }
        _ui.update { if (it.fetching) it else State() }
    }

    /** Of the older files that are known to be on the cards, those that would be fetched too if the backup started on [day]. */
    fun moreFrom(day: LocalDate): BackupLedger.Amount {
        val former = SyncPrefs.options.value.since ?: return BackupLedger.Amount()
        return SyncPrefs.memory.value.moreWhenStarting(ledger.leftAlone(BackupPlan.startOf(former)), ledger.leftAlone(BackupPlan.startOf(day)))
    }

    /** Fetches the photos too that are older than the backup. */
    fun getEverything() {
        if (_ui.value.fetching || vpnInTheWay()) return
        startFrom(BackupPlan.EVERYTHING)
        start(byHand = true, everything = true)
    }

    /** Stops the fetching. What has been fetched is sent, and the rest is fetched another time. */
    fun stop() {
        if (job?.isActive != true) return
        stopAsked = true
        // there is nobody to ask while it is still connecting
        if (CameraWifiHub.state.value.phase != CameraWifiHub.PhaseState.Connected) CameraWifiHub.release(CameraWifiHub.Consumer.AutoBackup)
    }

    /** The backup starts when it is switched on, unless the user has chosen a start date. */
    private fun decideStart() {
        if (SyncPrefs.options.value.since == null) startFrom(BackupPlan.firstDay(LocalDateTime.now()))
    }

    // --- when to fetch without being asked

    private fun onHeard(heard: Heard) {
        val now = System.currentTimeMillis()
        val memory = SyncPrefs.memory.value
        when {
            // it may have been on for a moment only, and off again by now
            heard.onAtMs > seenOnAt -> {
                seenOnAt = heard.onAtMs
                somethingNew("the camera is switched on")
            }
            memory.lastContact > 0 && BackupTrigger.mayHaveBeenUsed(now - memory.lastContact, memory.emptyRuns) -> somethingNew("the camera was out of reach")
        }
        if (abs(now - memory.lastContact) > CONTACT_EVERY_MS) noteContact()
        // it says something several times a second
        if (heard.atMs - lookedAt < LOOK_EVERY_MS || job?.isActive == true) return
        lookedAt = heard.atMs
        if (waitingFor() == null) start(byHand = false)
    }

    private fun noteContact() = SyncPrefs.remember { it.copy(lastContact = System.currentTimeMillis()) }

    private fun somethingNew(why: String) {
        if (!SyncPrefs.options.value.automatic || SyncPrefs.memory.value.somethingNew) return
        log("there may be new photos: $why")
        SyncPrefs.remember { it.copy(somethingNew = true) }
    }

    /** What an automatic run is waiting for. Null when it can start, or when there are none. */
    fun waitingFor(): BackupTrigger.Wait? {
        val options = SyncPrefs.options.value
        val memory = SyncPrefs.memory.value
        if (!options.automatic || !SyncPrefs.current.isConfigured || !memory.somethingNew) return BackupTrigger.Wait.NothingNew
        val heard = LinkBus.heard.value
        val now = SystemClock.elapsedRealtime()
        val wait = BackupTrigger.decide(
            BackupTrigger.Moment(
                now = now,
                somethingNew = true,
                camera = heard?.power,
                cameraSince = heard?.sinceMs ?: 0,
                cameraHeard = heard?.atMs ?: 0,
                cameraSignal = heard?.signal ?: 0,
                linked = LinkBus.status.value.connected,
                sleepsWhenOff = CameraPrefs.current.camera?.brand == CameraBrand.GoPro,
                phoneInUse = phoneInUse(),
                charging = charging(),
                batteryPercent = batteryPercent(),
                onlyWhileCharging = options.onlyWhileCharging,
                // kept as the time of day, because it has to survive a restart of the phone; and that can be set wrong
                notBefore = now + (memory.notBefore - System.currentTimeMillis()).coerceAtMost(LONGEST_PAUSE_MS),
                room = queueDir.usableSpace > BackupRun.ROOM_TO_KEEP,
                vpnInTheWay = VpnPause.needsConsent(app),
                wouldAsk = wouldAsk(),
            ),
        )
        return wait ?: if (showsCarScreen()) BackupTrigger.Wait.PhoneInUse else null
    }

    /** Android lets the phone into the camera's network without a question only when the user has agreed to it before. */
    private fun wouldAsk(): Boolean {
        val settings = CameraPrefs.current
        val otherWayIn = settings.cameraIp.isNotBlank() || GoProConnector.pretendHost != null
        return !otherWayIn && settings.camera?.address !in settings.agreedWifi
    }

    /** How the automatic backup stands, in words for the screens. Asks the system for a few things, so not on the screen's own thread. */
    fun standing(): String {
        val settings = CameraPrefs.current
        return when {
            !SyncPrefs.options.value.automatic -> ""
            !SyncPrefs.current.isConfigured -> "Set up your server on the Sync page first."
            settings.camera == null -> "Pair your camera on the Home page first."
            !settings.keepOn -> "CamLink is turned off, so it cannot get new photos."
            settings.paused -> "CamLink is paused, so it cannot get new photos."
            else -> waitingFor()?.words ?: "Getting new photos in a moment."
        }
    }

    private fun phoneInUse(): Boolean {
        val unlocked = app.getSystemService(PowerManager::class.java).isInteractive && !app.getSystemService(KeyguardManager::class.java).isKeyguardLocked
        return unlocked || app.getSystemService(AudioManager::class.java).mode != AudioManager.MODE_NORMAL // in a call
    }

    private fun charging(): Boolean = app.getSystemService(BatteryManager::class.java).isCharging

    private fun batteryPercent(): Int = app.getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it in 1..100 } ?: 100

    /** Android Auto without a cable goes over Wi-Fi, and would break off. */
    private fun showsCarScreen(): Boolean = runCatching {
        app.contentResolver.query(Uri.parse("content://androidx.car.app.connection"), arrayOf("CarConnectionState"), null, null, null)?.use { it.moveToFirst() && it.getInt(0) == 2 }
    }.getOrNull() == true

    // --- fetching

    @Synchronized
    private fun start(byHand: Boolean, everything: Boolean = false) {
        if (job?.isActive == true) return
        after?.cancel()
        stopAsked = false
        shotMeanwhile = false
        job = scope.launch { work(byHand, everything) }
    }

    private suspend fun work(byHand: Boolean, everything: Boolean) {
        // the phone would fall asleep in the middle of it. Held for a while at a time, so that it ends in any case
        val awake = app.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "camlink:fetch").apply { setReferenceCounted(false) }
        awake.acquire(AWAKE_MS)
        val since = SyncPrefs.options.value.since ?: BackupPlan.firstDay(LocalDateTime.now())
        try {
            log("fetching ${if (byHand) "because you asked for it" else "by itself"}")
            if (everything || SyncPrefs.memory.value.unsureOfServer) lookAtServer(since, mustKnow = everything)
            val result = if (stopAsked) BackupRun.Result(0, 0, null, 0, BackupRun.Stop.ByHand, null) else fetch(byHand, awake, since)
            conclude(result, byHand, since)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("${e.javaClass.simpleName} ${e.message ?: ""}".trim())
            conclude(BackupRun.Result(0, 0, null, 0, null, e.message ?: e.javaClass.simpleName), byHand, since)
        } finally {
            LinkBus.setBackup("")
            awake.acquire(AFTERWARDS_MS) // then it lets go by itself
        }
        BackupSender.kick()
        if (byHand) return
        if (LinkBus.quiet.value) LinkBus.send(CameraCommand.Rest)
        after = scope.launch { letRest() }
    }

    /** A backup that has just been set up, for example on another phone, does not know yet what is on the server, and would fetch it once more. */
    private fun lookAtServer(since: LocalDate, mustKnow: Boolean) {
        show("Checking what is on the server already…")
        try {
            BackupSender.noteWhatIsThere(since)
            if (SyncPrefs.options.value.since == since) SyncPrefs.remember { it.copy(unsureOfServer = false) }
        } catch (e: IOException) {
            if (mustKnow) throw e // it might fetch for hours what is there
            log(e.message.orEmpty()) // nothing is sent twice, so not knowing only costs time. The next run looks again
        }
    }

    private suspend fun fetch(byHand: Boolean, awake: PowerManager.WakeLock, since: LocalDate): BackupRun.Result {
        queue.clean()
        show("Connecting to the camera…")
        val videos = SyncPrefs.options.value.videos
        val reason = Reasons(byHand)
        CameraWifiHub.acquire(app, CameraWifiHub.Consumer.AutoBackup, quiet = !byHand)
        try {
            var number = 0
            return BackupRun(
                Hub, queue, ledger, BackupPlan.startOf(since), videos,
                room = { queueDir.usableSpace },
                stop = reason::toStop,
                onProgress = { p ->
                    if (p.number != number) {
                        number = p.number
                        awake.acquire(AWAKE_MS)
                        LinkBus.setBackup("Getting photos: ${p.number} of ${p.total}")
                    }
                    _ui.value = State(true, "Getting ${p.name}", number = p.number, total = p.total, bytes = p.bytes, totalBytes = p.totalBytes)
                },
                log = ::log,
                picture = { file, item -> PhotoPicture.tile(app, PhotoFile(item.filename, file.length(), item.epochSeconds, file = file)) },
                newStart = SyncPrefs.memory.value.newStart,
            ).go()
        } finally {
            CameraWifiHub.release(CameraWifiHub.Consumer.AutoBackup)
        }
    }

    /** The camera's shared session. A connection that was lost comes back by itself, or ends in [CameraWifiHub.PhaseState.Failed]. */
    private object Hub : BackupRun.Session {
        override suspend fun ready() {
            val state = CameraWifiHub.state.first { it.phase != CameraWifiHub.PhaseState.Connecting }
            when (state.phase) {
                CameraWifiHub.PhaseState.Connected -> if (!_ui.value.message.startsWith("Getting")) show("Looking for new photos…")
                CameraWifiHub.PhaseState.Failed -> throw IOException(state.message.ifEmpty { "The camera cannot be reached." })
                else -> throw IOException("The connection to the camera was closed.")
            }
        }

        override suspend fun <T> run(block: (RemoteCamera) -> T): T = CameraWifiHub.run { block(Shared(it)) }
    }

    /** Photos can be looked at in CamLink while others are copied. */
    private class Shared(private val camera: RemoteCamera) : RemoteCamera by camera {
        override fun download(item: CameraMediaItem, output: OutputStream, keepGoing: () -> Boolean, onProgress: (Long, Long) -> Unit): Boolean =
            camera.download(item, output, { PhotosController.showInBetween(camera); keepGoing() }, onProgress)
    }

    /** Why a run has to stop. Asked several times a second. */
    private class Reasons(private val byHand: Boolean) {
        private val rule = StopRule(SystemClock.elapsedRealtime())
        private var asked = 0L
        private var askedCar = 0L
        private var inCar = false
        private var last: BackupRun.Stop? = null

        fun toStop(cameraBattery: Int?): BackupRun.Stop? {
            if (stopAsked) return BackupRun.Stop.ByHand
            if (byHand) return if ((cameraBattery ?: 100) <= CAMERA_EMPTY) BackupRun.Stop.CameraBattery else null
            if (shotMeanwhile || CameraWifiHub.othersThan(CameraWifiHub.Consumer.AutoBackup)) return BackupRun.Stop.CameraInUse
            val now = SystemClock.elapsedRealtime()
            if (now - asked < 1_000) return last
            asked = now
            if (now - askedCar > 10_000) {
                askedCar = now
                inCar = showsCarScreen()
            }
            // whoever has CamLink open sees what is going on, and can stop it
            val inUse = inCar || (phoneInUse() && !MainActivity.onScreen)
            last = rule.decide(now, inUse, cameraBattery, batteryPercent(), charging())
            return last
        }
    }

    private fun show(message: String) {
        _ui.value = State(fetching = true, message = message)
        LinkBus.setBackup(message)
    }

    /** [since]: the start date that the run went by. */
    private fun conclude(ended: BackupRun.Result, byHand: Boolean, since: LocalDate) {
        val result = if (stopAsked) ended.because(BackupRun.Stop.ByHand) else ended
        if (result.stop == BackupRun.Stop.CameraInUse) LinkBus.endQuiet() // it wants the phone's position now
        val otherStart = SyncPrefs.options.value.since.let { it != null && it != since }
        SyncPrefs.remember { it.after(result, byHand, shotMeanwhile, System.currentTimeMillis(), otherStart) }
        val problem = result.problem
        val fetched = if (result.fetched == 0) "" else "${photos(result.fetched)} fetched from the camera. "
        val message = when {
            problem != null -> fetched + problem
            result.stop != null -> fetched + result.stop.words
            result.fetched == 0 -> "There is nothing new on the camera."
            else -> fetched.trim()
        }
        if (result.complete) completeAt = SystemClock.elapsedRealtime()
        log(message + if (result.missing > 0) " (${result.missing} left)" else "")
        _ui.value = State(message = message, isProblem = problem != null)
        val failures = SyncPrefs.memory.value.failures
        if (problem == null) {
            BackupAlert.clear(app)
        } else if (!byHand && (failures >= BackupTrigger.TELL_AFTER || wouldAsk())) {
            BackupAlert.show(app, "New photos could not be fetched from the camera. $problem")
        }
    }

    /** A camera that was resting goes back to it when the backup lets go of it. If it does not, somebody has switched it on meanwhile. */
    private suspend fun letRest() {
        withTimeoutOrNull(BACK_TO_REST_MS) { LinkBus.status.first { !it.connected } } ?: log("the camera is still on, so it is being used")
        LinkBus.endQuiet() // also when there never was a link: the next one is the user's
    }

    fun photos(n: Int): String {
        val what = if (SyncPrefs.options.value.videos) "file" else "photo"
        return if (n == 1) "1 $what" else "$n ${what}s"
    }

    private const val CONTACT_EVERY_MS = 5 * 60_000L
    private const val LOOK_EVERY_MS = 3_000L
    private const val LONGEST_PAUSE_MS = 12 * 3_600_000L
    private const val AWAKE_MS = 15 * 60_000L

    /** For the way out of the camera's network and back to the server, until [BackupSender] keeps the phone awake itself. */
    private const val AFTERWARDS_MS = 40_000L

    /** An R6 Mark II switches itself off within half a minute after a visit to its Wi-Fi, but 66 seconds after its Wi-Fi was on for nothing. */
    private const val BACK_TO_REST_MS = 100_000L

    /** So long after a look at its cards a camera that was asleep may still be awake, without anybody using it. */
    private const val STILL_AWAKE_MS = 90_000L

    /** The camera's battery in percent at which it ends even when the user has asked for it. */
    private const val CAMERA_EMPTY = 5
}
