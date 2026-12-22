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

    @Test fun cancelledOrFailedPreviewLeavesCurrentWallpaperIntact() = inDirectory { dir ->
        val old = File(dir, apple[0].file).apply { writeText("current") }
        val next = File(dir, apple[1].file)
        val preview = ScenePreview(next)
        preview.file.writeText("candidate")
        assertFalse(next.exists())
        assertTrue(preview.discard())
        assertFalse(preview.accept())
        assertEquals("current", old.readText())
        assertEquals(listOf(old.name), dir.list()!!.toList())
    }

    private class InterruptedSave : RuntimeException()

    // Like SharedPreferencesImpl, update memory before attempting the persistent write.
    private class Preferences(initial: Map<String, Any>) {
        var disk = initial
        var memory = initial
        var writes = 0
        var fail = emptySet<Int>()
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
                        if (writes !in fail) disk = memory
                        if (writes == interruptAfter) throw InterruptedSave()
                        writes !in fail
                    }
                    else -> error(call.name)
                }
            }
        }
    }

    private val current = "video:${apple[0].file}"
    private val replacement = "video:${apple[1].file}"
    private val initial = mapOf("wp_light" to current, "wp_dark" to current, "wp_download" to current)

    private fun candidate(dir: File) = ScenePreview(File(dir, apple[1].file)).apply { file.writeText("candidate") }

    @Test fun interruptedReplacementRecoversOnlyTheDurablySelectedFile() {
        for (write in 1..3) for (after in listOf(false, true)) inDirectory { dir ->
            val prefs = Preferences(initial)
            val old = File(dir, apple[0].file).apply { writeText("old") }
            val preview = candidate(dir)
            if (after) prefs.interruptAfter = write else prefs.interruptBefore = write
            assertThrows(InterruptedSave::class.java) {
                SceneStorage(dir, scenes, prefs.open()).select(replacement, preview, false)
            }
            val changed = write > 2 || write == 2 && after
            val selected = if (changed) replacement else current
            for (key in initial.keys) assertEquals(selected, prefs.disk[key])
            val keep = if (changed) preview.destination else old
            assertTrue(keep.isFile)
            repeat(2) { assertTrue(SceneStorage(dir, scenes, prefs.open()).prepareDownload()) }
            assertEquals(listOf(keep.name), dir.list()!!.toList())
        }
    }

    @Test fun failedQueueOrSelectionCommitRestoresOldChoiceAndCleansUp() {
        for (failures in listOf(setOf(1), setOf(2), setOf(2, 3))) inDirectory { dir ->
            val prefs = Preferences(initial).apply { fail = failures }
            val old = File(dir, apple[0].file).apply { writeText("old") }
            val preview = candidate(dir)
            assertEquals(WallpaperChange.FAILED, SceneStorage(dir, scenes, prefs.open()).select(replacement, preview, false))
            assertTrue(old.isFile)
            for (key in initial.keys) {
                assertEquals(current, prefs.memory[key])
                assertEquals(current, prefs.disk[key])
            }
            assertTrue(SceneStorage(dir, scenes, prefs.open()).prepareDownload())
            assertEquals(listOf(old.name), dir.list()!!.toList())
        }
    }

    @Test fun failedDeletionBlocksAnotherDownloadUntilCleanupSucceeds() = inDirectory { dir ->
        val prefs = Preferences(initial)
        val old = File(dir, apple[0].file).apply { mkdir() }
        val blocker = File(old, "busy").apply { writeText("busy") }
        val preview = candidate(dir)
        val store = SceneStorage(dir, scenes, prefs.open())
        assertEquals(WallpaperChange.CLEANUP_PENDING, store.select(replacement, preview, false))
        assertEquals(replacement, prefs.disk["wp_light"])
        val restarted = SceneStorage(dir, scenes, prefs.open())
        val result = downloadVideoScene(apple[2].copy(url = "invalid"), File(dir, apple[2].file), AtomicBoolean(), restarted) {}
        assertEquals(SceneDownload.CLEANUP_FAILED, result)
        assertTrue(blocker.delete())
        assertTrue(restarted.prepareDownload())
        assertEquals(listOf(preview.destination.name), dir.list()!!.toList())
    }

    @Test fun failedQueueClearDoesNotRemoveNewSelectionOnRestart() = inDirectory { dir ->
        val prefs = Preferences(initial).apply { fail = setOf(3) }
        File(dir, apple[0].file).writeText("old")
        val preview = candidate(dir)
        assertEquals(WallpaperChange.CLEANUP_PENDING, SceneStorage(dir, scenes, prefs.open()).select(replacement, preview, false))
        assertTrue(SceneStorage(dir, scenes, prefs.open()).prepareDownload())
        assertEquals("candidate", preview.destination.readText())
        assertEquals(replacement, prefs.disk["wp_download"])
    }

    @Test fun failedRenameNeverChangesSelection() = inDirectory { dir ->
        val prefs = Preferences(initial)
        File(dir, apple[0].file).writeText("old")
        val preview = candidate(dir)
        preview.discard()
        assertEquals(WallpaperChange.FAILED, SceneStorage(dir, scenes, prefs.open()).select(replacement, preview, false))
        assertTrue(SceneStorage(dir, scenes, prefs.open()).prepareDownload())
        assertEquals(current, prefs.disk["wp_light"])
        assertEquals(listOf(apple[0].file), dir.list()!!.toList())
    }

    @Test fun repeatedReplacementsPreserveScreensaverAndPhoneFiles() = inDirectory { dir ->
        val prefs = Preferences(initial)
        val saved = File(dir, apple[2].file).apply { writeText("screensaver") }
        val upload = File(dir, "Video 1.mp4").apply { writeText("phone") }
        File(dir, apple[0].file).writeText("old")
        repeat(30) { i ->
            val next = File(dir, apple[(i + 1) % 2].file)
            val preview = ScenePreview(next).apply { file.writeText("candidate $i") }
            val store = SceneStorage(dir, scenes, prefs.open())
            assertEquals(WallpaperChange.SAVED, store.select("video:${next.name}", preview, true))
            assertEquals(setOf(next.name, saved.name, upload.name), dir.list()!!.toSet())
            assertEquals("candidate $i", next.readText())
        }
        val store = SceneStorage(dir, scenes, prefs.open())
        for (choice in listOf("video:${saved.name}", "video:${upload.name}", "plain:Soft white"))
            assertEquals(WallpaperChange.SAVED, store.select(choice, null, false))
        assertEquals(setOf(saved.name, upload.name), dir.list()!!.toSet())
    }

    @Test fun lastAerialAndUnmarkedAppleDownloadsArePreserved() {
        for (owned in listOf(false, true)) for (active in listOf(false, true)) inDirectory { dir ->
            val prefs = Preferences(if (owned) initial else initial - "wp_download")
            val old = File(dir, apple[0].file).apply { writeText("old") }
            assertEquals(WallpaperChange.SAVED, SceneStorage(dir, scenes, prefs.open()).select("plain:Soft white", null, active))
            assertEquals(!owned || active, old.exists())
        }
    }

    @Test fun staleQueueNeverRemovesSelectedOrNonCatalogueFiles() = inDirectory { dir ->
        val keep = setOf(apple[0].file, apple[1].file, "Video 1.mp4", "other.txt")
        keep.forEach { File(dir, it).writeText("preserve") }
        val prefs = Preferences(initial + mapOf("wp_scene_cleanup" to keep, "wp_dark" to replacement))
        assertTrue(SceneStorage(dir, scenes, prefs.open()).prepareDownload())
        assertEquals(keep, dir.list()!!.toSet())
    }

    @Test fun reselectingAQueuedVideoCancelsItsRemovalAndRestoresOwnership() = inDirectory { dir ->
        val prefs = Preferences(initial + ("wp_scene_cleanup" to setOf(apple[1].file)))
        val old = File(dir, apple[0].file).apply { writeText("old") }
        val next = File(dir, apple[1].file).apply { writeText("restored") }
        val store = SceneStorage(dir, scenes, prefs.open())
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
        val old = File(dir, apple[0].file).apply { writeText("old") }
        assertEquals(WallpaperChange.FAILED, SceneStorage(dir, scenes, prefs.open()).select(replacement, null, false))
        assertEquals(initial, prefs.disk)
        assertTrue(old.isFile)
    }

    @Test fun repairedScreensaverFileKeepsItsOwnership() = inDirectory { dir ->
        val prefs = Preferences(initial)
        val preview = candidate(dir)
        preview.destination.writeText("corrupted")
        val store = SceneStorage(dir, scenes, prefs.open())
        assertEquals(WallpaperChange.SAVED, store.select(replacement, preview, false))
        assertEquals(WallpaperChange.SAVED, store.select("plain:Soft white", null, false))
        assertEquals("candidate", preview.destination.readText())
    }

    @Test fun interruptedPartialFilesBlockNewDownloadsWhileUndeletable() = inDirectory { dir ->
        val prefs = Preferences(initial)
        val preview = candidate(dir)
        val part = File(dir, preview.file.name + ".part").apply { mkdir() }
        val blocker = File(part, "busy").apply { writeText("busy") }
        val store = SceneStorage(dir, scenes, prefs.open())
        assertFalse(store.prepareDownload())
        assertFalse(preview.file.exists())
        assertTrue(blocker.delete())
        assertTrue(store.prepareDownload())
        assertTrue(dir.list()!!.isEmpty())
    }

    @Test fun legacyNonAppleWallpaperIsRemovedAfterSuccessfulSaveOnly() = inDirectory { dir ->
        val old = File(dir, scenes.first().file).apply { writeText("nasa") }
        val legacy = mapOf("wp_light" to "video:${old.name}", "wp_dark" to "video:${old.name}")
        val prefs = Preferences(legacy).apply { fail = setOf(1) }
        val store = SceneStorage(dir, scenes, prefs.open())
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
