package com.naryzach.camlink.canon

/** What the camera says about itself while nothing is connected to it. The names are Camera Connect's. */
enum class CameraPower(val words: String) {
    AutoPowerOff("asleep"),
    On("awake"),
    SwitchedOff("switched off"),
}

/**
 * The maker's data in the camera's Bluetooth advertisement (company id 0x01A9, Canon), read the way Camera Connect's scan callback does
 * (com.canon.eos.d.onScanResult and f.j):
 *
 *   [0] 0x01   [1..2] model id, little endian (the R6 II says 0x330B)
 *   then, in the 6-byte form: [3..4] the last two bytes of the registered phone's id (zero while pairing), [5] status:
 *        bit 0 = a flag we do not use, bits 1-2 = 0 auto power off, 1 on, 2 power switch off
 *   or, in the 19-byte form: [3..18] a whole id and no status; Camera Connect treats that as on.
 */
data class CameraAdvert(val power: CameraPower, val modelId: Int) {
    companion object {
        const val COMPANY_ID = 0x01A9
        private const val TYPE_CAMERA: Byte = 1
        private const val SHORT_FORM = 6
        private const val LONG_FORM = 19

        /** Null when the bytes are not a camera's advertisement, or say a state we do not know. */
        fun parse(data: ByteArray?): CameraAdvert? {
            if (data == null || data.size < 3 || data[0] != TYPE_CAMERA) return null
            val model = (data[1].toInt() and 0xFF) or ((data[2].toInt() and 0xFF) shl 8)
            val power = when (data.size) {
                LONG_FORM -> CameraPower.On
                SHORT_FORM -> when ((data[5].toInt() shr 1) and 0x03) {
                    0 -> CameraPower.AutoPowerOff
                    1 -> CameraPower.On
                    2 -> CameraPower.SwitchedOff
                    else -> return null
                }
                else -> return null
            }
            return CameraAdvert(power, model)
        }
    }
}
