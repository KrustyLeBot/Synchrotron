package app.synchrotron.syncthing

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * Against a real Syncthing for the computer: `SYNCTHING_BIN=/path/to/syncthing ./gradlew :app:testDebugUnitTest`.
 * Device A plays the phone (driven by [SyncthingRunner]), device B the NAS (always running).
 * Skipped when SYNCTHING_BIN is not set.
 */
class SyncthingRunnerTest {
    private val bin = System.getenv("SYNCTHING_BIN")?.let(::File)
    private lateinit var dir: File
    private lateinit var homeA: File
    private lateinit var homeB: File
    private lateinit var folderA: File
    private lateinit var folderB: File
    private lateinit var idA: String
    private lateinit var idB: String
    private var nas: Process? = null

    @Before
    fun setUp() {
        assumeTrue("SYNCTHING_BIN not set", bin?.canExecute() == true)
        dir = Files.createTempDirectory("st-test").toFile()
        homeA = File(dir, "homeA")
        homeB = File(dir, "homeB")
        folderA = File(dir, "phone/DCIM").apply { mkdirs() }
        folderB = File(dir, "nas/photos").apply { mkdirs() }
        idA = generate(homeA)
        idB = generate(homeB)
        assertEquals(idA, DeviceId.fromCertPem(File(homeA, "cert.pem")))
        writeConfig(homeA, folderA, listen = PORT_A, peer = idB, peerPort = PORT_B)
        writeConfig(homeB, folderB, listen = PORT_B, peer = idA, peerPort = PORT_A)
    }

    @After
    fun tearDown() {
        nas?.destroy()
        nas?.waitFor(10, TimeUnit.SECONDS)
        if (::dir.isInitialized) dir.deleteRecursively()
    }

    private fun generate(home: File): String {
        val p = ProcessBuilder(bin!!.path, "generate", "--home=${home.path}").redirectErrorStream(true).start()
        p.inputStream.bufferedReader().readText()
        p.waitFor()
        return DeviceId.fromCertPem(File(home, "cert.pem"))
    }

    private fun writeConfig(home: File, folder: File, listen: Int, peer: String, peerPort: Int) {
        val me = DeviceId.fromCertPem(File(home, "cert.pem"))
        File(home, "config.xml").writeText(
            """
            <configuration version="51">
              <folder id="photos-id" label="Photos" path="${folder.path}" type="sendreceive" rescanIntervalS="3600" fsWatcherEnabled="true">
                <device id="$me"></device><device id="$peer"></device>
              </folder>
              <device id="$me" name="me"><address>dynamic</address></device>
              <device id="$peer" name="peer"><address>tcp://127.0.0.1:$peerPort</address></device>
              <options>
                <listenAddress>tcp://127.0.0.1:$listen</listenAddress>
                <globalAnnounceEnabled>false</globalAnnounceEnabled>
                <localAnnounceEnabled>false</localAnnounceEnabled>
                <relaysEnabled>false</relaysEnabled>
                <natEnabled>false</natEnabled>
                <urAccepted>-1</urAccepted>
              </options>
            </configuration>
            """.trimIndent()
        )
    }

    private fun startNas() {
        nas = ProcessBuilder(
            bin!!.path, "serve", "--home=${homeB.path}", "--no-browser", "--no-restart",
            "--gui-address=http://127.0.0.1:0", "--log-file=${File(dir, "nas.log").path}",
        ).apply { environment()["STMONITORED"] = "1"; environment()["STNOUPGRADE"] = "1" }
            .redirectErrorStream(true).redirectOutput(File(dir, "nas.out")).start()
    }

    private fun prepared(): List<StFolder> {
        val cfg = SyncthingConfig.read(File(homeA, "config.xml"))
        val folders = cfg.folders(idA, dir.path)
        cfg.prepare(folders.map { it.id }.toSet(), emptyMap(), emptyMap())
        cfg.write(File(homeA, "config.xml"))
        return folders
    }

    private fun runner(timeout: Long = 60_000) = SyncthingRunner(bin!!, homeA, connectTimeoutMs = timeout)

    @Test
    fun sendsReceivesAndStops() = runBlocking {
        File(folderA, "IMG_0001.jpg").writeBytes(ByteArray(300_000) { it.toByte() })
        File(folderB, "from-nas.txt").writeText("hello phone")
        startNas()
        val folders = prepared()
        assertEquals(listOf("photos-id"), folders.map { it.id })
        assertEquals(listOf(idB), folders.single().devices)

        val r = runner()
        val first = r.sync(folders)
        println(first.log.lines().takeLast(15).joinToString("\n"))
        assertTrue("photo on the NAS", File(folderB, "IMG_0001.jpg").length() == 300_000L)
        assertEquals("hello phone", File(folderA, "from-nas.txt").readText())
        assertTrue(first.received >= 1)

        // Second run: a new photo on the phone, a change on the NAS.
        File(folderA, "IMG_0002.mp4").writeBytes(ByteArray(1_000_000) { (it * 7).toByte() })
        Thread.sleep(1100)
        File(folderB, "from-nas.txt").writeText("changed on the NAS")
        val second = runner().sync(folders)
        println("second: received=${second.received} sent=${second.sent} problems=${second.problems}")
        assertEquals(1_000_000L, File(folderB, "IMG_0002.mp4").length())
        assertEquals("changed on the NAS", File(folderA, "from-nas.txt").readText())
        assertTrue(second.problems.isEmpty())
        assertTrue("the new photo counted as sent", second.sent >= 1)
    }

    @Test
    fun probeSeesTheNasWithoutSyncing() = runBlocking {
        File(folderA, "IMG_0003.jpg").writeText("not sent by a probe")
        startNas()
        val cfg = SyncthingConfig.read(File(homeA, "config.xml"))
        cfg.prepare(emptySet(), emptyMap(), emptyMap()) // every folder paused
        cfg.write(File(homeA, "config.xml"))
        val up = runner().probe(setOf(idB))
        assertEquals(listOf(idB), up.map { it.deviceId })
        assertTrue(up.single().address.contains("127.0.0.1"))
        Thread.sleep(2000)
        assertTrue("nothing synced", !File(folderB, "IMG_0003.jpg").exists())
    }

    @Test
    fun witnessFileIsConfirmedByTheNas() = runBlocking {
        startNas()
        val folders = prepared()
        File(folderA, ".witness.txt").writeText("test")
        val r = runner().sync(folders, listOf("photos-id" to ".witness.txt"))
        assertTrue("NAS has it: ${r.availability}", idB in r.availability[".witness.txt"].orEmpty())
    }

    @Test
    fun newFolderNotAcceptedByTheNasIsReported() = runBlocking {
        // A folder created on the phone, offered to the NAS, which has not accepted it.
        val movies = File(dir, "phone/Movies").apply { mkdirs() }
        File(movies, ".stfolder").mkdirs()
        File(movies, "clip.mp4").writeText("video")
        val cfg = SyncthingConfig.read(File(homeA, "config.xml"))
        cfg.addFolder("movie-id", "Movies", movies.path, "sendreceive", idA, listOf(idB))
        cfg.write(File(homeA, "config.xml"))
        startNas()
        val folders = prepared()
        assertEquals(listOf("photos-id", "movie-id"), folders.map { it.id })
        val r = runner().sync(folders)
        assertEquals(listOf("Movies"), r.notAccepted)
        // The NAS now lists it as a folder offered by the phone (what its web UI shows in a banner).
        val nasCfg = File(homeB, "config.xml").readText()
        val key = Regex("<apikey>([^<]+)</apikey>").find(nasCfg)?.groupValues?.get(1)
        assertTrue("NAS API key", key != null)
    }

    @Test
    fun offlineWhenTheNasIsOff() = runBlocking {
        val folders = prepared()
        val started = System.currentTimeMillis()
        val e = runCatching { runner(timeout = 8_000).sync(folders) }.exceptionOrNull()
        assertTrue("offline, got $e", e is SyncthingOfflineException)
        assertTrue(System.currentTimeMillis() - started < 40_000)
    }

    companion object {
        private const val PORT_A = 22101
        private const val PORT_B = 22102
    }
}
