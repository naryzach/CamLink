package com.naryzach.camlink.data

import android.content.Context
import android.content.SharedPreferences
import com.naryzach.camlink.camera.CameraBrand
import com.naryzach.camlink.canon.PhoneIdentity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** A camera this phone is paired with. */
data class SavedCamera(
    /** Bluetooth address, upper case. */
    val address: String,
    val name: String,
    /** The companion-device association the system keeps for this camera. */
    val associationId: Int,
    /** The 16 random bytes that tell the camera which phone this is (hex). Never changes for a pairing. */
    val idHex: String,
    /** True once the camera has shown its "pair with this phone?" prompt and the user pressed OK (GoPro: once it has answered us). */
    val paired: Boolean,
    val brand: CameraBrand = CameraBrand.Canon,
) {
    fun identity(): PhoneIdentity = PhoneIdentity.fromId(Hex.decode(idHex))
}

data class Settings(
    /** The user's switch: connect to the camera and send location whenever possible. */
    val keepOn: Boolean = false,
    /** The camera in use: the one CamLink connects to. */
    val camera: SavedCamera? = null,
    /** Other paired cameras, waiting to be switched to. */
    val otherCameras: List<SavedCamera> = emptyList(),
    val intervalSec: Int = 10,
    /** True = GPS (accurate, more battery); false = the phone's balanced mode (Wi-Fi/cell when it can). */
    val precise: Boolean = true,
    /** A short vibration when GPS reaches the camera again after it was asleep or off. */
    val buzz: Boolean = true,
    /** Link and GPS rested on purpose (battery) until the user resumes. Survives restarts. */
    val paused: Boolean = false,
    /** Keep the camera's clock in step with the phone (applies once the clock protocol is known; see the Settings screen). */
    val autoTime: Boolean = true,
    /** The camera's own Wi-Fi network (the one its screen shows for "EOS Utility"/smartphone connection). */
    val wifiSsid: String = "",
    val wifiPass: String = "",
    /** Our pairing ID for the camera's Wi-Fi (16 bytes, hex). Made once; the camera remembers it. */
    val eosGuid: String = "",
    /** The camera's address on the network, if it cannot be found automatically. */
    val cameraIp: String = "",
    /** Reconnect the way Camera Connect does (see [com.naryzach.camlink.canon.CanonSession]); verified on EOS R6 Mark II. */
    val initPath: Boolean = true,
    /** How RAW (.CR3) photos are saved when downloaded: "jpeg" (convert to full-res JPEG), "raw" (keep CR3), or "both". */
    val downloadMode: String = "jpeg",
    /** Switch Tailscale off while the phone is in the camera's network (see [com.naryzach.camlink.link.VpnPause]). Only the user turns this on. */
    val pauseTailscale: Boolean = false,
    /** The user lets CamLink load maps from OpenStreetMap, which tells its server what they look at. */
    val mapAllowed: Boolean = false,
    /** The networks that the user has let the phone into, by the Bluetooth address of the camera. */
    val agreedWifi: Map<String, KnownWifi> = emptyMap(),
) {
    /** Every paired camera, the one in use first. */
    val allCameras: List<SavedCamera> get() = listOfNotNull(camera) + otherCameras

    /** Whether the location settings and permissions matter. Assumed so until a camera is paired. */
    val wantsLocation: Boolean get() = allCameras.isEmpty() || allCameras.any { it.brand.takesLocation }

    /** Whether what only a Canon has (its RAW files, EOS Utility) is worth showing. */
    val hasCanon: Boolean get() = allCameras.isEmpty() || allCameras.any { it.brand == CameraBrand.Canon }

    /** Makes [next] the camera in use and keeps the one it replaces. A camera is in the list only once, so pairing one again replaces its old entry. */
    fun withCamera(next: SavedCamera): Settings =
        copy(camera = next, otherCameras = (listOfNotNull(camera) + otherCameras).filterNot { it.address == next.address })

    /** Removes the camera at [address]. If it was the one in use, the next saved camera takes over. */
    fun withoutCamera(address: String): Settings {
        val rest = otherCameras.filterNot { it.address == address }
        val agreed = agreedWifi - address
        return if (camera?.address != address) copy(otherCameras = rest, agreedWifi = agreed)
        else copy(camera = rest.firstOrNull(), otherCameras = rest.drop(1), agreedWifi = agreed)
    }

    companion object {
        val INTERVALS = listOf(5, 10, 30, 60)
    }
}

/** Reads and writes the list of cameras that are not in use. The one in use keeps its own keys, which older versions of CamLink also read. */
object SavedCameras {
    fun encode(cameras: List<SavedCamera>): String = JSONArray().apply {
        for (c in cameras) {
            put(
                JSONObject()
                    .put("address", c.address).put("name", c.name).put("association", c.associationId)
                    .put("id", c.idHex).put("paired", c.paired).put("brand", c.brand.key),
            )
        }
    }.toString()

    /** Skips entries it cannot read rather than losing the whole list. */
    fun decode(text: String): List<SavedCamera> {
        val array = runCatching { JSONArray(text) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { i ->
            runCatching {
                val o = array.getJSONObject(i)
                SavedCamera(
                    address = o.getString("address"),
                    name = o.getString("name"),
                    associationId = o.getInt("association"),
                    idHex = o.getString("id"),
                    paired = o.getBoolean("paired"),
                    brand = CameraBrand.of(o.optString("brand")),
                )
            }.getOrNull()
        }
    }
}

/**
 * A camera's network, with everything that Android tells it from others by. It asks the user before it lets an app into a network, and again when one
 * of these has changed.
 */
data class KnownWifi(val ssid: String, val bssid: String, val wpa3: Boolean) {
    /** A null [bssid] is not known yet. */
    fun isThis(ssid: String, bssid: String?, wpa3: Boolean): Boolean =
        this.ssid == ssid && this.wpa3 == wpa3 && (bssid == null || this.bssid.equals(bssid, ignoreCase = true))
}

object KnownWifis {
    fun encode(networks: Map<String, KnownWifi>): String = JSONObject().apply {
        for ((camera, wifi) in networks) put(camera, JSONObject().put("ssid", wifi.ssid).put("bssid", wifi.bssid).put("wpa3", wifi.wpa3))
    }.toString()

    /** Skips entries it cannot read: Android asks once more, that is all. */
    fun decode(text: String): Map<String, KnownWifi> {
        val all = runCatching { JSONObject(text) }.getOrNull() ?: return emptyMap()
        return all.keys().asSequence().mapNotNull { camera ->
            runCatching { all.getJSONObject(camera).let { camera to KnownWifi(it.getString("ssid"), it.getString("bssid"), it.getBoolean("wpa3")) } }.getOrNull()
        }.toMap()
    }
}

object Hex {
    fun encode(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    fun decode(hex: String): ByteArray = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

/** Settings in SharedPreferences, readable from anywhere (service, receivers, UI) as a flow. Call [init] once, in Application. */
object CameraPrefs {
    private lateinit var prefs: SharedPreferences
    private val _settings = MutableStateFlow(Settings())
    val settings: StateFlow<Settings> = _settings.asStateFlow()

    val current: Settings get() = _settings.value

    fun init(context: Context) {
        prefs = context.applicationContext.getSharedPreferences("camlink", Context.MODE_PRIVATE)
        _settings.value = read()
    }

    @Synchronized
    fun update(change: (Settings) -> Settings) {
        val next = change(_settings.value)
        write(next)
        _settings.value = next
    }

    private fun read(): Settings {
        val address = prefs.getString("camera_address", null)
        val brand = CameraBrand.of(prefs.getString("camera_brand", null))
        val camera = address?.let {
            SavedCamera(
                address = it,
                name = prefs.getString("camera_name", null) ?: brand.defaultName,
                associationId = prefs.getInt("camera_association", -1),
                idHex = prefs.getString("camera_id", null) ?: return@let null,
                paired = prefs.getBoolean("camera_paired", false),
                brand = brand,
            )
        }
        return Settings(
            keepOn = prefs.getBoolean("keep_on", false),
            camera = camera,
            otherCameras = SavedCameras.decode(prefs.getString("other_cameras", "") ?: ""),
            intervalSec = prefs.getInt("interval_sec", 10).takeIf { it in Settings.INTERVALS } ?: 10,
            precise = prefs.getBoolean("precise", true),
            buzz = prefs.getBoolean("buzz", true),
            paused = prefs.getBoolean("paused", false),
            autoTime = prefs.getBoolean("auto_time", true),
            wifiSsid = prefs.getString("wifi_ssid", "") ?: "",
            wifiPass = prefs.getString("wifi_pass", "") ?: "",
            eosGuid = prefs.getString("eos_guid", "") ?: "",
            cameraIp = prefs.getString("camera_ip", "") ?: "",
            initPath = prefs.getBoolean("init_path", true),
            downloadMode = prefs.getString("download_mode", "jpeg") ?: "jpeg",
            pauseTailscale = prefs.getBoolean("pause_tailscale", false),
            mapAllowed = prefs.getBoolean("map_allowed", false),
            agreedWifi = KnownWifis.decode(prefs.getString("agreed_wifi", "") ?: ""),
        )
    }

    private fun write(s: Settings) {
        prefs.edit().apply {
            putBoolean("keep_on", s.keepOn)
            putInt("interval_sec", s.intervalSec)
            putBoolean("precise", s.precise)
            putBoolean("buzz", s.buzz)
            putBoolean("paused", s.paused)
            putBoolean("auto_time", s.autoTime)
            putString("wifi_ssid", s.wifiSsid)
            putString("wifi_pass", s.wifiPass)
            putString("eos_guid", s.eosGuid)
            putString("camera_ip", s.cameraIp)
            putBoolean("init_path", s.initPath)
            putString("download_mode", s.downloadMode)
            putBoolean("pause_tailscale", s.pauseTailscale)
            putBoolean("map_allowed", s.mapAllowed)
            putString("agreed_wifi", KnownWifis.encode(s.agreedWifi))
            remove("idle_minutes") // from the app's own sleep timer, replaced by listening to the camera
            putString("other_cameras", SavedCameras.encode(s.otherCameras))
            val camera = s.camera
            if (camera == null) {
                remove("camera_address"); remove("camera_name"); remove("camera_association"); remove("camera_id"); remove("camera_paired")
                remove("camera_brand")
            } else {
                putString("camera_address", camera.address)
                putString("camera_name", camera.name)
                putInt("camera_association", camera.associationId)
                putString("camera_id", camera.idHex)
                putBoolean("camera_paired", camera.paired)
                putString("camera_brand", camera.brand.key)
            }
        }.apply()
    }
}
