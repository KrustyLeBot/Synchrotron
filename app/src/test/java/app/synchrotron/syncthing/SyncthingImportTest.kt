package app.synchrotron.syncthing

import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** An export shaped like Syncthing-Fork's config.zip (same zip4j calls), encrypted or not. Needs SYNCTHING_BIN for the keys. */
class SyncthingImportTest {
    private val bin = System.getenv("SYNCTHING_BIN")?.let(::File)

    private fun export(dir: File, password: String?): Pair<File, String> {
        val files = File(dir, "files").apply { mkdirs() }
        ProcessBuilder(bin!!.path, "generate", "--home=${files.path}").redirectErrorStream(true).start().apply {
            inputStream.readBytes(); waitFor()
        }
        val me = DeviceId.fromCertPem(File(files, "cert.pem"))
        val nas = "AAAAAAA-BBBBBBB-CCCCCCC-DDDDDDD-EEEEEEE-FFFFFFF-GGGGGGG-HHHHHHH"
        File(files, "config.xml").writeText(
            """
            <configuration version="51">
              <folder id="cam" label="Camera" path="~/DCIM/Camera" type="sendonly"><device id="$me"/><device id="$nas"/><paused>false</paused></folder>
              <folder id="shots" label="" path="/storage/emulated/0/Pictures/Screenshots/" type="sendreceive"><device id="$me"/><device id="$nas"/></folder>
              <device id="$me" name="phone"/>
              <device id="$nas" name="NAS"><address>dynamic</address></device>
              <gui enabled="true" tls="false"><address>127.0.0.1:8384</address><apikey>secret</apikey></gui>
              <options><urAccepted>3</urAccepted></options>
            </configuration>
            """.trimIndent()
        )
        File(files, "index-v2").mkdirs()
        File(files, "index-v2/index.db").writeText("db")
        File(files, "sharedpreferences.dat").writeText("prefs")
        val zip = File(dir, "config.zip")
        val params = ZipParameters()
        val zf = if (password == null) ZipFile(zip) else ZipFile(zip, password.toCharArray()).also {
            params.isEncryptFiles = true
            params.encryptionMethod = EncryptionMethod.AES
            params.aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
        }
        listOf("config.xml", "cert.pem", "key.pem", "https-cert.pem", "https-key.pem", "sharedpreferences.dat").forEach {
            File(files, it).takeIf(File::exists)?.let { f -> zf.addFile(f, params) }
        }
        zf.addFolder(File(files, "index-v2"), params)
        return zip to me
    }

    @Test
    fun encryptedExport() {
        assumeTrue("SYNCTHING_BIN not set", bin?.canExecute() == true)
        val dir = Files.createTempDirectory("st-import").toFile()
        try {
            val (zip, me) = export(dir, "s3cret")
            val noPassword = runCatching { Syncthing.unpack(zip, File(dir, "a"), null, "/storage/emulated/0") }.exceptionOrNull()
            assertTrue("$noPassword", noPassword is ZipPasswordException && !noPassword.wrong)
            val wrong = runCatching { Syncthing.unpack(zip, File(dir, "b"), "nope", "/storage/emulated/0") }.exceptionOrNull()
            assertTrue("$wrong", wrong is ZipPasswordException && wrong.wrong)

            val imp = Syncthing.unpack(zip, File(dir, "c"), "s3cret", "/storage/emulated/0")
            assertEquals(me, imp.deviceId)
            assertTrue(imp.hasDatabase)
            assertEquals(listOf("NAS"), imp.devices.map { it.name })
            assertEquals(listOf("/storage/emulated/0/DCIM/Camera", "/storage/emulated/0/Pictures/Screenshots"), imp.folders.map { it.path })
            assertEquals(listOf("Camera", "Screenshots"), imp.folders.map { it.name })
            assertEquals(1, imp.folders.first().devices.size) // this phone is left out
            assertEquals(app.synchrotron.data.SyncMode.UPLOAD_ONLY, Syncthing.modeOf(imp.folders.take(1)))
            assertEquals(app.synchrotron.data.SyncMode.BIDIRECTIONAL, Syncthing.modeOf(imp.folders))

            // Only "cam" in a pair: "shots" gets paused, paths become absolute, no upgrades or reports.
            val cfgFile = File(imp.staging, "config.xml")
            val cfg = SyncthingConfig.read(cfgFile)
            cfg.prepare(setOf("cam"), mapOf("cam" to "sendreceive"), imp.folders.associate { it.id to it.path })
            cfg.write(cfgFile)
            val again = SyncthingConfig.read(cfgFile).folders(me, "/x")
            assertEquals(listOf(false, true), again.map { it.paused })
            assertEquals("sendreceive", again.first().type)
            assertEquals("/storage/emulated/0/DCIM/Camera", again.first().path)
            val xml = cfgFile.readText()
            assertTrue(xml.contains("<urAccepted>-1</urAccepted>") && xml.contains("<autoUpgradeIntervalH>0</autoUpgradeIntervalH>"))
            assertTrue("API key kept", xml.contains("<apikey>secret</apikey>"))

            // A new phone folder, shared with the NAS.
            val nas = imp.devices.single().id
            val cfg2 = SyncthingConfig.read(cfgFile)
            cfg2.addFolder("abcde-fghij", "Movies", "/storage/emulated/0/Movies", "sendreceive", me, listOf(nas))
            cfg2.write(cfgFile)
            val added = SyncthingConfig.read(cfgFile).folders(me, "/x").last()
            assertEquals("abcde-fghij", added.id)
            assertEquals(listOf(nas), added.devices)
            assertEquals(false, added.paused)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun deviceIdParsing() {
        val id = "KEKUEYJ-LY4VIW3-LD6ZPJC-3Z66RWX-IGMCSA7-WNCNYXY-NCLPKTQ-ZGLJCAJ"
        assertEquals(id, DeviceId.parse(id))
        assertEquals(id, DeviceId.parse(" " + id.lowercase().replace("-", "") + "\n"))
        assertEquals(null, DeviceId.parse(id.replace("KEKUEYJ", "KEKUEYK"))) // check character no longer matches
        assertEquals(null, DeviceId.parse("hello"))
    }

    @Test
    fun plainExport() {
        assumeTrue("SYNCTHING_BIN not set", bin?.canExecute() == true)
        val dir = Files.createTempDirectory("st-import").toFile()
        try {
            val (zip, me) = export(dir, null)
            assertEquals(me, Syncthing.unpack(zip, File(dir, "c"), null, "/sd").deviceId)
        } finally {
            dir.deleteRecursively()
        }
    }
}
