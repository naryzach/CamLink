package com.naryzach.camlink.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.PowerManager
import android.os.SystemClock
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.SftpException
import com.naryzach.camlink.data.PhotoStore
import com.naryzach.camlink.data.SavedPhoto
import com.naryzach.camlink.eos.CameraWifiHub
import com.naryzach.camlink.eos.EosConnector
import com.naryzach.camlink.link.LinkBus
import com.naryzach.camlink.link.VpnPause
import com.naryzach.camlink.map.PhotoPlaces
import com.naryzach.camlink.raw.ChannelSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.FileNotFoundException
import java.io.IOException
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Takes the photos that are waiting on the phone to the user's server: right after they have been fetched, else as soon as there is a network they may
 * go over. Android's job scheduler is the safety net for when the app is not running.
 */
object BackupSender {
    data class State(
        val sending: Boolean = false,
        /** What it is doing, or what came of the last time. */
        val message: String = "",
        val isProblem: Boolean = false,
        val number: Int = 0,
        val total: Int = 0,
        val bytes: Long = 0,
        val totalBytes: Long = 0,
    )

    /** How trying out the server went. */
    data class Trial(val running: Boolean = false, val message: String = "", val isProblem: Boolean = false)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var app: Context
    private val _ui = MutableStateFlow(State())
    val ui: StateFlow<State> = _ui.asStateFlow()

    private val _trial = MutableStateFlow(Trial())
    val trial: StateFlow<Trial> = _trial.asStateFlow()

    private val _waiting = MutableStateFlow(0)

    /** How many files are on the phone that should be on the server. */
    val waiting: StateFlow<Int> = _waiting.asStateFlow()

    /** Asks for another try. true = because the user has tapped the button. */
    private val asked = Channel<Boolean>(Channel.CONFLATED)
    private val oneAtATime = Mutex()
    private var again: Job? = null
    private var failures = 0

    /** The server has turned these settings down. Asking again and again could get the phone locked out. */
    private var refused: SftpConfig? = null

    /** Photos in the phone's gallery that turned out to have been deleted there. */
    private val gone: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun init(context: Context) {
        app = context.applicationContext
        scope.launch { for (byHand in asked) attempt(byHand) }
        scope.launch { combine(PhotoStore.items, SyncPrefs.options.map { it.phonePhotos }.distinctUntilChanged()) { _, _ -> }.collect { count() } }
        // the phone has left the camera's network
        scope.launch { CameraWifiHub.state.map { CameraWifiHub.busy }.distinctUntilChanged().filter { !it }.collect { kick() } }
        val manager = app.getSystemService(ConnectivityManager::class.java)
        manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            private var last: Pair<Network, Boolean>? = null

            // comes with every change of the signal, too
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                val now = network to capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                if (now != last) kick()
                last = now
            }
        })
        // with a VPN on, another Wi-Fi network does not change what the app sees as its network
        manager.registerNetworkCallback(
            NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = kick()
            },
        )
    }

    private fun log(line: String) = LinkBus.log("backup: $line")

    /** Something may be waiting, or the way to the server may be free: sends if that is so. */
    fun kick() {
        asked.trySend(false)
    }

    /** Sends now, over mobile data too. */
    fun sendNow() {
        asked.trySend(true)
    }

    fun count() {
        _waiting.value = BackupController.queue.items().size + phonePhotos().size
    }

    private fun phonePhotos(): List<SavedPhoto> =
        if (!SyncPrefs.options.value.phonePhotos) emptyList() else PhotoStore.items.value.filter { !it.isBackedUp && it.isOnPhone && it.id !in gone }

    /** Why nothing can be sent at the moment, or null. */
    private fun notNow(byHand: Boolean): String? {
        if (CameraWifiHub.busy) return "The photos are sent when the phone has left the camera's Wi-Fi."
        val manager = app.getSystemService(ConnectivityManager::class.java)
        val network = manager.activeNetwork?.let(manager::getNetworkCapabilities) ?: return "The photos are sent when the phone is connected to a network."
        val free = network.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        return if (free || byHand || !SyncPrefs.options.value.wifiOnly) null else "The photos are sent when the phone is in a Wi-Fi network."
    }

    private suspend fun attempt(byHand: Boolean) {
        count()
        if (_waiting.value == 0) {
            failures = 0
            return
        }
        if (!SyncPrefs.current.isConfigured) {
            if (byHand) _ui.value = State(message = "Set up your server first.", isProblem = true)
            return
        }
        if (byHand) refused = null else if (refused == SyncPrefs.current) return
        comeBack()
        val obstacle = notNow(byHand)
        if (obstacle != null) {
            _ui.value = State(message = obstacle)
            schedule()
            return
        }
        send(byHand)
    }

    /** Right after a visit to the camera it takes a moment until the phone can reach anything else. */
    private suspend fun comeBack() {
        if (CameraWifiHub.busy) return
        val manager = app.getSystemService(ConnectivityManager::class.java)
        withTimeoutOrNull(COME_BACK_MS) { while (manager.boundNetworkForProcess != null) delay(200) }
        VpnPause.awaitBack(app)
    }

    /** Sends everything that is waiting. False when something is left that can go later. */
    private suspend fun send(byHand: Boolean, stopped: () -> Boolean = { false }): Boolean = oneAtATime.withLock {
        again?.cancel()
        val awake = app.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "camlink:send").apply { setReferenceCounted(false) }
        awake.acquire(AWAKE_MS)
        _ui.value = State(sending = true, message = "Connecting to ${SyncPrefs.current.host}…")
        var checked = 0L
        var obstacle: String? = null
        fun keepGoing(): Boolean {
            if (stopped() || CameraWifiHub.busy) return false
            val now = SystemClock.elapsedRealtime()
            if (now - checked > 1_000) {
                checked = now
                obstacle = notNow(byHand)
            }
            return obstacle == null
        }
        try {
            val config = SyncPrefs.current
            val result = SftpSession.open(config).use { session ->
                trust(session.fingerprint)
                var number = 0
                SendRun(
                    session, config.folder, BackupController.ledger, ::keepGoing,
                    onProgress = { p ->
                        if (p.number != number) {
                            number = p.number
                            awake.acquire(AWAKE_MS)
                            count()
                            LinkBus.setBackup("Sending photos: ${p.number} of ${p.total}")
                        }
                        _ui.value = State(true, message = "Sending ${p.name}", number = p.number, total = p.total, bytes = p.bytes, totalBytes = p.totalBytes)
                    },
                    log = ::log,
                ).go(SendRun.jobsOf(BackupController.queue, ::keep) + phoneJobs())
            }
            if (result.sent > 0) SyncPrefs.remember { it.copy(lastSentSec = System.currentTimeMillis() / 1000) }
            result.problem?.let { throw it }
            failures = 0
            count()
            _ui.value = State(message = if (result.sent > 0) "${BackupController.photos(result.sent)} sent to ${config.host}." else "")
            BackupAlert.clear(app)
            if (result.sent > 0) NasBrowserController.outdated()
            if (_waiting.value == 0) WorkManager.getInstance(app).cancelUniqueWork(WORK_NAME)
            else if (result.sent > 0) kick() // added meanwhile
            true
        } catch (e: UploadStopped) {
            _ui.value = State(message = notNow(byHand) ?: "")
            schedule()
            false
        } catch (e: Exception) {
            failed(e)
            false
        } finally {
            count()
            if (!BackupController.ui.value.fetching) LinkBus.setBackup("")
            awake.release()
        }
    }

    private fun failed(e: Exception) {
        val why = SftpClient.explain(e) + hint(SyncPrefs.current)
        log("sending failed: $why")
        _ui.value = State(message = why, isProblem = true)
        if (!SftpClient.mayPass(e)) {
            refused = SyncPrefs.current
            BackupAlert.show(app, why)
            return
        }
        val oldest = BackupController.queue.items().minOfOrNull { it.file.lastModified() } ?: Long.MAX_VALUE
        if (System.currentTimeMillis() - oldest > TELL_AFTER_MS) BackupAlert.show(app, "${BackupController.photos(_waiting.value)} are waiting on the phone. $why")
        schedule()
        val pause = AGAIN_MS[failures.coerceIn(AGAIN_MS.indices)]
        failures++
        again = scope.launch {
            delay(pause)
            kick()
        }
    }

    private fun trust(fingerprint: String) {
        if (SyncPrefs.current.hostFingerprint.isEmpty()) SyncPrefs.update(app) { it.copy(hostFingerprint = fingerprint) }
    }

    /** What the message of a failed connection cannot know. */
    private fun hint(config: SftpConfig): String =
        if (!VpnPause.isTailnet(config.host) || VpnPause.covered(app)) ""
        else " Its address only works inside of Tailscale, and CamLink is not connected through it: switch Tailscale on, and do not leave CamLink out of it in Tailscale's settings."

    /** Photos in the phone's gallery. They stay there. */
    /** The NAS page shows these without fetching the photo again. */
    private fun keep(path: String, item: BackupQueue.Item) {
        PhotoPlaces.look(item.shot.name, item.shot.sizeBytes) { ChannelSource(item.file) }
        if (item.thumb.isFile) NasBrowserController.keepThumb(app, path, item.thumb)
    }

    private fun phoneJobs(): List<SendRun.Job> = phonePhotos().map { photo ->
        SendRun.Job(
            Shot(photo.filename, photo.sizeBytes, photo.takenEpochSec),
            open = {
                try {
                    app.contentResolver.openInputStream(Uri.parse(photo.contentUri)) ?: throw FileNotFoundException(photo.filename)
                } catch (e: Exception) {
                    gone += photo.id
                    throw FileNotFoundException(photo.filename)
                }
            },
            sent = { path -> PhotoStore.markBackedUp(photo.id, path) },
        )
    }

    // --- setting up

    /** Tries the server that has been set up. */
    fun test() {
        if (_trial.value.running) return
        val config = SyncPrefs.current
        _trial.value = Trial(running = true, message = "Connecting to ${config.host}…")
        scope.launch {
            _trial.value = try {
                val tested = SftpClient.test(config, factory())
                trust(tested.fingerprint)
                refused = null
                val room = tested.freeBytes?.let { ", ${size(it)} free" }.orEmpty()
                log("the server works: ${tested.folder}$room")
                NasBrowserController.refresh(app)
                kick()
                Trial(message = "The server works. Photos go to ${tested.folder}$room.")
            } catch (e: Exception) {
                val why = SftpClient.explain(e) + hint(config)
                log("the server does not work: $why")
                Trial(message = why, isProblem = true)
            }
        }
    }

    /** The settings have changed, so what was said about the server before means nothing anymore. */
    fun forgetTrial() {
        _trial.value = Trial()
    }

    /** While the app is bound to the camera's network, the server is only reachable over another one. */
    fun factory(): javax.net.SocketFactory? = if (CameraWifiHub.busy) EosConnector.findInternetSocketFactory(app) else null

    /** Notes which photos from [since] on are on the server already, so that they are not fetched from the camera once more. */
    fun noteWhatIsThere(since: LocalDate) {
        val config = SyncPrefs.current
        try {
            SftpSession.open(config, factory()).use { session ->
                trust(session.fingerprint)
                val walk = NasWalk(config.folder) { BackupPlan.isBefore(it, since) }
                val fromSec = BackupPlan.startOf(since.minusDays(2))
                var files = 0
                while (!walk.finished) {
                    val found = walk.next(session, atLeast = 500).filter { it.mtimeEpochSec <= 0 || it.mtimeEpochSec >= fromSec }
                    files += found.size
                    val news = found.map { BackupLedger.Entry(Shot(it.filename, it.sizeBytes, it.mtimeEpochSec), it.remotePath, System.currentTimeMillis() / 1000) }
                        .filter { BackupController.ledger.find(it.shot)?.uploaded != true }
                    BackupController.ledger.add(news)
                }
                log("$files files on the server already")
            }
        } catch (e: Exception) {
            // the folder is made when the first photo is sent
            if (e is SftpException && e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) return log("nothing on the server yet")
            throw IOException("CamLink could not look what is on the server already. ${SftpClient.explain(e)}${hint(config)}", e)
        }
    }

    fun size(bytes: Long): String = when {
        bytes >= 1_000_000_000_000 -> "%.1f TB".format(bytes / 1e12)
        bytes >= 1_000_000_000 -> "${bytes / 1_000_000_000} GB"
        else -> "${bytes / 1_000_000} MB"
    }

    // --- when the app is not running

    private fun schedule() {
        val network = if (SyncPrefs.options.value.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
        val request = OneTimeWorkRequestBuilder<PhotoSyncWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(network).build())
            .setInitialDelay(5, TimeUnit.MINUTES)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(app).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)
    }

    /** True when there is nothing left to be done. */
    internal suspend fun fromWorker(stopped: () -> Boolean): Boolean {
        count()
        if (_waiting.value == 0 || !SyncPrefs.current.isConfigured || refused == SyncPrefs.current) return true
        return notNow(byHand = false) == null && send(byHand = false, stopped)
    }

    private const val WORK_NAME = "camlink_photo_sync"
    private const val AWAKE_MS = 15 * 60_000L
    private const val COME_BACK_MS = 10_000L

    /** A photo that has been waiting on the phone for this long is worth a word to the user. */
    private const val TELL_AFTER_MS = 2 * 24 * 3_600_000L
    private val AGAIN_MS = longArrayOf(20_000, 60_000, 5 * 60_000, 15 * 60_000, 60 * 60_000)
}

class PhotoSyncWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result = if (BackupSender.fromWorker { isStopped }) Result.success() else Result.retry()
}
