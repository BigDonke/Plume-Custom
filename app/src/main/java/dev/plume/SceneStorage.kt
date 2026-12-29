package dev.plume

import android.content.SharedPreferences
import java.io.File
import java.io.IOException
import java.nio.file.Files

internal enum class WallpaperChange { SAVED, FAILED, CLEANUP_PENDING }

internal class SceneStorage(
    private val dir: File,
    private val scenes: List<VideoScene>,
    private val prefs: SharedPreferences,
) {
    private companion object {
        const val CLEANUP = "wp_scene_cleanup"
        val lock = Any()
    }

    private fun queued() = prefs.getStringSet(CLEANUP, emptySet()).orEmpty()

    private fun saveQueue(names: Set<String>): Boolean {
        val before = queued()
        if (names == before) return true
        if (prefs.edit().putStringSet(CLEANUP, names).commit()) return true
        // The disk still has the old queue. Undo the in-memory change before returning.
        prefs.edit().putStringSet(CLEANUP, before).apply()
        return false
    }

    private fun retryCleanup(): Boolean = synchronized(lock) {
        val names = queued()
        if (names.isEmpty()) return true
        val light = prefs.getString("wp_light", null)
        val dark = prefs.getString("wp_dark", null)
        val remaining = names.filterTo(mutableSetOf()) { name ->
            val choice = "video:$name"
            choice != light && choice != dark && scenes.any { it.file == name } &&
                !File(dir, name).deleteIfPresent()
        }
        saveQueue(remaining) && remaining.isEmpty()
    }

    fun select(choice: String, preview: ScenePreview?, aerialOn: Boolean): WallpaperChange = synchronized(lock) {
        val light = prefs.getString("wp_light", null)
        val dark = prefs.getString("wp_dark", null)
        val owned = prefs.getString("wp_download", null)
        val previous = light ?: dark
        val old = scenes.firstOrNull { "video:${it.file}" == previous }
        val next = scenes.firstOrNull { "video:${it.file}" == choice }
        val before = queued()

        // A repair of an invalid cached scene keeps its previous ownership.
        val newFile = preview != null && !preview.destination.exists()
        val rollback = if (preview != null && newFile) before + preview.destination.name else before
        if (preview != null) {
            if (next == null || preview.destination != File(dir, next.file)) return WallpaperChange.FAILED
            // Until the selection commits, a promoted preview belongs to the cleanup queue.
            if (!saveQueue(rollback) || !preview.accept()) return WallpaperChange.FAILED
        } else if (next != null && !File(dir, next.file).isFile) {
            return WallpaperChange.FAILED
        }

        val remove = before.toMutableSet()
        if (next != null) remove.remove(next.file)
        if (old != null && previous != choice) {
            val apple = old.source == APPLE_AERIAL
            val shared = apple && (previous != owned || aerialOn && scenes.none {
                it.source == APPLE_AERIAL && it != old && it.file !in remove && File(dir, it.file).isFile
            })
            if (!shared) remove.add(old.file)
        }

        // Publish the replacement and the old file's cleanup together. Never unlink the old file first.
        val saved = prefs.edit().putString("wp_light", choice).putString("wp_dark", choice)
            .putString("wp_download", choice.takeIf { newFile || choice == owned || next?.file in before })
            .putStringSet(CLEANUP, remove).commit()
        if (!saved) {
            // Android updates the in-memory map even if the disk write fails.
            val restored = prefs.edit().putString("wp_light", light).putString("wp_dark", dark)
                .putString("wp_download", owned).putStringSet(CLEANUP, rollback)
                .commit()
            if (restored) retryCleanup()
            return WallpaperChange.FAILED
        }
        if (retryCleanup()) WallpaperChange.SAVED else WallpaperChange.CLEANUP_PENDING
    }

    fun prepareDownload(): Boolean =
        clearInterruptedScenes(dir, scenes) && retryCleanup()
}

internal fun File.deleteIfPresent(): Boolean = try {
    Files.deleteIfExists(toPath())
    true
} catch (_: IOException) {
    false
} catch (_: SecurityException) {
    false
}
