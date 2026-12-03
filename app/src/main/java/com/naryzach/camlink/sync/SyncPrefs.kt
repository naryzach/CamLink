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
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class SyncMeta(
    val lastSyncEpochSec: Long = 0L,
    val lastSyncMessage: String = "",
)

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

    private val _meta = MutableStateFlow(SyncMeta())
    val meta: StateFlow<SyncMeta> = _meta.asStateFlow()

    val current: SftpConfig get() = _config.value

    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        prefs = context.applicationContext.getSharedPreferences("camlink_sync", Context.MODE_PRIVATE)
        _config.value = readConfig()
        _meta.value = SyncMeta(
            lastSyncEpochSec = prefs.getLong("last_sync_sec", 0L),
            lastSyncMessage = prefs.getString("last_sync_msg", "") ?: "",
        )
        initialized = true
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
            putBoolean("auto_sync", config.autoSync)
            putBoolean("wifi_only", config.wifiOnly)
            putBoolean("auto_backup_shooting", config.autoBackupWhileShooting)
        }.apply()
        _config.value = config
    }

    @Synchronized
    fun update(context: Context, change: (SftpConfig) -> SftpConfig) {
        init(context)
        save(context, change(_config.value))
    }

    @Synchronized
    fun recordSyncResult(context: Context, message: String) {
        init(context)
        val now = System.currentTimeMillis() / 1000L
        prefs.edit().putLong("last_sync_sec", now).putString("last_sync_msg", message).apply()
        _meta.value = SyncMeta(now, message)
    }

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
        autoSync = prefs.getBoolean("auto_sync", false),
        wifiOnly = prefs.getBoolean("wifi_only", true),
        autoBackupWhileShooting = prefs.getBoolean("auto_backup_shooting", false),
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
