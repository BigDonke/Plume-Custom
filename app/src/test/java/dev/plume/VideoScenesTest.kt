package dev.plume

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

class VideoScenesTest {
    private val scenes = run {
        val file = listOf(File("src/main/res/raw/video_scenes.gz"), File("app/src/main/res/raw/video_scenes.gz")).first { it.exists() }
        assertTrue("video_scenes.gz must exist", file.exists())
        FileInputStream(file).use { parseVideoScenes(it) }
    }

    @Test fun builtInScenesHaveDistinctSafeFilesAndSecureSources() {
        assertEquals(255, scenes.size)
        assertEquals(4, scenes.count { it.source == "NASA Earth" })
        assertEquals(139, scenes.count { it.source == "Apple Aerial" })
        assertEquals(112, scenes.count { it.source == "Amazon Fire TV" })
        assertEquals(scenes.size, scenes.map { it.file }.toSet().size)
        assertTrue(scenes.all { it.file.matches(Regex("[A-Za-z0-9_]+\\.mp4")) && it.url.startsWith("https://") })
        assertEquals("nasa_wholeEarthNight_1080.mp4", scenes.first().file)
    }

    @Test fun catalogueAllowsScotlandWithRoomToSpareButKeepsThePhoneLimit() {
        val mib = 1024L * 1024
        val scotland = 604_715_360L
        assertEquals(350 * mib, VIDEO_UPLOAD_LIMIT)
        assertNull(sceneDownloadError(scotland, scotland + 256 * mib))
        assertEquals(SceneDownload.NO_SPACE, sceneDownloadError(scotland, scotland + 256 * mib - 1))
        assertNull(sceneDownloadError(1536 * mib, 2048 * mib))
        assertEquals(SceneDownload.TOO_LARGE, sceneDownloadError(1536 * mib + 1, 2048 * mib))
        assertEquals(SceneDownload.FAILED, sceneDownloadError(-1, 2048 * mib))
    }

    private fun inDirectory(test: (File) -> Unit) {
        val dir = Files.createTempDirectory("plume-scenes").toFile()
        try { test(dir) } finally { dir.deleteRecursively() }
    }

    private val apple = scenes.filter { it.source == APPLE_AERIAL }
    private val current = "video:${apple[0].file}"
    private val replacement = "video:${apple[1].file}"
    private val initial = mapOf("wp_light" to current, "wp_dark" to current, "wp_download" to current)

    private fun openStorage(dir: File, prefs: Preferences = Preferences(initial)) = SceneStorage(dir, scenes, prefs.open())
    private fun writeCurrent(dir: File) = File(dir, apple[0].file).apply { writeText("old") }
    private fun candidate(dir: File) = ScenePreview(File(dir, apple[1].file)).apply { file.writeText("candidate") }

    private fun File.assertFiles(vararg names: String) = assertEquals(names.toSet(), list()!!.toSet())

    private fun assertSelection(expected: String, values: Map<String, Any>) {
        for (key in initial.keys) assertEquals(key, expected, values[key])
    }

    @Test fun cancelledOrFailedPreviewLeavesCurrentWallpaperIntact() = inDirectory { dir ->
        val old = writeCurrent(dir)
        val preview = candidate(dir)
        assertFalse(preview.destination.exists())
        assertTrue(preview.discard())
        assertFalse(preview.accept())
        assertEquals("old", old.readText())
        dir.assertFiles(old.name)
    }

    private class InterruptedSave : RuntimeException()

    // Like SharedPreferencesImpl, update memory before attempting the persistent write.
    private class Preferences(initial: Map<String, Any>, private val fail: Set<Int> = emptySet()) {
        var disk = initial
        var memory = initial
        private var writes = 0
        var interruptBefore = 0
        var interruptAfter = 0

        fun open(): SharedPreferences {
            memory = disk
            return Proxy.newProxyInstance(SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
                when (method.name) {
                    "getString", "getStringSet" -> memory[args!![0]] ?: args[1]
                    "edit" -> editor()
                    else -> error(method.name)
                }
            } as SharedPreferences
        }

        private fun editor(): Any {
            val pending = memory.toMutableMap()
            return Proxy.newProxyInstance(SharedPreferences.Editor::class.java.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { editor, call, args ->
                when (call.name) {
                    "putString", "putStringSet" -> {
                        val key = args!![0] as String
                        if (args[1] == null) pending.remove(key) else pending[key] = args[1]
                        editor
                    }
                    "apply" -> { memory = pending; null }
                    "commit" -> {
                        memory = pending
                        writes++
                        if (writes == interruptBefore) throw InterruptedSave()
                        val saved = writes !in fail
                        if (saved) disk = memory
                        if (writes == interruptAfter) throw InterruptedSave()
                        saved
                    }
                    else -> error(call.name)
                }
            }
        }
    }

    @Test fun interruptedReplacementRecoversOnlyTheDurablySelectedFile() {
        for (write in 1..3) for (after in listOf(false, true)) inDirectory { dir ->
            val prefs = Preferences(initial)
            val old = writeCurrent(dir)
            val preview = candidate(dir)
            if (after) prefs.interruptAfter = write else prefs.interruptBefore = write
            assertThrows(InterruptedSave::class.java) {
                openStorage(dir, prefs).select(replacement, preview, false)
            }
            val changed = write > 2 || write == 2 && after
            assertSelection(if (changed) replacement else current, prefs.disk)
            val keep = if (changed) preview.destination else old
            assertTrue(keep.isFile)
            repeat(2) { assertTrue(openStorage(dir, prefs).prepareDownload()) }
            dir.assertFiles(keep.name)
        }
    }

    @Test fun failedQueueOrSelectionCommitRestoresOldChoiceAndCleansUp() {
        for (failures in listOf(setOf(1), setOf(2), setOf(2, 3))) inDirectory { dir ->
            val prefs = Preferences(initial, fail = failures)
            val old = writeCurrent(dir)
            val preview = candidate(dir)
            assertEquals(WallpaperChange.FAILED, openStorage(dir, prefs).select(replacement, preview, false))
            assertTrue(old.isFile)
            assertSelection(current, prefs.memory)
            assertSelection(current, prefs.disk)
            assertTrue(openStorage(dir, prefs).prepareDownload())
            dir.assertFiles(old.name)
        }
    }

    @Test fun failedDeletionBlocksAnotherDownloadUntilCleanupSucceeds() = inDirectory { dir ->
        val prefs = Preferences(initial)
        val old = File(dir, apple[0].file).apply { mkdir() }
        val blocker = File(old, "busy").apply { writeText("busy") }
        val preview = candidate(dir)
        val store = openStorage(dir, prefs)
        assertEquals(WallpaperChange.CLEANUP_PENDING, store.select(replacement, preview, false))
        assertEquals(replacement, prefs.disk["wp_light"])
        val restarted = openStorage(dir, prefs)
        val result = downloadVideoScene(apple[2].copy(url = "invalid"), File(dir, apple[2].file), AtomicBoolean(), restarted) {}
        assertEquals(SceneDownload.CLEANUP_FAILED, result)
        assertTrue(blocker.delete())
        assertTrue(restarted.prepareDownload())
        dir.assertFiles(preview.destination.name)
    }

    @Test fun failedQueueClearDoesNotRemoveNewSelectionOnRestart() = inDirectory { dir ->
        val prefs = Preferences(initial, fail = setOf(3))
        writeCurrent(dir)
        val preview = candidate(dir)
        assertEquals(WallpaperChange.CLEANUP_PENDING, openStorage(dir, prefs).select(replacement, preview, false))
        assertTrue(openStorage(dir, prefs).prepareDownload())
        assertEquals("candidate", preview.destination.readText())
        assertEquals(replacement, prefs.disk["wp_download"])
    }

    @Test fun failedRenameNeverChangesSelection() = inDirectory { dir ->
        val prefs = Preferences(initial)
        val old = writeCurrent(dir)
        val preview = candidate(dir)
        preview.discard()
        assertEquals(WallpaperChange.FAILED, openStorage(dir, prefs).select(replacement, preview, false))
        assertTrue(openStorage(dir, prefs).prepareDownload())
        assertEquals(current, prefs.disk["wp_light"])
        dir.assertFiles(old.name)
    }

    @Test fun repeatedReplacementsPreserveScreensaverAndPhoneFiles() = inDirectory { dir ->
        val prefs = Preferences(initial)
        val saved = File(dir, apple[2].file).apply { writeText("screensaver") }
        val upload = File(dir, "Video 1.mp4").apply { writeText("phone") }
        writeCurrent(dir)
        repeat(3) { i ->
            val next = File(dir, apple[(i + 1) % 2].file)
            val preview = ScenePreview(next).apply { file.writeText("candidate $i") }
            assertEquals(WallpaperChange.SAVED, openStorage(dir, prefs).select("video:${next.name}", preview, true))
            dir.assertFiles(next.name, saved.name, upload.name)
            assertEquals("candidate $i", next.readText())
        }
        val store = openStorage(dir, prefs)
        for (choice in listOf("video:${saved.name}", "video:${upload.name}", "plain:Soft white"))
            assertEquals(WallpaperChange.SAVED, store.select(choice, null, false))
        dir.assertFiles(saved.name, upload.name)
    }

    @Test fun lastAerialAndUnmarkedAppleDownloadsArePreserved() {
        for (owned in listOf(false, true)) for (active in listOf(false, true)) inDirectory { dir ->
            val prefs = Preferences(if (owned) initial else initial - "wp_download")
            val old = writeCurrent(dir)
            assertEquals(WallpaperChange.SAVED, openStorage(dir, prefs).select("plain:Soft white", null, active))
            assertEquals(!owned || active, old.exists())
        }
    }

    @Test fun staleQueueNeverRemovesSelectedOrNonCatalogueFiles() = inDirectory { dir ->
        val keep = setOf(apple[0].file, apple[1].file, "Video 1.mp4", "other.txt")
        keep.forEach { File(dir, it).writeText("preserve") }
        val prefs = Preferences(initial + mapOf("wp_scene_cleanup" to keep, "wp_dark" to replacement))
        assertTrue(openStorage(dir, prefs).prepareDownload())
        assertEquals(keep, dir.list()!!.toSet())
    }

    @Test fun reselectingAQueuedVideoCancelsItsRemovalAndRestoresOwnership() = inDirectory { dir ->
        val prefs = Preferences(initial + ("wp_scene_cleanup" to setOf(apple[1].file)))
        val old = writeCurrent(dir)
        val next = File(dir, apple[1].file).apply { writeText("restored") }
        val store = openStorage(dir, prefs)
        assertEquals(WallpaperChange.SAVED, store.select(replacement, null, false))
        assertTrue(store.prepareDownload())
        assertFalse(old.exists())
        assertEquals("restored", next.readText())
        assertEquals(replacement, prefs.disk["wp_download"])
        assertEquals(WallpaperChange.SAVED, store.select("plain:Soft white", null, false))
        assertFalse(next.exists())
    }

    @Test fun missingCachedFileCannotReplaceAnExistingWallpaper() = inDirectory { dir ->
        val prefs = Preferences(initial)
        val old = writeCurrent(dir)
        assertEquals(WallpaperChange.FAILED, openStorage(dir, prefs).select(replacement, null, false))
        assertEquals(initial, prefs.disk)
        assertTrue(old.isFile)
    }

    @Test fun repairedScreensaverFileKeepsItsOwnership() = inDirectory { dir ->
        val preview = candidate(dir)
        preview.destination.writeText("corrupted")
        val store = openStorage(dir)
        assertEquals(WallpaperChange.SAVED, store.select(replacement, preview, false))
        assertEquals(WallpaperChange.SAVED, store.select("plain:Soft white", null, false))
        assertEquals("candidate", preview.destination.readText())
    }

    @Test fun interruptedPartialFilesBlockNewDownloadsWhileUndeletable() = inDirectory { dir ->
        val preview = candidate(dir)
        val part = File(dir, preview.file.name + ".part").apply { mkdir() }
        val blocker = File(part, "busy").apply { writeText("busy") }
        val store = openStorage(dir)
        assertFalse(store.prepareDownload())
        assertFalse(preview.file.exists())
        assertTrue(blocker.delete())
        assertTrue(store.prepareDownload())
        dir.assertFiles()
    }

    @Test fun legacyNonAppleWallpaperIsRemovedAfterSuccessfulSaveOnly() = inDirectory { dir ->
        val old = File(dir, scenes.first().file).apply { writeText("nasa") }
        val legacy = mapOf("wp_light" to "video:${old.name}", "wp_dark" to "video:${old.name}")
        val store = openStorage(dir, Preferences(legacy, fail = setOf(1)))
        assertEquals(WallpaperChange.FAILED, store.select("plain:Soft white", null, false))
        assertTrue(old.isFile)
        assertEquals(WallpaperChange.SAVED, store.select("plain:Soft white", null, false))
        assertFalse(old.exists())
    }

    @Test fun restartOnlyCleansInterruptedCatalogueFiles() = inDirectory { dir ->
        val name = apple.first().file
        val keep = setOf(name, "Video 1.mp4", "other.part")
        (keep + listOf("$name.preview", "$name.part", "$name.preview.part")).forEach { File(dir, it).writeText("data") }
        clearInterruptedScenes(dir, scenes)
        assertEquals(keep, dir.list()!!.toSet())
    }
}
