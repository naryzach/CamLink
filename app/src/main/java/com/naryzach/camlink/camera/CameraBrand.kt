package com.naryzach.camlink.camera

/** Whose camera it is. The two makers share nothing but Bluetooth and Wi-Fi, so this decides which protocol CamLink speaks. */
enum class CameraBrand(
    /** What is written to the settings. Never change these: saved cameras would be read as another make. */
    val key: String,
    val label: String,
    val defaultName: String,
    /** Whether the camera asks for the phone's position. GoPro's published Bluetooth and Wi-Fi commands have no way to give it one. */
    val takesLocation: Boolean,
) {
    Canon("canon", "Canon EOS", "Canon camera", takesLocation = true),
    GoPro("gopro", "GoPro", "GoPro", takesLocation = false),
    ;

    companion object {
        /** Cameras saved before CamLink knew more than one make have no key; they are Canons. */
        fun of(key: String?): CameraBrand = entries.firstOrNull { it.key == key } ?: Canon
    }
}
