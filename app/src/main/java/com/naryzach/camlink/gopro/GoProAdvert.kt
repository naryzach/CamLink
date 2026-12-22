package com.naryzach.camlink.gopro

import com.naryzach.camlink.canon.CameraPower

/**
 * The maker's data in a GoPro's Bluetooth advertisement, after the company id:
 *
 *   [0] layout version (2 or 3)   [1] camera status: bit 0 = awake, bit 1 = Wi-Fi on, bit 2 = in pairing mode   [2] model id   ...
 *
 * The camera advertises while it is on and for the first 8 hours of sleep; after that, or with its battery out, there is nothing to hear.
 */
data class GoProAdvert(val power: CameraPower, val pairing: Boolean, val modelId: Int) {
    companion object {
        /** GoPro's documents print the id as F202, the order its bytes are sent in; Android reads them the other way round. Accept both. */
        val COMPANY_IDS = listOf(0x02F2, 0xF202)

        /** Null for a layout we do not know: guessing "awake" would make CamLink connect to a sleeping camera, which wakes it. */
        fun parse(data: ByteArray?): GoProAdvert? {
            if (data == null || data.size < 3 || data[0].toInt() !in 2..3) return null
            val status = data[1].toInt()
            return GoProAdvert(
                power = if (status and 0x01 != 0) CameraPower.On else CameraPower.AutoPowerOff,
                pairing = status and 0x04 != 0,
                modelId = data[2].toInt() and 0xFF,
            )
        }
    }
}
