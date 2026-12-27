package com.naryzach.camlink.sync

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.KeyStore
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** What the backup does by itself. */
data class BackupOptions(
    /** New photos are fetched from the camera and sent to the server without being asked for. */
    val automatic: Boolean = false,
    /** The start date: photos from before this day are left on the card. [BackupPlan.EVERYTHING]: all of them are wanted. Null: not decided yet. */
    val since: LocalDate? = null,
    val videos: Boolean = false,
    /** Fetch only while the phone is charging. */
    val onlyWhileCharging: Boolean = false,
    /** Photos that were downloaded to this phone or edited on it are sent too. */
    val phonePhotos: Boolean = false,
    /** Send only over a network that does not cost anything. */
    val wifiOnly: Boolean = true,
)

/** Up to 0.3.0 the start date was kept as a moment: in seconds since 1970, 0 for everything, and less than 0 when it was not decided yet. */
internal fun startDateOf(sinceSec: Long, zone: ZoneId): LocalDate? = when {
    sinceSec < 0 -> null
    sinceSec == 0L -> BackupPlan.EVERYTHING
    else -> Instant.ofEpochSecond(sinceSec).atZone(zone).toLocalDate()
}

/**
 * Stores SFTP settings in SharedPreferences with secrets (password, SSH key, key passphrase)
 * encrypted under an Android Keystore AES-256-GCM key.
 */
object SyncPrefs {
    private const val KEY_ALIAS = "camlink_sftp_aes_key"
    private const val KEYSTORE = "AndroidKeyStore"
    private const val IV_LEN = 12
    private const val TAG_BITS = 128

    private lateinit var prefs: SharedPreferences
    private var initialized = false

    private val _config = MutableStateFlow(SftpConfig())
    val config: StateFlow<SftpConfig> = _config.asStateFlow()

    private val _options = MutableStateFlow(BackupOptions())
    val options: StateFlow<BackupOptions> = _options.asStateFlow()

    private val _memory = MutableStateFlow(BackupMemory())
    val memory: StateFlow<BackupMemory> = _memory.asStateFlow()

    val current: SftpConfig get() = _config.value

    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        prefs = context.applicationContext.getSharedPreferences("camlink_sync", Context.MODE_PRIVATE)
        _config.value = readConfig()
        _options.value = readOptions()
        _memory.value = readMemory()
        initialized = true
        if (prefs.contains("since_sec")) setOptions { it } // from now on as a day, before the phone travels to another time zone
    }

    @Synchronized
    fun save(context: Context, config: SftpConfig) {
        init(context)
        prefs.edit().apply {
            putString("host", config.host.trim())
            putInt("port", config.port.coerceIn(1, 65535))
            putString("username", config.username.trim())
            putString("auth_mode", config.authMode.name)
            putString("password_enc", encrypt(config.password))
            putString("key_enc", encrypt(config.privateKeyPem))
            putString("key_pass_enc", encrypt(config.keyPassphrase))
            putString("remote_dir", config.remoteDir.trim().ifEmpty { "/photos" })
            putString("host_fp", config.hostFingerprint.trim())
            putString("gallery_url", config.galleryUrl.trim())
        }.apply()
        _config.value = config
    }

    @Synchronized
    fun update(context: Context, change: (SftpConfig) -> SftpConfig) {
        init(context)
        save(context, change(_config.value))
    }

    @Synchronized
    fun setOptions(change: (BackupOptions) -> BackupOptions) {
        val next = change(_options.value)
        val edit = prefs.edit()
            .putBoolean("automatic", next.automatic).putBoolean("videos", next.videos)
            .putBoolean("only_charging", next.onlyWhileCharging).putBoolean("auto_sync", next.phonePhotos).putBoolean("wifi_only", next.wifiOnly)
            .remove("auto_backup_shooting") // replaced by "automatic"
            .remove("since_sec") // replaced by "since_day"
        if (next.since == null) edit.remove("since_day") else edit.putLong("since_day", next.since.toEpochDay())
        edit.apply()
        _options.value = next
    }

    @Synchronized
    fun remember(change: (BackupMemory) -> BackupMemory) {
        val next = change(_memory.value)
        if (next == _memory.value) return
        prefs.edit()
            .putBoolean("something_new", next.somethingNew).putInt("failures", next.failures).putInt("empty_runs", next.emptyRuns).putLong("not_before", next.notBefore)
            .putInt("left_out", next.leftOut).putLong("left_out_bytes", next.leftOutBytes).putLong("last_contact", next.lastContact).putLong("last_sync_sec", next.lastSentSec)
            .putBoolean("new_start", next.newStart).putBoolean("unsure_of_server", next.unsureOfServer)
            .apply()
        _memory.value = next
    }

    private fun readOptions() = BackupOptions(
        automatic = prefs.getBoolean("automatic", false),
        since = if (prefs.contains("since_day")) LocalDate.ofEpochDay(prefs.getLong("since_day", 0L)) else startDateOf(prefs.getLong("since_sec", -1L), ZoneId.systemDefault()),
        videos = prefs.getBoolean("videos", false),
        onlyWhileCharging = prefs.getBoolean("only_charging", false),
        phonePhotos = prefs.getBoolean("auto_sync", false),
        wifiOnly = prefs.getBoolean("wifi_only", true),
    )

    private fun readMemory() = BackupMemory(
        somethingNew = prefs.getBoolean("something_new", false),
        failures = prefs.getInt("failures", 0),
        emptyRuns = prefs.getInt("empty_runs", 0),
        notBefore = prefs.getLong("not_before", 0L),
        leftOut = prefs.getInt("left_out", 0),
        leftOutBytes = prefs.getLong("left_out_bytes", 0L),
        lastContact = prefs.getLong("last_contact", 0L),
        lastSentSec = prefs.getLong("last_sync_sec", 0L),
        newStart = prefs.getBoolean("new_start", false),
        unsureOfServer = prefs.getBoolean("unsure_of_server", false),
    )

    private fun readConfig(): SftpConfig = SftpConfig(
        host = prefs.getString("host", "") ?: "",
        port = prefs.getInt("port", 22),
        username = prefs.getString("username", "") ?: "",
        authMode = runCatching { SftpAuthMode.valueOf(prefs.getString("auth_mode", SftpAuthMode.Password.name)!!) }
            .getOrDefault(SftpAuthMode.Password),
        password = decrypt(prefs.getString("password_enc", "") ?: ""),
        privateKeyPem = decrypt(prefs.getString("key_enc", "") ?: ""),
        keyPassphrase = decrypt(prefs.getString("key_pass_enc", "") ?: ""),
        remoteDir = prefs.getString("remote_dir", "/photos") ?: "/photos",
        hostFingerprint = prefs.getString("host_fp", "") ?: "",
        galleryUrl = prefs.getString("gallery_url", "") ?: "",
    )

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secretKey())
            val iv = cipher.iv
            val sealed = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            val combined = ByteArray(iv.size + sealed.size)
            iv.copyInto(combined, 0)
            sealed.copyInto(combined, iv.size)
            Base64.encodeToString(combined, Base64.NO_WRAP)
        }.getOrDefault("")
    }

    private fun decrypt(encoded: String): String {
        if (encoded.isEmpty()) return ""
        return runCatching {
            val combined = Base64.decode(encoded, Base64.NO_WRAP)
            if (combined.size <= IV_LEN) return ""
            val iv = combined.copyOfRange(0, IV_LEN)
            val sealed = combined.copyOfRange(IV_LEN, combined.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_BITS, iv))
            String(cipher.doFinal(sealed), Charsets.UTF_8)
        }.getOrDefault("")
    }
}
