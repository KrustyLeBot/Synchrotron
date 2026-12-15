package app.synchrotron.syncthing

import android.content.Context
import android.net.Uri
import android.os.Environment
import app.synchrotron.data.AppDb
import app.synchrotron.data.PairEntity
import app.synchrotron.data.SyncMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.exception.ZipException
import java.io.File

/** The archive is encrypted and no password, or a wrong one, was given. */
class ZipPasswordException(val wrong: Boolean) : Exception(if (wrong) "Mot de passe incorrect" else "Archive protégée par un mot de passe")

/** What an export of the Syncthing app holds, unpacked in a staging folder until the user confirms. */
class SyncthingImport(
    val staging: File,
    val deviceId: String,
    val folders: List<StFolder>,
    val devices: List<StDevice>,
    val hasDatabase: Boolean,
)

/**
 * The embedded Syncthing: its identity and config imported from the Syncthing app (config.zip of
 * Syncthing-Fork: config.xml, cert.pem, key.pem and its database), and the runs of Syncthing pairs.
 *
 * Everything lives in app-private storage ([home], never backed up). The binary is
 * `libsyncthing.so` in the APK's native library folder: the only place Android lets an app run a program.
 */
object Syncthing {
    private val lock = Mutex()

    fun home(c: Context) = File(c.filesDir, "syncthing")
    private fun config(c: Context) = File(home(c), "config.xml")
    fun binary(c: Context) = File(c.applicationInfo.nativeLibraryDir, "libsyncthing.so")
    private val storageRoot: String get() = Environment.getExternalStorageDirectory().absolutePath

    fun available(c: Context) = binary(c).isFile
    fun imported(c: Context) = config(c).isFile && File(home(c), "cert.pem").isFile && File(home(c), "key.pem").isFile

    fun deviceId(c: Context): String? = runCatching { DeviceId.fromCertPem(File(home(c), "cert.pem")) }.getOrNull()

    fun folders(c: Context): List<StFolder> =
        runCatching { SyncthingConfig.read(config(c)).folders(deviceId(c), storageRoot) }.getOrDefault(emptyList())

    fun deviceName(c: Context, id: String): String = runCatching { SyncthingConfig.read(config(c)).deviceName(id) }.getOrDefault(id.take(7))

    /** Unpacks an export (config.zip, maybe AES-encrypted) to a staging folder and reads it. Nothing is replaced yet. */
    suspend fun readExport(c: Context, uri: Uri, password: String?): SyncthingImport = withContext(Dispatchers.IO) {
        val work = File(c.cacheDir, "syncthing-import").apply { deleteRecursively(); mkdirs() }
        val zip = File(work, "config.zip")
        c.contentResolver.openInputStream(uri)?.use { input -> zip.outputStream().use { input.copyTo(it) } }
            ?: error("Fichier illisible")
        try {
            unpack(zip, File(work, "content"), password, storageRoot)
        } finally {
            zip.delete()
        }
    }

    /** Plain JVM part of [readExport]: unzips (AES or not) and reads the export. */
    fun unpack(zip: File, staging: File, password: String?, storageRoot: String): SyncthingImport {
        staging.mkdirs()
        try {
            val zf = if (password.isNullOrEmpty()) ZipFile(zip) else ZipFile(zip, password.toCharArray())
            if (!zf.isValidZipFile) error("Ce n'est pas une archive zip")
            if (zf.isEncrypted && password.isNullOrEmpty()) throw ZipPasswordException(wrong = false)
            zf.extractAll(staging.absolutePath)
        } catch (e: ZipException) {
            if (e.type == ZipException.Type.WRONG_PASSWORD || e.message?.contains("password", true) == true) {
                throw ZipPasswordException(wrong = true)
            }
            throw IllegalStateException("Archive illisible : ${e.message}")
        }
        // An archive may wrap everything in one folder.
        val root = listOf(staging).plus(staging.listFiles()?.filter { it.isDirectory } ?: emptyList())
            .firstOrNull { File(it, "config.xml").isFile } ?: error("config.xml absent de l'archive")
        for (name in listOf("cert.pem", "key.pem")) check(File(root, name).isFile) { "$name absent de l'archive : l'identité de l'appareil ne peut pas être reprise" }
        val id = DeviceId.fromCertPem(File(root, "cert.pem"))
        val cfg = SyncthingConfig.read(File(root, "config.xml"))
        return SyncthingImport(root, id, cfg.folders(id, storageRoot), cfg.devices().filter { it.id != id }, File(root, DB_DIR).isDirectory)
    }

    /** Replaces the embedded Syncthing's identity, config and database with the export's. */
    suspend fun install(c: Context, import: SyncthingImport) = lock.withLock {
        withContext(Dispatchers.IO) {
            val home = home(c)
            val next = File(c.filesDir, "syncthing.new").apply { deleteRecursively(); mkdirs() }
            for (name in listOf("config.xml", "cert.pem", "key.pem", "https-cert.pem", "https-key.pem")) {
                File(import.staging, name).takeIf { it.isFile }?.copyTo(File(next, name), overwrite = true)
            }
            File(import.staging, DB_DIR).takeIf { it.isDirectory }?.copyRecursively(File(next, DB_DIR), overwrite = true)
            home.deleteRecursively()
            check(next.renameTo(home)) { "Impossible d'installer la configuration" }
            File(c.cacheDir, "syncthing-import").deleteRecursively()
        }
    }

    /**
     * Makes [path] a new Syncthing folder shared with [devices] and returns it. Syncthing's own rules:
     * a random id (xxxxx-xxxxx), the `.stfolder` marker in the folder.
     */
    suspend fun addFolder(c: Context, path: String, devices: List<String>, mode: SyncMode): StFolder = lock.withLock {
        withContext(Dispatchers.IO) {
            val cfg = SyncthingConfig.read(config(c))
            val me = deviceId(c) ?: error("Configuration Syncthing non importée")
            val existing = cfg.folders(me, storageRoot)
            existing.firstOrNull { it.path == path.trimEnd('/') }?.let { return@withContext it }
            val alphabet = "abcdefghijklmnopqrstuvwxyz234567"
            val rnd = java.security.SecureRandom()
            fun part() = (1..5).map { alphabet[rnd.nextInt(alphabet.length)] }.joinToString("")
            val id = "${part()}-${part()}"
            File(path, ".stfolder").mkdirs()
            cfg.addFolder(id, File(path).name, path.trimEnd('/'), typeOf(mode), me, devices)
            cfg.write(config(c))
            SyncthingConfig.read(config(c)).folders(me, storageRoot).first { it.id == id }
        }
    }

    /**
     * A new identity for this phone, when there is no Syncthing app to import from: keys and config made
     * by Syncthing itself (`syncthing generate`). The NAS then has to add this new device.
     */
    suspend fun generate(c: Context, name: String) = lock.withLock {
        withContext(Dispatchers.IO) {
            check(available(c)) { "Syncthing absent de cette version de l'app" }
            val next = File(c.filesDir, "syncthing.new").apply { deleteRecursively(); mkdirs() }
            val p = ProcessBuilder(binary(c).absolutePath, "generate", "--home=${next.absolutePath}", "--no-port-probing")
                .redirectErrorStream(true).apply { environment().putAll(env(c)) }.start()
            val out = p.inputStream.bufferedReader().readText()
            check(p.waitFor() == 0 && File(next, "cert.pem").isFile) { "Syncthing n'a pas pu créer l'identité : ${out.takeLast(300)}" }
            val cfgFile = File(next, "config.xml")
            val cfg = SyncthingConfig.read(cfgFile)
            cfg.addDevice(DeviceId.fromCertPem(File(next, "cert.pem")), name)
            cfg.write(cfgFile)
            home(c).deleteRecursively()
            check(next.renameTo(home(c))) { "Impossible d'installer l'identité" }
        }
    }

    /** Adds the NAS (or another device) to the config, by its device ID. */
    suspend fun addDevice(c: Context, id: String, name: String) = lock.withLock {
        withContext(Dispatchers.IO) {
            val cfg = SyncthingConfig.read(config(c))
            cfg.addDevice(id, name)
            cfg.write(config(c))
        }
    }

    fun devices(c: Context): List<StDevice> = runCatching {
        val me = deviceId(c)
        SyncthingConfig.read(config(c)).devices().filter { it.id != me }
    }.getOrDefault(emptyList())

    /** Forgets the imported identity (the Syncthing pairs stop working until a new import). */
    suspend fun forget(c: Context) = lock.withLock { withContext(Dispatchers.IO) { home(c).deleteRecursively() } }

    private fun typeOf(mode: SyncMode) = when (mode) {
        SyncMode.BIDIRECTIONAL -> "sendreceive"
        SyncMode.UPLOAD_ONLY -> "sendonly"
        SyncMode.DOWNLOAD_ONLY -> "receiveonly"
    }

    /** The mode a new pair gets from its folders' types in the Syncthing app. */
    fun modeOf(folders: List<StFolder>): SyncMode = when {
        folders.isNotEmpty() && folders.all { it.type == "sendonly" } -> SyncMode.UPLOAD_ONLY
        folders.isNotEmpty() && folders.all { it.type == "receiveonly" } -> SyncMode.DOWNLOAD_ONLY
        else -> SyncMode.BIDIRECTIONAL
    }

    private fun env(c: Context): Map<String, String> {
        val tmp = File(c.cacheDir, "syncthing-tmp").apply { mkdirs() }
        return mapOf("HOME" to storageRoot, "TMPDIR" to tmp.absolutePath, "SQLITE_TMPDIR" to tmp.absolutePath)
    }

    /**
     * Writes the config for a run: folders of the Syncthing pairs run with their pair's mode ([pair]
     * as being edited wins), every other folder is paused. With [pair] null, every folder is paused.
     * Returns the folders of [pair] as Syncthing sees them.
     */
    private suspend fun prepare(c: Context, pair: PairEntity?): List<StFolder> {
        check(imported(c)) { "Configuration Syncthing non importée" }
        check(available(c)) { "Syncthing absent de cette version de l'app" }
        val cfg = SyncthingConfig.read(config(c))
        val all = cfg.folders(deviceId(c), storageRoot).associateBy { it.id }
        val types = HashMap<String, String>()
        if (pair != null) {
            AppDb.get(c).pairs().all().filter { it.isSyncthing }.forEach { p -> p.folderIds.forEach { types[it] = typeOf(p.mode) } }
            pair.folderIds.forEach { types[it] = typeOf(pair.mode) }
        }
        cfg.prepare(types.keys, types, all.mapValues { it.value.path })
        cfg.write(config(c))
        return pair?.folderIds?.mapNotNull { all[it] } ?: emptyList()
    }

    /**
     * A Syncthing left over by a killed process (Android normally kills it along with the app) would
     * hold the database lock: stop it first. Only our own processes are visible and killable.
     */
    private fun killStray(c: Context) {
        val bin = binary(c).absolutePath
        File("/proc").listFiles()?.forEach { dir ->
            val pid = dir.name.toIntOrNull() ?: return@forEach
            val cmd = runCatching { File(dir, "cmdline").readText() }.getOrNull() ?: return@forEach
            if (cmd.startsWith(bin)) runCatching { android.os.Process.killProcess(pid) }
        }
    }

    private suspend fun <T> withDbRetry(c: Context, block: suspend (SyncthingRunner) -> T): T {
        val home = home(c)
        killStray(c)
        return try {
            block(SyncthingRunner(binary(c), home, env(c)))
        } catch (e: SyncthingException) {
            // A database from another Syncthing version may refuse to open: start again without it (full rescan).
            val db = File(home, DB_DIR)
            val dbProblem = Regex("(?i)(database|sqlite|migrat)").containsMatchIn(e.log.takeLast(3000)) && !e.log.contains("lock", true)
            if (e.message?.contains("au démarrage") == true && dbProblem && db.exists()) {
                db.deleteRecursively()
                block(SyncthingRunner(binary(c), home, env(c)))
            } else throw e
        }
    }

    /**
     * Syncs the folders of [pair]: Syncthing runs until they are in sync with the connected devices.
     * One run at a time.
     */
    suspend fun sync(
        c: Context, pair: PairEntity,
        witness: List<Pair<String, String>> = emptyList(),
        onProgress: suspend (StProgress) -> Unit,
    ): StResult = lock.withLock {
        val folders = prepare(c, pair)
        check(folders.isNotEmpty()) { "Aucun des dossiers de la paire n'existe dans la config Syncthing" }
        folders.firstOrNull { !File(it.path).isDirectory }?.let { error("Dossier introuvable : ${it.path}") }
        withDbRetry(c) { it.sync(folders, witness, onProgress) }
    }

    /** Which devices of the config answer, without syncing anything (every folder paused for this run). */
    suspend fun testConnection(c: Context): List<StConnection> = lock.withLock {
        prepare(c, null)
        val me = deviceId(c)
        val devices = SyncthingConfig.read(config(c)).devices().map { it.id }.filter { it != me }.toSet()
        check(devices.isNotEmpty()) { "Aucun autre appareil dans la config Syncthing" }
        withDbRetry(c) { it.probe(devices) }
    }

    class RoundTrip(val folder: StFolder, val receivedBy: List<String>, val seconds: Long, val log: String)

    /**
     * End-to-end test of [pair]: a small witness file is written in one of its folders, synced, and
     * Syncthing is asked which devices have it; then it is deleted and that deletion is synced too.
     */
    suspend fun roundTrip(c: Context, pair: PairEntity, onProgress: suspend (StProgress) -> Unit): RoundTrip {
        check(pair.mode != SyncMode.DOWNLOAD_ONLY) { "Paire en réception seule : rien ne peut être envoyé pour le test" }
        val folder = lock.withLock { prepare(c, pair) }.firstOrNull { File(it.path).isDirectory }
            ?: error("Aucun dossier de la paire n'est accessible")
        val name = ".synchrotron-test-${System.currentTimeMillis()}.txt"
        val file = File(folder.path, name)
        val started = System.currentTimeMillis()
        file.writeText("Test de synchro Synchrotron du ${java.util.Date()}. Ce fichier est supprimé juste après.\n")
        try {
            val result = sync(c, pair, listOf(folder.id to name), onProgress)
            val seconds = (System.currentTimeMillis() - started) / 1000
            return RoundTrip(folder, result.availability[name].orEmpty().filter { it != deviceId(c) }, seconds, result.log)
        } finally {
            file.delete()
            runCatching { sync(c, pair) { } } // the deletion reaches the other devices too
        }
    }

    private const val DB_DIR = "index-v2"
}
