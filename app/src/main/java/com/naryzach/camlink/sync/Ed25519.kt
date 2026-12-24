package com.naryzach.camlink.sync

import com.jcraft.jsch.JSch
import com.jcraft.jsch.SignatureEdDSA
import java.security.KeyFactory
import java.security.Signature
import java.security.SignatureException
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

/**
 * Ed25519, the kind of key that ssh-keygen makes, for the SSH library. The library has this too, but in a part that only a computer's Java loads and that
 * does not get into an Android app; without it a server turns down a perfectly good key. This one lets the phone's own cryptography do it. The library
 * makes these objects itself, from the name of the class.
 */
class Ed25519 : SignatureEdDSA {
    private val signature = Signature.getInstance(JAVA_NAME)
    private val keys = KeyFactory.getInstance(JAVA_NAME)

    override fun init() = Unit

    override fun setPubKey(key: ByteArray) = signature.initVerify(keys.generatePublic(X509EncodedKeySpec(PUBLIC_KEY + key)))

    override fun setPrvKey(key: ByteArray) = signature.initSign(keys.generatePrivate(PKCS8EncodedKeySpec(PRIVATE_KEY + key.copyOf(KEY_BYTES))))

    override fun update(data: ByteArray) = signature.update(data)

    override fun sign(): ByteArray = signature.sign()

    /** The library hands over a server's signature the way it has arrived, with the name of the method in front. */
    override fun verify(sig: ByteArray): Boolean = try {
        signature.verify(if (sig.size > SIGNATURE_BYTES) sig.copyOfRange(sig.size - SIGNATURE_BYTES, sig.size) else sig)
    } catch (e: SignatureException) {
        false // not even something that could be a signature
    }

    companion object {
        const val SSH_NAME = "ssh-ed25519"
        private const val JAVA_NAME = "Ed25519"
        private const val KEY_BYTES = 32
        private const val SIGNATURE_BYTES = 64

        /** What comes before the key itself in the two formats that Java reads (RFC 8410). */
        private val PUBLIC_KEY = byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00)
        private val PRIVATE_KEY = byteArrayOf(0x30, 0x2e, 0x02, 0x01, 0x00, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x04, 0x22, 0x04, 0x20)

        /** Whether this phone can do it. Not every older one can. */
        val available: Boolean by lazy { runCatching { Ed25519() }.isSuccess }

        /** Has the SSH library use this from now on. */
        fun install() {
            if (available) JSch.setConfig(SSH_NAME, Ed25519::class.java.name)
        }
    }
}
