package app.synchrotron

import android.app.Application
import android.content.Context
import android.os.Environment
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.synchrotron.data.AppDb
import app.synchrotron.data.PairEntity
import app.synchrotron.data.PairKind
import app.synchrotron.syncthing.StFolder
import app.synchrotron.syncthing.StDevice
import app.synchrotron.syncthing.Syncthing
import app.synchrotron.syncthing.SyncthingImport
import app.synchrotron.rclone.RcloneEngine
import app.synchrotron.rclone.RcloneException
import app.synchrotron.rclone.RemoteEntry
import app.synchrotron.remote.Backend
import app.synchrotron.remote.Backends
import app.synchrotron.remote.ServerConfig
import app.synchrotron.remote.ServerException
import app.synchrotron.remote.ServerRemote
import app.synchrotron.sync.Preview
import app.synchrotron.sync.Scheduler
import app.synchrotron.sync.SyncRegistry
import app.synchrotron.sync.WatchService
import app.synchrotron.sync.computePreview
import app.synchrotron.suite.SuiteUpdates
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File


class AppViewModel(app: Application) : AndroidViewModel(app) {
    val engine = RcloneEngine.get(app)
    private val db = AppDb.get(app)

    val pairs: StateFlow<List<PairEntity>> =
        db.pairs().observeAll().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val progress = SyncRegistry.progress
    val busy = engine.busy

    private val _loggedIn = MutableStateFlow(engine.hasSession)
    val loggedIn: StateFlow<Boolean> = _loggedIn
    private val _email = MutableStateFlow(engine.username)
    val email: StateFlow<String?> = _email

    private val _backend = MutableStateFlow(Backends.current(app))
    val backend: StateFlow<Backend> = _backend
    private val _ready = MutableStateFlow(Backends.ready(app))

    /** The chosen backend can sync (Proton session open, or server settings saved). */
    val ready: StateFlow<Boolean> = _ready
    val backendLabel: String get() = _backend.value.label
    private val server = ServerRemote(app)

    /** The pair being created or edited; kept here so the folder pickers can fill it in. */
    val draft = MutableStateFlow(newDraft())

    val updates = SuiteUpdates(app, (app as SynchrotronApp).updater, viewModelScope) {
        if (progress.value.isNotEmpty()) "Attends la fin de la synchro en cours, puis touche « Installer »." else null
    }

    fun refreshSession() {
        val ctx: Context = getApplication()
        _loggedIn.value = engine.hasSession
        _email.value = engine.username
        _backend.value = Backends.current(ctx)
        _ready.value = Backends.ready(ctx)
    }

    // --- Syncthing ---

    private val _stFolders = MutableStateFlow(Syncthing.folders(app))
    /** Folders of the imported Syncthing config (empty when none). */
    val stFolders: StateFlow<List<StFolder>> = _stFolders
    private val _stImported = MutableStateFlow(Syncthing.imported(app))
    val stImported: StateFlow<Boolean> = _stImported
    val stAvailable: Boolean get() = Syncthing.available(getApplication())

    private val _stDevices = MutableStateFlow(Syncthing.devices(app))
    /** Other devices of the Syncthing config (the NAS). */
    val stDevices: StateFlow<List<StDevice>> = _stDevices

    fun refreshSyncthing() {
        val ctx: Context = getApplication()
        _stImported.value = Syncthing.imported(ctx)
        _stFolders.value = Syncthing.folders(ctx)
        _stDevices.value = Syncthing.devices(ctx)
    }

    /** A new Syncthing identity for this phone (no Syncthing app to import from). */
    suspend fun generateSyncthing(): Result<Unit> = runCatching {
        Syncthing.generate(getApplication(), "Synchrotron (${android.os.Build.MODEL})")
        refreshSyncthing()
    }

    /** Adds the NAS by the device ID shown in its Syncthing (Actions › Afficher l'ID). */
    suspend fun addSyncthingDevice(idText: String, name: String): Result<Unit> = runCatching {
        val id = app.synchrotron.syncthing.DeviceId.parse(idText) ?: error("ID d'appareil invalide : copie-le depuis Syncthing sur le NAS (Actions › Afficher l'ID)")
        check(id != stDeviceId()) { "C'est l'ID de ce téléphone, pas celui du NAS" }
        Syncthing.addDevice(getApplication(), id, name.ifBlank { "NAS" })
        refreshSyncthing()
    }

    fun stDeviceId(): String? = Syncthing.deviceId(getApplication())
    fun stDeviceName(id: String): String = Syncthing.deviceName(getApplication(), id)

    /** "Camera, Screenshots  ⇄  NAS": what a Syncthing pair syncs, for the lists. */
    fun describeSyncthing(pair: PairEntity): String {
        val folders = _stFolders.value.filter { it.id in pair.folderIds }
        if (folders.isEmpty()) return "Dossiers Syncthing introuvables"
        val devices = folders.flatMap { it.devices }.distinct().joinToString { stDeviceName(it) }
        return "${folders.joinToString { it.name }}  ⇄  ${devices.ifEmpty { "aucun appareil" }}"
    }

    /** One line for the lists: phone folder ⇄ remote folder, or the Syncthing folders ⇄ devices. */
    fun describe(pair: PairEntity): String =
        if (pair.isSyncthing) describeSyncthing(pair)
        else "${pair.localPath.removePrefix("/storage/emulated/0/")}  ⇄  /${pair.remotePath}"

    suspend fun readSyncthingExport(uri: android.net.Uri, password: String?): Result<SyncthingImport> =
        runCatching { Syncthing.readExport(getApplication(), uri, password) }

    /**
     * Installs the imported identity and config, then creates one pair for [folderIds] (Syncthing
     * keeps one folder per id; the pair groups them). Pairs already made from an earlier import stay.
     */
    suspend fun installSyncthing(import: SyncthingImport, folderIds: List<String>, name: String): Long? {
        Syncthing.install(getApplication(), import)
        refreshSyncthing()
        return if (folderIds.isEmpty()) null else createSyncthingPair(folderIds, name)
    }

    suspend fun createSyncthingPair(folderIds: List<String>, name: String): Long {
        val ctx: Context = getApplication()
        val folders = _stFolders.value.filter { it.id in folderIds }
        val pair = PairEntity(
            name = name.ifBlank { "Syncthing" },
            localPath = folders.firstOrNull()?.path.orEmpty(),
            remotePath = "Syncthing",
            kind = PairKind.SYNCTHING,
            syncthingFolders = folders.joinToString("\n") { it.id },
            mode = Syncthing.modeOf(folders),
            // Syncthing merges by content and keeps its own index: no first sync to confirm.
            initialized = true,
        )
        val id = db.pairs().insert(pair)
        Scheduler.schedule(ctx, pair.copy(id = id))
        WatchService.refresh(ctx)
        return id
    }

    /**
     * Adds a phone folder to the Syncthing pair being edited: a new Syncthing folder, shared with the
     * devices of the pair's other folders (the NAS accepts it once).
     */
    suspend fun addSyncthingFolder(path: String): Result<StFolder> = runCatching {
        val d = draft.value
        val devices = _stFolders.value.filter { it.id in d.folderIds }.flatMap { it.devices }.distinct()
            .ifEmpty { _stDevices.value.map { it.id } }
        check(devices.isNotEmpty()) { "Aucun appareil avec qui partager le dossier" }
        val f = Syncthing.addFolder(getApplication(), path, devices, d.mode)
        refreshSyncthing()
        draft.value = draft.value.let { it.copy(syncthingFolders = (it.folderIds + f.id).distinct().joinToString("\n")) }
        stNewFolders.value = stNewFolders.value + f.name
        f
    }

    suspend fun forgetSyncthing() {
        Syncthing.forget(getApplication())
        refreshSyncthing()
    }

    /** One line per reachable device, or the reason none was reached. */
    suspend fun testSyncthingConnection(): Result<List<String>> = runCatching {
        val up = Syncthing.testConnection(getApplication())
        val ctx: Context = getApplication()
        if (up.isEmpty()) error("Aucun appareil joignable en 90 s. Le NAS est-il allumé, et Syncthing y tourne-t-il ?")
        up.map { c ->
            val how = when {
                c.type.startsWith("relay") -> "par un relais"
                c.isLocal -> "en direct sur le réseau local"
                else -> "en direct par Internet"
            }
            "${Syncthing.deviceName(ctx, c.deviceId)} : connecté $how (${c.address})" + if (c.clientVersion.isNotBlank()) " · ${c.clientVersion}" else ""
        }
    }

    /** Sends a witness file through [pair] and says which devices got it. */
    suspend fun syncthingRoundTrip(pair: PairEntity): Result<String> = runCatching {
        val ctx: Context = getApplication()
        SyncRegistry.start(pair.id, null)
        try {
            val r = Syncthing.roundTrip(ctx, pair) { p ->
                SyncRegistry.update(pair.id, app.synchrotron.rclone.Progress(p.doneBytes, p.totalBytes, 0, p.item.ifEmpty { "Test de synchro…" }))
            }
            if (r.receivedBy.isEmpty()) error("Le fichier témoin n'a été reçu par aucun appareil (${r.seconds} s). Regarde le journal de la paire.")
            "Fichier témoin envoyé dans « ${r.folder.name} » et reçu par ${r.receivedBy.joinToString { Syncthing.deviceName(ctx, it) }} en ${r.seconds} s, puis supprimé des deux côtés."
        } finally {
            SyncRegistry.finish(pair.id)
        }
    }

    fun serverConfig(): ServerConfig = Backends.server(getApplication()) ?: ServerConfig()

    /** Returns an error message, or null when the server answered (PROPFIND on its root). */
    suspend fun testServer(cfg: ServerConfig): String? = try {
        server.test(cfg)
        null
    } catch (e: ServerException) {
        e.message
    } catch (e: Exception) {
        e.message ?: "Connexion impossible"
    }

    /** Tests then saves the server settings; returns an error message, or null on success. */
    suspend fun saveServer(cfg: ServerConfig): String? {
        if (!cfg.complete) return "Adresse, utilisateur et mot de passe sont obligatoires."
        testServer(cfg)?.let { return it }
        Backends.saveServer(getApplication(), cfg)
        refreshSession()
        return null
    }

    /** Every pair now syncs with [to]; see [Backends.switch]. Running syncs are stopped first. */
    fun switchBackend(to: Backend) {
        progress.value.keys.forEach { SyncRegistry.cancel(it) }
        Backends.switch(getApplication(), to)
        refreshSession()
    }

    fun observePair(id: Long) = db.pairs().observe(id)
    fun observeHistory(id: Long) = db.history().observe(id)

    /** Returns an error message, or null on success. */
    suspend fun login(email: String, password: String, twoFa: String, mailbox: String): String? = try {
        engine.login(email.trim(), password, twoFa, mailbox)
        refreshSession()
        null
    } catch (e: Exception) {
        friendlyLoginError(e.message.orEmpty())
    }

    private fun friendlyLoginError(raw: String): String {
        val m = raw.lowercase()
        return when {
            "2fa" in m || "two-factor" in m || "totp" in m || "two factor" in m ->
                "Code 2FA manquant ou invalide. Entre le code à 6 chiffres actuel de ton application d'authentification."
            "captcha" in m || "human verification" in m || "9001" in m ->
                "Proton demande une vérification humaine (captcha) que l'app ne peut pas afficher. Connecte-toi d'abord sur drive.proton.me depuis ce téléphone, puis réessaie."
            "password" in m || "credentials" in m || "422" in m || "8002" in m ->
                "Email ou mot de passe incorrect."
            "mailbox" in m || "key" in m && "decrypt" in m ->
                "Mot de passe de boîte incorrect (compte à 2 mots de passe)."
            else -> raw.lines().lastOrNull { it.isNotBlank() }?.take(300) ?: "Connexion impossible"
        }
    }

    fun logout() {
        engine.logout()
        refreshSession()
    }

    /**
     * Where a new folder goes by default: at the root of the Synchrotron server (its folders sit there,
     * one per app), under Synchrotron/ on Proton Drive. Another folder can be picked afterwards.
     */
    fun defaultRemote(name: String): String = when (Backends.current(getApplication())) {
        Backend.SERVER -> name
        Backend.PROTON -> "Synchrotron/$name"
    }

    fun newDraft(): PairEntity = PairEntity(name = "", localPath = "", remotePath = "")

    fun startDraft(pair: PairEntity?) {
        draft.value = pair ?: newDraft()
        stNewFolders.value = emptySet()
    }

    fun startSyncthingDraft() {
        startDraft(PairEntity(name = "Photos", localPath = "", remotePath = "Syncthing", kind = PairKind.SYNCTHING, initialized = true))
    }

    /** Syncthing folders created while editing the draft: the NAS has to accept them. */
    val stNewFolders = MutableStateFlow<Set<String>>(emptySet())

    suspend fun saveDraft(): Long {
        val d = draft.value.let { it.copy(name = it.name.ifBlank { File(it.localPath).name }) }
        val ctx: Context = getApplication()
        val id = if (d.isSyncthing) {
            // Folders chosen among the Syncthing config's; the first one's path stands for the pair.
            val first = _stFolders.value.firstOrNull { it.id in d.folderIds }
            val pair = d.copy(localPath = first?.path ?: d.localPath)
            if (d.id == 0L) db.pairs().insert(pair) else { db.pairs().update(pair); d.id }
        } else if (d.id == 0L) db.pairs().insert(d) else {
            // New folders mean a new bisync baseline: the first sync has to be confirmed again.
            val old = db.pairs().get(d.id)
            val moved = old != null && (old.localPath != d.localPath || old.remotePath != d.remotePath)
            db.pairs().update(if (moved) d.copy(initialized = false) else d)
            d.id
        }
        Scheduler.schedule(ctx, d.copy(id = id))
        WatchService.refresh(ctx)
        return id
    }

    fun deletePair(id: Long) {
        val ctx: Context = getApplication()
        viewModelScope.launch {
            SyncRegistry.cancel(id)
            Scheduler.cancel(ctx, id)
            db.pairs().delete(id)
            File(engine.workDir, "pair-$id").deleteRecursively()
            Backends.forgetPair(ctx, id)
            WatchService.refresh(ctx)
        }
    }

    fun syncNow(id: Long, resync: Boolean = false, force: Boolean = false, wipe: Int = 0) =
        Scheduler.syncNow(getApplication(), id, resync, force, wipe)

    fun cancelSync(id: Long) = SyncRegistry.cancel(id)

    suspend fun preview(pair: PairEntity): Result<Preview> = runCatching { computePreview(getApplication(), engine, pair) }

    /** Sub-folders of a remote path ("" = root). */
    suspend fun remoteDirs(path: String): Result<List<RemoteEntry>> = runCatching {
        when (Backends.current(getApplication())) {
            Backend.PROTON -> engine.session { engine.listRemoteDirs(path) }
            Backend.SERVER -> server.listDirs(path)
        }
    }

    suspend fun createRemoteDir(path: String): Result<Unit> = runCatching {
        when (Backends.current(getApplication())) {
            Backend.PROTON -> engine.session { engine.mkdir(path) }
            Backend.SERVER -> server.mkdir(path)
        }
    }

    /** Plain-text dump of recent sync logs, for the "export logs" button. */
    suspend fun exportLogs(): File {
        val ctx: Context = getApplication()
        val names = db.pairs().all().associate { it.id to it.name }
        val text = buildString {
            appendLine("Synchrotron ${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE}) · rclone ${BuildConfig.RCLONE_VERSION}")
            db.history().latest(100).forEach { h ->
                appendLine()
                appendLine("== ${names[h.pairId] ?: h.pairId} · ${java.util.Date(h.startedAt)} · ${h.status} · ${h.message}")
                if (h.log.isNotBlank()) appendLine(h.log)
            }
        }
        return File(ctx.cacheDir, "exports").apply { mkdirs() }.resolve("synchrotron-logs.txt").also { it.writeText(text) }
    }

    fun localDirs(path: String): List<File> =
        File(path).listFiles { f -> f.isDirectory && !f.name.startsWith(".") }?.sortedBy { it.name.lowercase() } ?: emptyList()

    val storageRoot: String get() = Environment.getExternalStorageDirectory().absolutePath
}
