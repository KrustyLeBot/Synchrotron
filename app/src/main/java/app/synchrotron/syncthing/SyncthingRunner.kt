package app.synchrotron.syncthing

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/** No device sharing the folders could be reached in time: the NAS is off or the phone is away. Retried later. */
class SyncthingOfflineException(message: String, val log: String) : Exception(message)

class SyncthingException(message: String, val log: String = "") : Exception(message)

data class StProgress(val doneBytes: Long, val totalBytes: Long, val item: String)

data class StResult(
    /** Files received from the other devices. */
    val received: Int,
    /** Local changes found by the scan, sent to the other devices. */
    val sent: Int,
    /** Problems that did not stop the sync (a file that could not be written, a folder in error). */
    val problems: List<String>,
    val log: String,
    /** For each file asked for in `check`: the devices that have its current version. */
    val availability: Map<String, List<String>> = emptyMap(),
    /** Folders that no connected device shares (yet): to accept in Syncthing on the NAS. */
    val notAccepted: List<String> = emptyList(),
)

/** A device reached by [SyncthingRunner.probe]. */
data class StConnection(
    val deviceId: String,
    val address: String,
    /** tcp-client, tcp-server, quic-client, relay-client… */
    val type: String,
    val isLocal: Boolean,
    val clientVersion: String,
)

/**
 * Runs the Syncthing binary for one sync, then stops it: Syncthing is never left running in the
 * background, which is what drains the battery with the Syncthing apps. One run:
 *
 * 1. start `syncthing serve` on a random loopback port with a random API key;
 * 2. scan the folders of the pair (local changes);
 * 3. wait until a device sharing them is connected (else [SyncthingOfflineException]);
 * 4. wait until every folder is idle with nothing left to pull, and every connected device has
 *    everything (completion 100 %), with no activity for a few seconds;
 * 5. shut Syncthing down.
 *
 * Plain JVM code (no Android API) so that it can be tested against a real Syncthing on a computer.
 */
class SyncthingRunner(
    private val binary: File,
    private val home: File,
    private val env: Map<String, String> = emptyMap(),
    private val connectTimeoutMs: Long = 90_000,
    /** Quiet time (no event about the folders) before the sync is considered finished. */
    private val quietMs: Long = 5_000,
    /** After the first connection, time left for the devices to exchange their indexes. */
    private val settleMs: Long = 10_000,
    /** Everything is idle here but a device still lacks files and nothing moves: give up waiting after this. */
    private val stallMs: Long = 120_000,
) {
    private val logLines = ArrayDeque<String>()
    private var process: Process? = null
    private var port = 0
    private val apiKey = ByteArray(24).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    val log: String get() = synchronized(logLines) { logLines.joinToString("\n") }

    private fun note(line: String) = synchronized(logLines) {
        logLines.addLast(line)
        while (logLines.size > MAX_LOG_LINES) logLines.removeFirst()
    }

    /**
     * [witness]: (folder id, path in the folder) of files whose availability is read once in sync, to
     * confirm that the other devices really have them (the connection test).
     */
    suspend fun sync(
        folders: List<StFolder>,
        witness: List<Pair<String, String>> = emptyList(),
        onProgress: suspend (StProgress) -> Unit = {},
    ): StResult = withContext(Dispatchers.IO) {
        try {
            start()
            waitForApi()
            val result = run(folders, onProgress)
            if (witness.isEmpty()) result else result.copy(availability = witness.associate { (folder, path) ->
                val av = runCatching { get("/rest/db/file?folder=${enc(folder)}&file=${enc(path)}").optJSONArray("availability") }.getOrNull()
                path to (0 until (av?.length() ?: 0)).map { av!!.getJSONObject(it).optString("id") }
            })
        } finally {
            stop()
        }
    }

    /**
     * Starts Syncthing only to see which of [devices] it reaches (the caller pauses the folders first,
     * so nothing is transferred). Waits for the first one, then a few seconds for the others.
     */
    suspend fun probe(devices: Set<String>, timeoutMs: Long = connectTimeoutMs): List<StConnection> = withContext(Dispatchers.IO) {
        try {
            start()
            waitForApi()
            val started = System.currentTimeMillis()
            var firstAt = 0L
            while (true) {
                coroutineContext.ensureActive()
                if (process?.isAlive != true) throw SyncthingException("Syncthing s'est arrêté", log)
                val conns = get("/rest/system/connections").optJSONObject("connections") ?: JSONObject()
                val up = devices.mapNotNull { id ->
                    conns.optJSONObject(id)?.takeIf { it.optBoolean("connected") }?.let {
                        StConnection(id, it.optString("address"), it.optString("type"), it.optBoolean("isLocal"), it.optString("clientVersion"))
                    }
                }
                val now = System.currentTimeMillis()
                if (up.isNotEmpty() && firstAt == 0L) firstAt = now
                if (up.size == devices.size || (firstAt > 0 && now - firstAt > 5_000) || now - started > timeoutMs) {
                    note("Joignables : ${up.joinToString { "${it.deviceId.take(7)} ${it.type} ${it.address}" }.ifEmpty { "aucun" }}")
                    return@withContext up
                }
                delay(1_000)
            }
            @Suppress("UNREACHABLE_CODE")
            emptyList<StConnection>()
        } finally {
            stop()
        }
    }

    private fun start() {
        port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val pb = ProcessBuilder(
            binary.absolutePath, "serve",
            "--home=${home.absolutePath}",
            "--no-browser", "--no-restart", "--no-upgrade",
            "--gui-address=http://127.0.0.1:$port",
            "--gui-apikey=$apiKey",
            "--log-file=-",
        ).redirectErrorStream(true)
        pb.environment().apply {
            putAll(env)
            put("STNOUPGRADE", "1")
            put("STMONITORED", "1") // run Syncthing itself, without its monitor process
        }
        note("Syncthing démarre (port $port)")
        val p = pb.start()
        process = p
        Thread {
            runCatching { p.inputStream.bufferedReader().forEachLine { note(it) } }
        }.apply { isDaemon = true; name = "syncthing-log" }.start()
    }

    private suspend fun waitForApi() {
        val until = System.currentTimeMillis() + START_TIMEOUT_MS
        while (true) {
            coroutineContext.ensureActive()
            val p = process ?: throw SyncthingException("Syncthing n'a pas démarré", log)
            if (!p.isAlive) throw SyncthingException("Syncthing s'est arrêté au démarrage (code ${p.exitValue()})", log)
            if (runCatching { get("/rest/system/ping") }.isSuccess) return
            if (System.currentTimeMillis() > until) throw SyncthingException("Syncthing ne répond pas", log)
            delay(300)
        }
    }

    private suspend fun run(folders: List<StFolder>, onProgress: suspend (StProgress) -> Unit): StResult {
        val ids = folders.map { it.id }.toSet()
        val myId = get("/rest/system/status").optString("myID")
        note("Identité : $myId")
        folders.forEach { post("/rest/db/scan?folder=${enc(it.id)}") }

        val started = System.currentTimeMillis()
        var since = 0L
        var sinceDisk = 0L
        var lastActivity = System.currentTimeMillis()
        var firstConnected = 0L
        var lastCheck = 0L
        var received = 0
        var sent = 0
        var lastItem = ""
        var maxRemaining = 0L
        val problems = LinkedHashSet<String>()
        val notAccepted = LinkedHashSet<String>()

        while (true) {
            coroutineContext.ensureActive()
            if (process?.isAlive != true) throw SyncthingException("Syncthing s'est arrêté pendant la synchro", log)

            // Long poll: also the loop's clock (returns after a second without events).
            val events = runCatching { getArray("/rest/events?since=$since&timeout=1&events=$EVENTS") }.getOrElse { JSONArray() }
            for (i in 0 until events.length()) {
                val e = events.getJSONObject(i)
                since = maxOf(since, e.optLong("id"))
                val data = e.optJSONObject("data") ?: continue
                val folder = data.optString("folder")
                if (folder.isNotEmpty() && folder !in ids) continue
                lastActivity = System.currentTimeMillis()
                when (e.optString("type")) {
                    "ItemStarted" -> lastItem = data.optString("item")
                    "ItemFinished" -> {
                        val error = data.opt("error").takeIf { it != null && it != JSONObject.NULL }?.toString()
                        if (error.isNullOrBlank()) received++ else problems += "${data.optString("item")} : $error"
                    }
                }
            }
            // Changes found on the phone by the scans are only on the "disk" event stream.
            val disk = runCatching { getArray("/rest/events/disk?since=$sinceDisk&timeout=0") }.getOrElse { JSONArray() }
            for (i in 0 until disk.length()) {
                val e = disk.getJSONObject(i)
                sinceDisk = maxOf(sinceDisk, e.optLong("id"))
                val data = e.optJSONObject("data") ?: continue
                if (e.optString("type") == "LocalChangeDetected" && data.optString("folder") in ids) {
                    sent++
                    lastActivity = System.currentTimeMillis()
                }
            }

            val now = System.currentTimeMillis()
            if (now - lastCheck < CHECK_EVERY_MS) continue
            lastCheck = now

            val connections = get("/rest/system/connections").optJSONObject("connections") ?: JSONObject()
            val connected = folders.flatMap { it.devices }.toSet()
                .filter { it != myId && connections.optJSONObject(it)?.optBoolean("connected") == true }.toSet()
            if (connected.isEmpty()) {
                if (now - started > connectTimeoutMs) {
                    throw SyncthingOfflineException("Aucun appareil Syncthing joignable (NAS éteint ou hors réseau ?)", log)
                }
                onProgress(StProgress(0, 0, "Connexion aux appareils…"))
                continue
            }
            if (firstConnected == 0L) {
                firstConnected = now
                lastActivity = now
                note("Connecté à ${connected.joinToString { it.take(7) }}")
            }

            var settled = true
            var remaining = 0L
            for (f in folders) {
                val status = get("/rest/db/status?folder=${enc(f.id)}")
                val state = status.optString("state")
                val error = status.optString("error")
                when {
                    state == "error" || error.isNotBlank() -> problems += "${f.name} : ${error.ifBlank { "dossier en erreur" }}"
                    state != "idle" -> settled = false
                    status.optInt("needTotalItems") > 0 && status.optInt("errors") == 0 -> settled = false
                }
                remaining += status.optLong("needBytes")
                if (status.optInt("errors") > 0) problems += "${f.name} : ${status.optInt("errors")} fichier(s) en erreur"

                var valid = false
                var refused = false
                for (d in f.devices.filter { it in connected }) {
                    val c = get("/rest/db/completion?folder=${enc(f.id)}&device=${enc(d)}")
                    if (c.optString("remoteState") == "valid") valid = true
                    when (c.optString("remoteState")) {
                        "notSharing" -> refused = true // not accepted (yet) on that device, or removed there
                        "paused" -> Unit // paused on that device
                        "valid" -> if (c.optDouble("completion", 100.0) < 100.0) {
                            remaining += c.optLong("needBytes")
                            if (now - lastActivity > stallMs) {
                                problems += "${f.name} : ${c.optInt("needItems")} élément(s) pas encore reçus par ${d.take(7)}"
                            } else {
                                settled = false
                            }
                        }
                        else -> settled = false // cluster config not exchanged yet
                    }
                }
                // No connected device takes this folder: a new folder the NAS has not accepted yet.
                if (refused && !valid) notAccepted += f.name else notAccepted -= f.name
            }
            maxRemaining = maxOf(maxRemaining, remaining)
            onProgress(StProgress((maxRemaining - remaining).coerceAtLeast(0), maxRemaining, lastItem))

            if (settled && now - firstConnected >= settleMs && now - lastActivity >= quietMs) {
                note("Terminé : $received reçu(s), $sent envoyé(s)")
                return StResult(received, sent, problems.toList(), log, notAccepted = notAccepted.toList())
            }
        }
    }

    private fun stop() {
        val p = process ?: return
        process = null
        if (p.isAlive) {
            runCatching { post("/rest/system/shutdown") }
            if (!p.waitFor(10, TimeUnit.SECONDS)) {
                p.destroy()
                if (!p.waitFor(5, TimeUnit.SECONDS)) p.destroyForcibly()
            }
        }
        note("Syncthing arrêté")
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun request(method: String, path: String): String {
        val conn = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 3_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("X-API-Key", apiKey)
            if (method == "POST") {
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(0)
            }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw IOException("Syncthing $path : HTTP $code ${body.take(200)}")
            return body
        } finally {
            conn.disconnect()
        }
    }

    private fun get(path: String) = JSONObject(request("GET", path).ifBlank { "{}" })
    private fun getArray(path: String) = JSONArray(request("GET", path).ifBlank { "[]" })
    private fun post(path: String) = request("POST", path)

    companion object {
        private const val START_TIMEOUT_MS = 60_000L
        private const val CHECK_EVERY_MS = 2_000L
        private const val MAX_LOG_LINES = 400
        private const val EVENTS = "ItemStarted,ItemFinished,StateChanged," +
            "LocalIndexUpdated,RemoteIndexUpdated,FolderCompletion,FolderSummary,DeviceConnected,DeviceDisconnected"
    }
}
