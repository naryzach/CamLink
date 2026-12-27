package com.naryzach.camlink

import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.KeyPair
import com.naryzach.camlink.sync.BackupLedger
import com.naryzach.camlink.sync.BackupQueue
import com.naryzach.camlink.sync.HostKeyChanged
import com.naryzach.camlink.sync.KeyUnusable
import com.naryzach.camlink.sync.LoginRefused
import com.naryzach.camlink.sync.NasWalk
import com.naryzach.camlink.sync.SendRun
import com.naryzach.camlink.sync.SftpAuthMode
import com.naryzach.camlink.sync.SftpClient
import com.naryzach.camlink.sync.SftpConfig
import com.naryzach.camlink.sync.SftpSession
import com.naryzach.camlink.sync.Shot
import com.naryzach.camlink.sync.UploadStopped
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.UserAuthPasswordFactory
import org.apache.sshd.server.auth.pubkey.UserAuthPublicKeyFactory
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.interfaces.ECPublicKey
import java.util.concurrent.atomic.AtomicInteger

/** Against a real SFTP server that runs inside the test. */
class SftpSessionTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var disk: File
    private lateinit var sshd: SshServer
    private val logins = AtomicInteger()
    private val taken = 1_766_500_000L

    @Before
    fun setUp() {
        disk = folder.newFolder("disk")
        sshd = SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            keyPairProvider = SimpleGeneratorHostKeyProvider(File(folder.root, "hostkey.ser").toPath())
            setPasswordAuthenticator { user, password, _ -> logins.incrementAndGet(); user == "ryan" && password == "secret123" }
            subsystemFactories = listOf(SftpSubsystemFactory())
            fileSystemFactory = VirtualFileSystemFactory(disk.toPath())
        }
        sshd.start()
    }

    @After
    fun tearDown() {
        runCatching { sshd.stop(true) }
    }

    private fun config(password: String = "secret123", fingerprint: String = "") = SftpConfig(
        host = "127.0.0.1", port = sshd.port, username = "ryan", authMode = SftpAuthMode.Password, password = password, remoteDir = "/photos/", hostFingerprint = fingerprint,
    )

    private fun <T> connected(block: (SftpSession) -> T): T = SftpSession.open(config()).use(block)

    private fun bytes(size: Int, seed: Int = 31) = ByteArray(size) { (it * seed + it / 7).toByte() }

    private fun SftpSession.store(data: ByteArray, name: String = "L59A4259.CR3", dir: String = "/photos/2026/2026-12-23", keepGoing: () -> Boolean = { true }, onProgress: (Long) -> Unit = {}) =
        store(dir, name, data.size.toLong(), taken, keepGoing, onProgress) { data.inputStream() }

    @Test
    fun `the test makes the folder, tries to write and gives the server's key`() {
        val result = SftpClient.test(config())
        assertTrue(result.fingerprint.startsWith("SHA256:"))
        assertEquals("/photos", result.folder)
        assertTrue(File(disk, "photos").isDirectory)
        assertEquals("nothing is left behind", 0, File(disk, "photos").list()!!.size)
    }

    @Test
    fun `a file arrives whole, in its folder, with the time it was taken`() {
        val data = bytes(3_000_000)
        val progress = ArrayList<Long>()
        val stored = connected { it.store(data, onProgress = progress::add) }
        assertEquals("/photos/2026/2026-12-23/L59A4259.CR3", stored.path)
        assertFalse(stored.wasThere)
        val file = File(disk, "photos/2026/2026-12-23/L59A4259.CR3")
        assertArrayEquals(data, file.readBytes())
        assertEquals(taken, file.lastModified() / 1000)
        assertEquals(listOf("L59A4259.CR3"), file.parentFile!!.list()!!.toList())
        assertEquals(data.size.toLong(), progress.last())
        assertEquals(progress.sorted(), progress)
    }

    @Test
    fun `an upload that broke off goes on where it stopped`() {
        val data = bytes(4_000_000)
        val dir = File(disk, "photos/2026/2026-12-23")
        var sent = 0L
        assertThrows(UploadStopped::class.java) { connected { it.store(data, keepGoing = { sent < 1_500_000 }, onProgress = { n -> sent = n }) } }
        assertFalse("half a file must not look like a photo", File(dir, "L59A4259.CR3").exists())
        val half = dir.listFiles()!!.single()
        assertTrue(half.name.startsWith("."))
        assertTrue("${half.length()}", half.length() in 1_000_000L until 4_000_000L)

        val progress = ArrayList<Long>()
        connected { it.store(data, onProgress = progress::add) }
        assertTrue("starts with what is there already: ${progress.first()}", progress.first() >= 1_000_000L)
        assertArrayEquals(data, File(dir, "L59A4259.CR3").readBytes())
        assertEquals(1, dir.list()!!.size)
    }

    @Test
    fun `never replaces another photo of the same name`() {
        val first = bytes(50_000, seed = 3)
        val second = bytes(60_000, seed = 5)
        val dir = File(disk, "photos/2026/2026-12-23")
        connected {
            it.store(first)
            assertEquals("/photos/2026/2026-12-23/L59A4259_2.CR3", it.store(second).path)
            assertTrue("the first is known", it.store(first).wasThere)
            val again = it.store(second)
            assertTrue("and so is the second", again.wasThere)
            assertEquals("/photos/2026/2026-12-23/L59A4259_2.CR3", again.path)
        }
        assertArrayEquals(first, File(dir, "L59A4259.CR3").readBytes())
        assertArrayEquals(second, File(dir, "L59A4259_2.CR3").readBytes())
        assertEquals(2, dir.list()!!.size)
    }

    @Test
    fun `odd names and folders are taken as they are`() {
        // the SSH library takes * and ? for patterns; Windows, where this test may run, has no such names
        val name = if (File.separatorChar == '/') "what? a*b [1].JPG" else "what a'b [1].JPG"
        connected { it.store(bytes(1_000), name = name, dir = "/photos/my photos [new]") }
        assertEquals(listOf(name), File(disk, "photos/my photos [new]").list()!!.toList())
    }

    @Test
    fun `a server with another key gets no password`() {
        val real = connected { it.fingerprint }
        assertEquals(real, SftpSession.open(config(fingerprint = real)).use { it.fingerprint })
        val before = logins.get()
        val error = assertThrows(HostKeyChanged::class.java) { SftpSession.open(config(fingerprint = "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")) }
        assertTrue(SftpClient.explain(error).contains("host key changed"))
        assertFalse(SftpClient.mayPass(error))
        assertEquals("the password must not have been sent", before, logins.get())
    }

    @Test
    fun `says what is wrong with a login`() {
        val wrong = assertThrows(Exception::class.java) { SftpSession.open(config(password = "wrong")) }
        assertTrue(SftpClient.explain(wrong), SftpClient.explain(wrong).contains("does not accept the user ryan"))
        assertFalse(SftpClient.mayPass(wrong))
        val badKey = assertThrows(Exception::class.java) { SftpSession.open(config().copy(authMode = SftpAuthMode.PrivateKey, privateKeyPem = "not a key")) }
        assertTrue(SftpClient.explain(badKey), SftpClient.explain(badKey).contains("cannot be read"))
        val port = sshd.port
        sshd.stop(true)
        val refused = assertThrows(Exception::class.java) { SftpSession.open(config().copy(port = port)) }
        assertTrue(SftpClient.explain(refused), SftpClient.explain(refused).contains("refused"))
        assertTrue("worth another try", SftpClient.mayPass(refused))
    }

    @Test
    fun `logs in with a key, with and without a passphrase`() {
        val key = KeyPair.genKeyPair(JSch(), KeyPair.ECDSA, 256)
        fun file(passphrase: String?) = ByteArrayOutputStream().also { key.writePrivateKey(it, passphrase?.toByteArray()) }.toString()
        // the last bytes of the public key are the point's y
        sshd.setPublickeyAuthenticator { user, shown, _ -> user == "ryan" && (shown as? ECPublicKey)?.w?.affineY == java.math.BigInteger(1, key.publicKeyBlob.takeLast(32).toByteArray()) }
        fun with(pem: String, passphrase: String = "") = config().copy(authMode = SftpAuthMode.PrivateKey, privateKeyPem = pem, keyPassphrase = passphrase)

        assertTrue(SftpSession.open(with(file(null))).use { it.alive })
        assertTrue(SftpSession.open(with(file("open sesame"), "open sesame")).use { it.alive })
        for ((passphrase, says) in listOf("" to "Enter its passphrase", "sesame" to "not the passphrase")) {
            val error = assertThrows(KeyUnusable::class.java) { SftpSession.open(with(file("open sesame"), passphrase)) }
            assertTrue(SftpClient.explain(error), SftpClient.explain(error).contains(says))
            assertFalse(SftpClient.mayPass(error))
        }
        val stranger = ByteArrayOutputStream().also { KeyPair.genKeyPair(JSch(), KeyPair.ECDSA, 256).writePrivateKey(it) }.toString()
        val error = assertThrows(Exception::class.java) { SftpSession.open(with(stranger)) }
        assertTrue(SftpClient.explain(error), SftpClient.explain(error).contains("does not accept this SSH key"))
        assertFalse(SftpClient.mayPass(error))
    }

    @Test
    fun `says which kind of login the server wants`() {
        sshd.userAuthFactories = listOf(UserAuthPublicKeyFactory.INSTANCE)
        val noPasswords = assertThrows(LoginRefused::class.java) { SftpSession.open(config()) }
        assertTrue(SftpClient.explain(noPasswords), SftpClient.explain(noPasswords).contains("only SSH keys"))
        assertFalse(SftpClient.mayPass(noPasswords))
        assertEquals("the password must not have been sent", 0, logins.get())

        sshd.userAuthFactories = listOf(UserAuthPasswordFactory.INSTANCE)
        val key = ByteArrayOutputStream().also { KeyPair.genKeyPair(JSch(), KeyPair.ECDSA, 256).writePrivateKey(it) }.toString()
        val noKeys = assertThrows(LoginRefused::class.java) { SftpSession.open(config().copy(authMode = SftpAuthMode.PrivateKey, privateKeyPem = key)) }
        assertTrue(SftpClient.explain(noKeys), SftpClient.explain(noKeys).contains("takes no SSH keys"))

        val root = assertThrows(LoginRefused::class.java) { SftpSession.open(config().copy(username = "root")) }
        assertTrue(SftpClient.explain(root), SftpClient.explain(root).contains("root"))
    }

    @Test
    fun `asks for another port when the server's own SSH may have answered`() {
        // SFTPGo and its like run beside it, with their own users and their own port
        fun says(config: SftpConfig, methods: String) = SftpSession.refusal(config, JSchException("Auth fail for methods '$methods'"))!!.message!!
        for (methods in listOf("publickey,password", "publickey")) {
            assertTrue(says(config().copy(port = 22), methods), says(config().copy(port = 22), methods).contains("Check the port"))
            assertFalse(says(config().copy(port = 2022), methods), says(config().copy(port = 2022), methods).contains("Check the port"))
        }
        assertNull("not a login that failed", SftpSession.refusal(config().copy(port = 22), JSchException("timeout: socket is not established")))
    }

    @Test
    fun `fetches a file back and sees when it is gone`() {
        val data = bytes(900_000)
        connected { session ->
            val path = session.store(data).path
            val out = ByteArrayOutputStream()
            var last = 0L to 0L
            session.fetch(path, out) { done, total -> last = done to total }
            assertArrayEquals(data, out.toByteArray())
            assertEquals(900_000L to 900_000L, last)
            assertNull(session.sizeOf("/photos/none.CR3"))
        }
    }

    @Test
    fun `walks through the folders, the newest day first, as far as asked`() {
        fun put(path: String, time: Long) = File(disk, "photos/$path").run { parentFile!!.mkdirs(); writeBytes(ByteArray(10)); setLastModified(time * 1000) }
        put("2025/2025-06-01/A.JPG", taken - 9_000_000)
        put("2026/2026-12-22/B.JPG", taken - 90_000)
        put("2026/2026-12-23/C.CR3", taken - 100)
        put("2026/2026-12-23/D.CR3", taken)
        put("2026/2026-12-23/.E.CR3.500.part", taken)
        put("@eaDir/2026/thumb.jpg", taken)
        connected {
            val walk = NasWalk("/photos")
            val first = walk.next(it, atLeast = 2)
            assertEquals(listOf("D.CR3", "C.CR3"), first.map { f -> f.filename })
            assertEquals("/photos/2026/2026-12-23/D.CR3", first.first().remotePath)
            assertFalse(walk.finished)
            assertEquals(listOf("B.JPG", "A.JPG"), walk.next(it, atLeast = 100).map { f -> f.filename })
            assertTrue(walk.finished)
            assertEquals(listOf("D.CR3", "C.CR3"), NasWalk("/photos") { name -> name == "2025" || name == "2026-12-22" }.next(it, atLeast = 100).map { f -> f.filename })
        }
    }

    @Test
    fun `numbers names the way people do`() {
        assertEquals("A.CR3", SftpSession.numbered("A.CR3", 1))
        assertEquals("A_2.CR3", SftpSession.numbered("A.CR3", 2))
        assertEquals("noending_3", SftpSession.numbered("noending", 3))
        assertEquals("a_b.JPG", SftpSession.safeName("a/b.JPG"))
    }

    // --- sending what is waiting

    private val ledger by lazy { BackupLedger(File(folder.root, "ledger.txt")) }
    private val queue by lazy { BackupQueue(File(folder.root, "queue")) }

    private fun wait(name: String, data: ByteArray, at: Long = taken) = queue.finish(queue.begin(name).apply { writeBytes(data) }, name, at, thumb = byteArrayOf(1, 2, 3))

    @Test
    fun `what is waiting is sent over one connection and then deleted from the phone`() {
        wait("L59A0001.CR3", bytes(700_000))
        wait("L59A0002.CR3", bytes(800_000, 7), at = taken + 24 * 3600)
        val thumbs = HashMap<String, Int>()
        val seen = ArrayList<Long>()
        val names = ArrayList<String>()
        val result = connected {
            SendRun(it, "/photos", ledger, onProgress = { p -> if (names.lastOrNull() != p.name) names += p.name })
                .go(SendRun.jobsOf(queue) { path, item -> if (item.thumb.isFile) thumbs[path] = item.thumb.readBytes().size; seen += item.file.length() })
        }
        assertEquals(2, result.sent)
        assertNull(result.problem)
        assertEquals("the newest first", listOf("L59A0002.CR3", "L59A0001.CR3"), names)
        assertEquals(0, queue.items().size)
        assertEquals("nothing is left on the phone", 0, File(folder.root, "queue").list()!!.size)
        assertEquals(2, ledger.uploaded)
        val path = ledger.find(Shot("L59A0001.CR3", 700_000, taken))!!.remotePath
        assertArrayEquals(bytes(700_000), File(disk, path).readBytes())
        assertEquals(mapOf(path to 3, ledger.find(Shot("L59A0002.CR3", 800_000, taken + 24 * 3600))!!.remotePath to 3), thumbs)
        assertEquals("the files are still whole when something is taken from them", listOf(800_000L, 700_000L), seen)
        assertEquals(1, logins.get())
    }

    @Test
    fun `a photo stays on the phone until all of it is on the server`() {
        val data = bytes(4_000_000)
        wait("L59A0001.CR3", data)
        var sent = 0L
        assertThrows(UploadStopped::class.java) {
            connected { SendRun(it, "/photos", ledger, keepGoing = { sent < 1_500_000 }, onProgress = { p -> sent = p.bytes }).go(SendRun.jobsOf(queue)) }
        }
        assertEquals(1, queue.items().size)
        assertEquals(0, ledger.uploaded)
        assertEquals(1, connected { SendRun(it, "/photos", ledger).go(SendRun.jobsOf(queue)) }.sent)
        assertArrayEquals(data, File(disk, ledger.find(Shot("L59A0001.CR3", 4_000_000, taken))!!.remotePath).readBytes())
    }

    @Test
    fun `a file that is gone from the phone does not hold up the others`() {
        val old = wait("L59A0001.CR3", bytes(1000))
        wait("L59A0002.CR3", bytes(2000), at = taken + 60)
        val jobs = SendRun.jobsOf(queue)
        old.file.delete()
        val result = connected { SendRun(it, "/photos", ledger).go(jobs) }
        assertEquals(1, result.sent)
        assertEquals(1, result.gone)
        assertNull(result.problem)
    }

    @Test
    fun `a file the server refuses stays on the phone and the others are sent`() {
        wait("L59A0001.CR3", bytes(1000), at = taken - 24 * 3600)
        wait("L59A0002.CR3", bytes(2000))
        // where the folder of that day should go, there is a file
        File(disk, "photos/2025").mkdirs()
        val day = com.naryzach.camlink.sync.BackupPlan.folder("photos", taken - 24 * 3600)
        File(disk, day).apply { parentFile!!.mkdirs() }.writeText("not a folder")
        val result = connected { SendRun(it, "/photos", ledger).go(SendRun.jobsOf(queue)) }
        assertEquals(1, result.sent)
        assertTrue(result.problem!!.message!!, result.problem!!.message!!.contains("not a folder"))
        assertEquals(listOf("L59A0001.CR3"), queue.items().map { it.shot.name })
    }

    @Test
    fun `a lost connection ends the sending at once`() {
        repeat(5) { wait("L59A000$it.CR3", bytes(1000), at = taken + it) }
        val e = assertThrows(Exception::class.java) {
            connected { session ->
                SendRun(session, "/photos", ledger).go(SendRun.jobsOf(queue).onEachIndexed { i, _ -> if (i == 0) Unit }.let { jobs ->
                    jobs.mapIndexed { i, job -> if (i != 1) job else SendRun.Job(job.shot, open = { sshd.stop(true); job.open() }, sent = job.sent) }
                })
            }
        }
        assertFalse(e is UploadStopped)
        assertEquals("the rest is still there", 4, queue.items().size)
        assertTrue(SftpClient.explain(e), SftpClient.mayPass(e))
    }
}
