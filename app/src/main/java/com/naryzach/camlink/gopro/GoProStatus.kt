package com.naryzach.camlink.gopro

/** What the camera last said about itself. The same status ids come over Bluetooth and over Wi-Fi. */
data class GoProStatus(val values: Map<Int, Long> = emptyMap()) {
    private fun flag(id: Int): Boolean = values[id] == 1L

    /** Recording a video, or in the middle of a burst or time lapse. */
    val encoding: Boolean get() = flag(ENCODING)
    val busy: Boolean get() = flag(BUSY)
    val overheating: Boolean get() = flag(OVERHEATING)
    val wifiOn: Boolean get() = flag(WIFI_ON)
    val batteryPercent: Int? get() = values[BATTERY]?.toInt()?.takeIf { it in 0..100 }
    val recordedSeconds: Int get() = values[RECORDED_SECONDS]?.toInt() ?: 0
    val photosLeft: Int? get() = values[PHOTOS_LEFT]?.toInt()
    val videoSecondsLeft: Int? get() = values[VIDEO_SECONDS_LEFT]?.toInt()
    val photoCount: Long get() = values[PHOTO_COUNT] ?: 0L
    val videoCount: Long get() = values[VIDEO_COUNT] ?: 0L
    val zoomPercent: Int get() = values[ZOOM]?.toInt()?.coerceIn(0, 100) ?: 0
    val zoomAvailable: Boolean get() = flag(ZOOM_AVAILABLE)
    val mode: GoProMode? get() = GoProMode.entries.firstOrNull { it.presetGroup.toLong() == values[PRESET_GROUP] }

    /** The card's own state: 0 is fine. Null when the camera has not said. */
    val card: Int? get() = values[CARD]?.toInt()
    val cardMissing: Boolean get() = card == CARD_REMOVED

    /** What stands in the way of shooting, in words, or null. */
    val problem: String?
        get() = when {
            overheating -> "The camera is too hot"
            card == CARD_FULL -> "The memory card is full"
            card == CARD_REMOVED -> "There is no memory card in the camera"
            card == CARD_FORMAT_ERROR -> "The memory card needs formatting"
            else -> null
        }

    operator fun plus(news: Map<Int, Long>): GoProStatus = GoProStatus(values + news)

    companion object {
        const val OVERHEATING = 6
        const val BUSY = 8
        const val ENCODING = 10
        const val RECORDED_SECONDS = 13
        const val CARD = 33
        const val PHOTOS_LEFT = 34
        const val VIDEO_SECONDS_LEFT = 35
        const val PHOTO_COUNT = 38
        const val VIDEO_COUNT = 39
        const val CARD_FREE_KB = 54
        const val WIFI_ON = 69
        const val BATTERY = 70
        const val ZOOM = 75
        const val ZOOM_AVAILABLE = 77
        const val PRESET_GROUP = 96
        const val CARD_SIZE_KB = 117

        const val CARD_FULL = 1
        const val CARD_REMOVED = 2
        const val CARD_FORMAT_ERROR = 3

        /** The ones worth hearing about over Bluetooth: enough for the shutter, the Wi-Fi hand-off and the battery. */
        val WATCHED = listOf(OVERHEATING, BUSY, ENCODING, CARD, WIFI_ON, BATTERY, PRESET_GROUP)
    }
}

/** The camera's three groups of presets. */
enum class GoProMode(val label: String, val presetGroup: Int) {
    Video("Video", 1000),
    Photo("Photo", 1001),
    TimeLapse("Time lapse", 1002),
}
