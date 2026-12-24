package com.naryzach.camlink

import com.jcraft.jsch.JSch
import com.jcraft.jsch.KeyPair
import com.naryzach.camlink.data.Hex
import com.naryzach.camlink.sync.Ed25519
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.Base64

class Ed25519Test {
    private class Vector(val secret: String, val public: String, val message: String, val signature: String)

    /** From RFC 8032, 7.1. */
    private val vectors = listOf(
        Vector(
            "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60", "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a", "",
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
        ),
        Vector(
            "4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb", "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c", "72",
            "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00",
        ),
        Vector(
            "c5aa8df43f9f837bedb7442f31dcb7b166d38535076f094b85ce3a2e0b4458f7", "fc51cd8e6218a1a38da47ed00230f0580816ed13ba3303ac5deb911548908025", "af82",
            "6291d657deec24024827e69c3abe01a30ce548a284743a445e3680d7db5ac3ac18ff9b538d16f290ae67f760984dc6594a7c15e9716ed28dc027beceea1ec40a",
        ),
    )

    private fun bytes(hex: String) = if (hex.isEmpty()) ByteArray(0) else Hex.decode(hex)

    private fun string(vararg parts: ByteArray): ByteArray = ByteArrayOutputStream().also { out -> DataOutputStream(out).run { parts.forEach { writeInt(it.size); write(it) } } }.toByteArray()

    @Test
    fun `signs like the standard says`() {
        for (v in vectors) {
            val key = Ed25519().apply { init(); setPrvKey(bytes(v.secret)); update(bytes(v.message)) }
            assertEquals(v.signature, Hex.encode(key.sign()))
        }
    }

    @Test
    fun `tells a right signature from a wrong one`() {
        fun check(v: Vector, message: ByteArray, signature: ByteArray) = Ed25519().run { init(); setPubKey(bytes(v.public)); update(message); verify(signature) }
        for (v in vectors) {
            assertTrue(check(v, bytes(v.message), bytes(v.signature)))
            assertTrue("the way a server sends it", check(v, bytes(v.message), string("ssh-ed25519".toByteArray(), bytes(v.signature))))
            assertFalse("another message", check(v, bytes(v.message) + 1, bytes(v.signature)))
            assertFalse("another signature", check(v, bytes(v.message), bytes(v.signature).also { it[3] = (it[3] + 1).toByte() }))
        }
        assertFalse("another key", check(vectors[0], bytes(vectors[1].message), bytes(vectors[1].signature)))
    }

    /** The SSH library reads a key file from ssh-keygen, and has this class sign with it. */
    @Test
    fun `signs a login with a key file from ssh-keygen`() {
        val v = vectors[1]
        val public = string("ssh-ed25519".toByteArray(), bytes(v.public))
        val check = byteArrayOf(1, 2, 3, 4)
        val inner = check + check + public + string(bytes(v.secret) + bytes(v.public), "camlink".toByteArray()) // the file has the public half in it as well
        val padded = inner + ByteArray((8 - inner.size % 8) % 8) { (it + 1).toByte() }
        val file = "openssh-key-v1\u0000".toByteArray() + string("none".toByteArray(), "none".toByteArray(), ByteArray(0)) + byteArrayOf(0, 0, 0, 1) + string(public, padded)
        val title = "OPENSSH PRIVATE KEY" // in one piece, the lines below would look like a real key to a search for leaked ones
        val text = "-----BEGIN $title-----\n" + Base64.getMimeEncoder(70, "\n".toByteArray()).encodeToString(file) + "\n-----END $title-----\n"

        Ed25519.install()
        assertEquals(Ed25519::class.java.name, JSch.getConfig("ssh-ed25519"))
        val key = KeyPair.load(JSch(), text.toByteArray(), null)
        assertEquals(KeyPair.ED25519, key.keyType)
        assertArrayEquals(public, key.publicKeyBlob)
        assertArrayEquals(string("ssh-ed25519".toByteArray(), bytes(v.signature)), key.getSignature(bytes(v.message), "ssh-ed25519"))
    }
}
