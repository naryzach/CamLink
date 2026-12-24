package com.naryzach.camlink.sync

import com.naryzach.camlink.canon.CameraPower

/**
 * Decides when the backup fetches new photos by itself: when the camera has been put away, and so has the phone. Fetching takes the camera out of its
 * sleep and the phone off its Wi-Fi, so it must not happen while somebody is using either.
 */
object BackupTrigger {
    /** Everything the decision depends on. Times are in milliseconds and come from the same clock. */
    data class Moment(
        val now: Long,
        /** Pictures may have been taken since the last complete look at the cards. */
        val somethingNew: Boolean,
        /** What the camera last said about itself while nothing was connected to it, since when it has said so, and when it was last heard. */
        val camera: CameraPower?,
        val cameraSince: Long,
        val cameraHeard: Long,
        /** How strong its Bluetooth signal is, in dBm. */
        val cameraSignal: Int,
        /** Something is connected to the camera at the moment. */
        val linked: Boolean,
        /** A GoPro that was switched off with its button says it is asleep. */
        val sleepsWhenOff: Boolean,
        /** The phone is unlocked with its screen on, or in a call. */
        val phoneInUse: Boolean,
        val charging: Boolean,
        val batteryPercent: Int,
        val onlyWhileCharging: Boolean,
        /** Not before this, after something went wrong. */
        val notBefore: Long,
        /** Whether the phone's storage has room for more. */
        val room: Boolean,
        /** Tailscale keeps the app out of the camera's network, and the user has not allowed it to be paused. */
        val vpnInTheWay: Boolean = false,
        /** Android would ask the user before it joins the camera's network, as it does the first time. */
        val wouldAsk: Boolean = false,
    )

    /** What it is waiting for, in the words of the screen. */
    enum class Wait(val words: String) {
        NothingNew("There are no new photos on the camera."),
        Vpn("While Tailscale is on, CamLink cannot get into the camera's Wi-Fi. Switch on \"Pause Tailscale for the camera\" on the Sync page."),
        FirstTime("Tap \"Get new photos now\" once, with the camera nearby, and agree when Android asks to connect to it. From then on CamLink gets new photos by itself."),
        CameraOn("New photos are fetched once the camera is switched off or has been asleep for a while."),
        CameraAway("New photos are fetched when the camera is near the phone again."),
        PhoneInUse("New photos are fetched when you put the phone away."),
        Charger("New photos are fetched when the phone is charging."),
        Battery("The phone's battery is low. New photos are fetched when it has been charged."),
        Storage("The phone's storage is full. New photos are fetched when the ones waiting have been sent."),
        Retry("The last try did not work. CamLink tries again by itself."),
    }

    /** Null means: go ahead. */
    fun decide(m: Moment): Wait? = when {
        !m.somethingNew -> Wait.NothingNew
        m.vpnInTheWay -> Wait.Vpn
        m.wouldAsk -> Wait.FirstTime
        m.linked || m.camera == CameraPower.On -> Wait.CameraOn
        m.camera == null || m.now - m.cameraHeard > HEARD_MS || m.cameraSignal < NEAR_DBM -> Wait.CameraAway
        m.now - m.cameraSince < restNeeded(m) -> Wait.CameraOn
        !m.room -> Wait.Storage
        m.now < m.notBefore -> Wait.Retry
        m.onlyWhileCharging && !m.charging -> Wait.Charger
        !m.charging && m.batteryPercent < MIN_BATTERY -> Wait.Battery
        m.phoneInUse -> Wait.PhoneInUse
        else -> null
    }

    private fun restNeeded(m: Moment): Long = if (m.camera == CameraPower.SwitchedOff || m.sleepsWhenOff) OFF_MS else ASLEEP_MS

    /** How long to leave the camera alone after the given number of failures in a row. Every try wakes it, and that costs its battery. */
    fun pauseAfter(failures: Int): Long = PAUSES_MIN[(failures - 1).coerceIn(PAUSES_MIN.indices)] * 60_000L

    /**
     * Whether the camera may have been used without the phone noticing, after it was out of its reach for [goneMs]: the phone was somewhere else, or its
     * Bluetooth was off. When looking has turned out to be useless [emptyRuns] times in a row, it takes a longer absence the next time.
     */
    fun mayHaveBeenUsed(goneMs: Long, emptyRuns: Int): Boolean = goneMs >= minOf(GONE_MS shl emptyRuns.coerceIn(0, 6), 24 * 3_600_000L)

    /** After this many failures in a row the user should hear about it. */
    const val TELL_AFTER = 4

    /** Switched off: a moment, in case it is only switched off between two shots. */
    const val OFF_MS = 60_000L

    /** A camera that went to sleep by itself is often still in use, just not this minute. */
    const val ASLEEP_MS = 10 * 60_000L

    /** The camera says something every few seconds; after this long without, it is out of reach. */
    const val HEARD_MS = 45_000L

    /**
     * Bluetooth reaches farther than the camera's Wi-Fi: where a OnePlus 12 heard an R6 Mark II at -98 dBm, it hardly got into its network (-86 to -91).
     * Closer than this, the Wi-Fi is good enough for getting in at once, and for copying many photos.
     */
    const val NEAR_DBM = -88
    const val MIN_BATTERY = 20
    private const val GONE_MS = 30 * 60_000L
    private val PAUSES_MIN = listOf(2, 10, 30, 60, 180, 720)
}
