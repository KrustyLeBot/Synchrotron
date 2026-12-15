package app.synchrotron.sync

import java.io.File

/**
 * [number] is bisync's conflict counter (`name.ext.conflictN`). Syncthing's copies
 * (`name.sync-conflict-YYYYMMDD-HHMMSS-DEVICE.ext`) have number 0 and the short id of the device
 * whose change lost in [device].
 */
data class ConflictFile(val file: File, val originalName: String, val number: Int, val device: String? = null)

/**
 * Bisync renames conflicting copies `name.ext.conflictN`, numbering them in order of appearance: with
 * no winner, the phone copy gets N and the Proton copy N + 1; with a winner (newer, larger…) only the
 * loser is renamed and the winner keeps the original name. So the number alone never tells the side.
 */
object ConflictScanner {
    private val pattern = Regex("""^(.*)\.conflict(\d+)$""")
    private val syncthing = Regex("""^(.*)\.sync-conflict-\d{8}-\d{6}-([A-Z0-9]{7})(\.[^.]*)?$""")

    fun scan(root: File, limit: Int = 500): List<ConflictFile> {
        val out = ArrayList<ConflictFile>()
        root.walkTopDown().onEnter { out.size < limit }.forEach { f ->
            if (f.isFile) pattern.matchEntire(f.name)?.let {
                out += ConflictFile(f, File(f.parentFile, it.groupValues[1]).relativeTo(root).path, it.groupValues[2].toInt())
            } ?: syncthing.matchEntire(f.name)?.let {
                val original = it.groupValues[1] + it.groupValues[3]
                out += ConflictFile(f, File(f.parentFile, original).relativeTo(root).path, 0, it.groupValues[2])
            }
        }
        return out
    }

    /** Where a copy most likely comes from, given the other copies of the same file. */
    fun origin(copy: ConflictFile, group: List<ConflictFile>): String = when {
        copy.device != null -> "version écartée (modifiée par ${copy.device})"
        group.any { it.number == copy.number + 1 } -> "version du téléphone"
        group.any { it.number == copy.number - 1 } -> "version du cloud"
        else -> "version écartée"
    }
}

object ConflictResolver {
    /** Puts [chosen] under the original name (null keeps the current file) and deletes every conflict copy. */
    fun keep(root: File, group: List<ConflictFile>, chosen: ConflictFile?) {
        if (chosen != null) {
            // Through a temporary: an app or the next sync may read the file meanwhile.
            val target = File(root, chosen.originalName)
            val tmp = File(target.parentFile, ".${target.name}.synctmp-${java.util.UUID.randomUUID()}")
            try {
                chosen.file.inputStream().use { input ->
                    java.io.FileOutputStream(tmp).use { out -> input.copyTo(out); out.flush(); out.fd.sync() }
                }
                java.nio.file.Files.move(
                    tmp.toPath(), target.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (e: Exception) {
                tmp.delete()
                throw e
            }
        }
        group.forEach { it.file.delete() }
    }
}
