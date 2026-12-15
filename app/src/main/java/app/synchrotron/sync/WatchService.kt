package app.synchrotron.sync

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.database.ContentObserver
import android.net.Uri
import android.os.FileObserver
import android.provider.MediaStore
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.synchrotron.R
import app.synchrotron.data.AppDb
import app.synchrotron.data.PairEntity
import app.synchrotron.syncthing.Syncthing
import app.synchrotron.notify.Notifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File

/**
 * Optional "sync on change": watches the folders of pairs that asked for it and syncs a few seconds
 * after the last change. FileObserver is not recursive, so one observer per sub-folder.
 *
 * Being a foreground service, it keeps the process alive: syncs run directly here ([SyncExecutor]),
 * without WorkManager's scheduling delay, and the Proton connection stays open between syncs.
 * Changes seen while a sync runs (mostly the sync's own writes, maybe the user's) trigger one more
 * sync afterwards: a no-op when nothing changed, and nothing the user saved is ever left unsynced.
 */
class WatchService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val handler = Handler(Looper.getMainLooper())
    private val observers = HashMap<String, FileObserver>()
    private val timers = HashMap<Long, Runnable>()
    private val changedDuringSync = HashSet<Long>()
    /** Watched folders and their pair. */
    private val roots = ArrayList<Pair<String, Long>>()
    private var rootsOf: (PairEntity) -> List<String> = { listOf(it.localPath) }
    private var mediaObserver: ContentObserver? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        scope.launch {
            SyncRegistry.finished.collect { f ->
                handler.post { if (changedDuringSync.remove(f.pairId)) debounce(f.pairId) }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val n = NotificationCompat.Builder(this, Notifier.CH_WATCH)
            .setSmallIcon(R.drawable.ic_stat_sync).setContentTitle("Synchrotron surveille tes dossiers")
            .setOngoing(true).setPriority(NotificationCompat.PRIORITY_MIN).build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(Notifier.ID_WATCH, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(Notifier.ID_WATCH, n)
        }
        scope.launch {
            val pairs = AppDb.get(this@WatchService).pairs().all().filter { it.watchChanges && it.initialized }
            val stFolders = if (pairs.any { it.isSyncthing }) Syncthing.folders(this@WatchService) else emptyList()
            rootsOf = { p -> if (p.isSyncthing) stFolders.filter { it.id in p.folderIds }.map { it.path } else listOf(p.localPath) }
            handler.post {
                stopWatching()
                if (pairs.isEmpty()) {
                    stopSelf()
                } else {
                    roots.clear()
                    pairs.forEach { p -> rootsOf(p).forEach { r -> roots += r to p.id; watchTree(p.id, File(r)) } }
                    watchMedia()
                }
            }
        }
        return START_STICKY
    }

    private fun watchTree(pairId: Long, root: File) {
        var count = 0
        root.walkTopDown().onEnter { count++ < MAX_DIRS && !it.name.startsWith(".") || it == root }
            .filter { it.isDirectory }.forEach { observe(pairId, it) }
    }

    @Suppress("DEPRECATION")
    private fun observe(pairId: Long, dir: File) {
        val mask = FileObserver.CLOSE_WRITE or FileObserver.CREATE or FileObserver.DELETE or
            FileObserver.MOVED_FROM or FileObserver.MOVED_TO
        val observer = object : FileObserver(dir.absolutePath, mask) {
            override fun onEvent(event: Int, path: String?) {
                if (path == null || ignored(path)) return
                handler.post {
                    if (event and CREATE != 0 && File(dir, path).isDirectory) observe(pairId, File(dir, path))
                    if (SyncRegistry.isRunning(pairId)) changedDuringSync.add(pairId) else debounce(pairId)
                }
            }
        }
        observers.put(dir.absolutePath, observer)?.stopWatching()
        observer.startWatching()
    }

    /**
     * Photos and videos: the camera writes through MediaStore, and on recent Android versions those
     * writes do not always reach a FileObserver on the shared storage. MediaStore tells about every new
     * or changed picture or video; its path says which pair it belongs to.
     */
    private fun watchMedia() {
        if (mediaObserver != null) return
        val observer = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                if (uri == null) return
                scope.launch {
                    val path = runCatching {
                        @Suppress("DEPRECATION")
                        contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA, MediaStore.MediaColumns.IS_PENDING), null, null, null)?.use { c ->
                            if (c.moveToFirst() && c.getInt(1) == 0) c.getString(0) else null
                        }
                    }.getOrNull() ?: return@launch
                    if (ignored(File(path).name)) return@launch
                    handler.post {
                        roots.filter { (root, _) -> path.startsWith("$root/") }.map { it.second }.distinct().forEach { id ->
                            if (SyncRegistry.isRunning(id)) changedDuringSync.add(id) else debounce(id)
                        }
                    }
                }
            }
        }
        for (u in listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)) {
            runCatching { contentResolver.registerContentObserver(u, true, observer) }
        }
        mediaObserver = observer
    }

    /** Unfinished camera files and the trash are never worth a sync. */
    private fun ignored(name: String) = name.startsWith(".pending-") || name.startsWith(".trashed-") || name.contains(".synctmp-")

    private fun debounce(pairId: Long) {
        timers[pairId]?.let(handler::removeCallbacks)
        val task = Runnable {
            timers.remove(pairId)
            if (SyncRegistry.isRunning(pairId)) changedDuringSync.add(pairId)
            else SyncExecutor.launch(applicationContext, pairId)
        }
        timers[pairId] = task
        handler.postDelayed(task, DEBOUNCE_MS)
    }

    private fun stopWatching() {
        observers.values.forEach { it.stopWatching() }
        observers.clear()
    }

    override fun onDestroy() {
        stopWatching()
        mediaObserver?.let { contentResolver.unregisterContentObserver(it) }
        mediaObserver = null
        timers.values.forEach(handler::removeCallbacks)
        scope.cancel()
    }

    companion object {
        /** Quiet time after the last change: an app saving a file usually writes it in one burst. */
        private const val DEBOUNCE_MS = 3_000L
        private const val MAX_DIRS = 800

        /** Starts the service when some pair wants it, stops it otherwise. Safe to call from anywhere. */
        fun refresh(context: Context) {
            val app = context.applicationContext
            CoroutineScope(Dispatchers.IO).launch {
                val wanted = AppDb.get(app).pairs().all().any { it.watchChanges && it.initialized }
                val intent = Intent(app, WatchService::class.java)
                runCatching {
                    if (wanted) ContextCompat.startForegroundService(app, intent) else app.stopService(intent)
                }
            }
        }
    }
}
