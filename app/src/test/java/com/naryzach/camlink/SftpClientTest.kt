package com.naryzach.camlink

import com.naryzach.camlink.sync.SftpAuthMode
import com.naryzach.camlink.sync.SftpClient
import com.naryzach.camlink.sync.SftpConfig
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files

class SftpClientTest {
    private lateinit var rootDir: File
    private lateinit var sshd: SshServer

    @Before
    fun setUp() {
        rootDir = Files.createTempDirectory("camlink_sftp_test").toFile()
        val hostKeyFile = File(rootDir, "hostkey.ser").toPath()
        sshd = SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            keyPairProvider = SimpleGeneratorHostKeyProvider(hostKeyFile)
            setPasswordAuthenticator { u, p, _ -> u == "ryan" && p == "secret123" }
            subsystemFactories = listOf(SftpSubsystemFactory())
            fileSystemFactory = VirtualFileSystemFactory(rootDir.toPath())
        }
        sshd.start()
    }

    @After
    fun tearDown() {
        runCatching { sshd.stop(true) }
        rootDir.deleteRecursively()
    }

    private fun baseConfig(remoteDir: String = "/photos/r6ii", hostFp: String = "") = SftpConfig(
        host = "127.0.0.1",
        port = sshd.port,
        username = "ryan",
        authMode = SftpAuthMode.Password,
        password = "secret123",
        remoteDir = remoteDir,
        hostFingerprint = hostFp,
    )

    @Test
    fun `testConnection creates nested directory and returns SHA-256 fingerprint`() {
        val res = SftpClient.testConnection(baseConfig())
        assertTrue("expected Ok, got $res", res is SftpClient.TestResult.Ok)
        val ok = res as SftpClient.TestResult.Ok
        assertTrue(ok.fingerprint.startsWith("SHA256:"))
        assertEquals("/photos/r6ii", ok.remoteDir)
        assertEquals(0, ok.fileCount)
        assertTrue(File(rootDir, "photos/r6ii").isDirectory)
    }

    @Test
    fun `uploadStream transfers bytes atomically and leaves no part file`() {
        val payload = ByteArray(128_000) { (it * 31).toByte() }
        var lastProgress = 0L
        val res = SftpClient.uploadStream(
            baseConfig(),
            "L59A4259.JPG",
            ByteArrayInputStream(payload),
            payload.size.toLong(),
            onProgress = { done, _ -> lastProgress = done },
        )
        assertTrue("expected Ok, got $res", res is SftpClient.UploadResult.Ok)
        val ok = res as SftpClient.UploadResult.Ok
        assertEquals("/photos/r6ii/L59A4259.JPG", ok.remotePath)
        assertEquals(payload.size.toLong(), lastProgress)

        val uploaded = File(rootDir, "photos/r6ii/L59A4259.JPG")
        assertTrue(uploaded.isFile)
        assertArrayEquals(payload, uploaded.readBytes())
        assertTrue("no leftover .part file", !File(rootDir, "photos/r6ii/.L59A4259.JPG.part").exists())
    }

    @Test
    fun `rejects mismatched pinned SSH host key fingerprint`() {
        val bad = baseConfig(hostFp = "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")
        val res = SftpClient.testConnection(bad)
        assertTrue("expected Failed on host key mismatch, got $res", res is SftpClient.TestResult.Failed)
        assertTrue((res as SftpClient.TestResult.Failed).reason.contains("host key changed", ignoreCase = true))
    }

    @Test
    fun `rejects wrong password cleanly`() {
        val bad = baseConfig().copy(password = "wrong")
        val res = SftpClient.testConnection(bad)
        assertTrue(res is SftpClient.TestResult.Failed)
        assertTrue((res as SftpClient.TestResult.Failed).reason.contains("Authentication failed", ignoreCase = true))
    }

    @Test
    fun `listFiles skips hidden files, part files, and subdirs and sorts newest first`() {
        val dir = File(rootDir, "photos/r6ii").apply { mkdirs() }
        val older = File(dir, "IMG_0001.CR3").apply { writeBytes(ByteArray(2048) { 1 }); setLastModified(1_700_000_000_000L) }
        val newer = File(dir, "IMG_0002.JPG").apply { writeBytes(ByteArray(1024) { 2 }); setLastModified(1_700_010_000_000L) }
        File(dir, ".hidden.jpg").writeBytes(ByteArray(100))
        File(dir, "IMG_0003.CR3.part").writeBytes(ByteArray(100))
        File(dir, "subdir").mkdirs()

        val res = SftpClient.listFiles(baseConfig())
        assertTrue("expected Ok, got $res", res is SftpClient.ListResult.Ok)
        val files = (res as SftpClient.ListResult.Ok).files
        assertEquals(listOf(newer.name, older.name), files.map { it.filename })
        assertEquals("JPG", files[0].formatBadge)
        assertEquals("RAW", files[1].formatBadge)
        assertEquals(2048L, files[1].sizeBytes)
    }

    @Test
    fun `downloadFile fetches exact bytes and reports progress`() {
        val payload = ByteArray(96_000) { (it * 17 + 3).toByte() }
        val upload = SftpClient.uploadStream(baseConfig(), "TEST_RAW.CR3", ByteArrayInputStream(payload), payload.size.toLong())
        assertTrue(upload is SftpClient.UploadResult.Ok)
        val remotePath = (upload as SftpClient.UploadResult.Ok).remotePath

        val dest = File(rootDir, "local_dl/TEST_RAW.CR3")
        var maxDone = 0L
        val dl = SftpClient.downloadFile(baseConfig(), remotePath, dest) { done, _ -> if (done > maxDone) maxDone = done }
        assertTrue("expected Ok, got $dl", dl is SftpClient.DownloadResult.Ok)
        assertArrayEquals(payload, dest.readBytes())
        assertEquals(payload.size.toLong(), maxDone)
    }
}
