package app.conduit.android.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class UpdateCacheTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun sweepDeletesInstalledOlderPartialAndUnknownFiles() {
        val cacheDir = tempFolder.newFolder("cache")
        val updatesDir = UpdateCache.updatesDir(cacheDir).apply { mkdirs() }

        val installed = File(updatesDir, UpdateCache.apkFileName(SemanticVersion(0, 1, 1))).apply { writeText("old") }
        val older = File(updatesDir, UpdateCache.apkFileName(SemanticVersion(0, 1, 0))).apply { writeText("older") }
        val olderNewer = File(updatesDir, UpdateCache.apkFileName(SemanticVersion(0, 2, 0))).apply { writeText("v0.2.0") }
        val newest = File(updatesDir, UpdateCache.apkFileName(SemanticVersion(0, 3, 0))).apply { writeText("v0.3.0") }
        val part = File(updatesDir, "conduit-update-0.4.0.apk.part").apply { writeText("partial") }
        val junk = File(updatesDir, "stray.bin").apply { writeText("junk") }

        UpdateCache.sweepStaleFiles(cacheDir, installedVersion = SemanticVersion(0, 1, 1))

        assertFalse(installed.exists())
        assertFalse(older.exists())
        assertFalse(olderNewer.exists())
        assertFalse(part.exists())
        assertFalse(junk.exists())
        assertTrue(newest.exists())
        assertEquals(newest, UpdateCache.findCachedApk(cacheDir, SemanticVersion(0, 3, 0)))
    }

    @Test
    fun sweepKeepsRc10OverRc9() {
        val cacheDir = tempFolder.newFolder("cache")
        val updatesDir = UpdateCache.updatesDir(cacheDir).apply { mkdirs() }

        val rc9 = File(updatesDir, UpdateCache.apkFileName(SemanticVersion.parse("0.3.1-rc9")!!)).apply { writeText("rc9") }
        val rc10 = File(updatesDir, UpdateCache.apkFileName(SemanticVersion.parse("0.3.1-rc10")!!)).apply { writeText("rc10") }

        UpdateCache.sweepStaleFiles(cacheDir, installedVersion = SemanticVersion.parse("0.3.1-rc8"))

        assertFalse(rc9.exists())
        assertTrue(rc10.exists())
    }

    @Test
    fun sweepRemovesCachedApkOnceAppUpdatesToThatVersion() {
        val cacheDir = tempFolder.newFolder("cache")
        val updatesDir = UpdateCache.updatesDir(cacheDir).apply { mkdirs() }

        val target = File(updatesDir, UpdateCache.apkFileName(SemanticVersion(0, 2, 0))).apply { writeText("apk") }
        assertNotNull(UpdateCache.findCachedApk(cacheDir, SemanticVersion(0, 2, 0)))

        UpdateCache.sweepStaleFiles(cacheDir, installedVersion = SemanticVersion(0, 2, 0))

        assertFalse(target.exists())
        assertNull(UpdateCache.findCachedApk(cacheDir, SemanticVersion(0, 2, 0)))
    }

    @Test
    fun clearAllDeletesEveryCachedUpdateFile() {
        val cacheDir = tempFolder.newFolder("cache")
        val updatesDir = UpdateCache.updatesDir(cacheDir).apply { mkdirs() }
        val file = File(updatesDir, UpdateCache.apkFileName(SemanticVersion(0, 5, 0))).apply { writeText("apk") }

        UpdateCache.clearAll(cacheDir)

        assertFalse(file.exists())
        assertEquals(0, updatesDir.listFiles()?.size ?: 0)
    }
}
