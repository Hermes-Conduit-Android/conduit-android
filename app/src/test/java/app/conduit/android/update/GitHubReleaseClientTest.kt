package app.conduit.android.update

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.Locale

class GitHubReleaseClientTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var client: GitHubReleaseClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = GitHubReleaseClient(
            http = OkHttpClient(),
            repo = "Hermes-Conduit-Android/conduit-android",
            apiBaseUrl = server.url("/").toString(),
            userAgent = "Conduit-Android/0.1.1",
            enforceGitHubHosts = false,
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun stableChannelFetchesLatestReleaseAndSendsConditionalEtag() = runTest {
        val apkUrl = server.url("/download/conduit-android-v0.2.0.apk").toString()
        val sumUrl = server.url("/download/checksums-sha256.txt").toString()
        val digest = sha256Hex("apk-bytes".toByteArray())

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("ETag", "\"etag-123\"")
                .setBody(
                    """
                    {
                      "tag_name": "v0.2.0",
                      "name": "Conduit v0.2.0",
                      "body": "Bug fixes and auto-updates.",
                      "html_url": "https://github.com/Hermes-Conduit-Android/conduit-android/releases/tag/v0.2.0",
                      "draft": false,
                      "prerelease": false,
                      "assets": [
                        {
                          "name": "conduit-android-v0.2.0.aab",
                          "browser_download_url": "${server.url("/download/app.aab")}",
                          "size": 100
                        },
                        {
                          "name": "conduit-android-v0.2.0.apk",
                          "browser_download_url": "$apkUrl",
                          "size": 9,
                          "digest": "sha256:$digest"
                        },
                        {
                          "name": "checksums-sha256.txt",
                          "browser_download_url": "$sumUrl",
                          "size": 90
                        }
                      ]
                    }
                    """.trimIndent(),
                ),
        )

        val result = client.fetchLatestRelease(UpdateChannel.STABLE, etag = "\"old-etag\"")
        val request = server.takeRequest()
        assertEquals("/repos/Hermes-Conduit-Android/conduit-android/releases/latest", request.path)
        assertEquals("\"old-etag\"", request.getHeader("If-None-Match"))

        val fetched = result as ReleaseFetchResult.Fetched
        assertEquals("\"etag-123\"", fetched.etag)
        val release = fetched.release
        assertNotNull(release)
        assertEquals("0.2.0", release!!.versionName)
        assertEquals(SemanticVersion(0, 2, 0), release.version)
        assertEquals("conduit-android-v0.2.0.apk", release.apkAsset.name)
        assertEquals(digest, release.apkAsset.sha256Digest)
        assertEquals("checksums-sha256.txt", release.checksumAsset?.name)
    }

    @Test
    fun notModifiedReturnsNotModifiedResult() = runTest {
        server.enqueue(MockResponse().setResponseCode(304))
        val result = client.fetchLatestRelease(UpdateChannel.STABLE, etag = "\"etag-123\"")
        assertEquals(ReleaseFetchResult.NotModified, result)
    }

    @Test
    fun prereleaseChannelPicksHighestNonDraftSemverAcrossPrereleaseAndStable() = runTest {
        val apk1 = server.url("/dl/v0.2.0-rc.1.apk").toString()
        val apk2 = server.url("/dl/v0.2.0-rc.2.apk").toString()
        val apkDraft = server.url("/dl/v9.9.9.apk").toString()

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    [
                      {
                        "tag_name": "v9.9.9",
                        "draft": true,
                        "prerelease": true,
                        "assets": [{ "name": "conduit-android-v9.9.9.apk", "browser_download_url": "$apkDraft", "size": 10 }]
                      },
                      {
                        "tag_name": "v0.2.0-rc.1",
                        "draft": false,
                        "prerelease": true,
                        "assets": [{ "name": "conduit-android-v0.2.0-rc.1.apk", "browser_download_url": "$apk1", "size": 10 }]
                      },
                      {
                        "tag_name": "v0.2.0-rc.2",
                        "draft": false,
                        "prerelease": true,
                        "assets": [{ "name": "conduit-android-v0.2.0-rc.2.apk", "browser_download_url": "$apk2", "size": 10 }]
                      }
                    ]
                    """.trimIndent(),
                ),
        )

        val result = client.fetchLatestRelease(UpdateChannel.PRERELEASE) as ReleaseFetchResult.Fetched
        val request = server.takeRequest()
        assertEquals("/repos/Hermes-Conduit-Android/conduit-android/releases?per_page=20", request.path)
        assertEquals("0.2.0-rc.2", result.release?.versionName)
        assertTrue(result.release?.isPrerelease == true)
    }

    @Test
    fun prereleaseChannelPicksRc10OverRc9() = runTest {
        val apk9 = server.url("/dl/v0.3.1-rc9.apk").toString()
        val apk10 = server.url("/dl/v0.3.1-rc10.apk").toString()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    [
                      {
                        "tag_name": "v0.3.1-rc9",
                        "draft": false,
                        "prerelease": true,
                        "assets": [{ "name": "conduit-android-v0.3.1-rc9.apk", "browser_download_url": "$apk9", "size": 10 }]
                      },
                      {
                        "tag_name": "v0.3.1-rc10",
                        "draft": false,
                        "prerelease": true,
                        "assets": [{ "name": "conduit-android-v0.3.1-rc10.apk", "browser_download_url": "$apk10", "size": 10 }]
                      }
                    ]
                    """.trimIndent(),
                ),
        )

        val result = client.fetchLatestRelease(UpdateChannel.PRERELEASE) as ReleaseFetchResult.Fetched
        assertEquals("0.3.1-rc10", result.release?.versionName)
    }

    @Test
    fun downloadApkVerifiesSha256AndClearsPreviousCachedFiles() = runTest {
        val payload = ByteArray(128 * 1024) { (it % 251).toByte() }
        val expectedHash = sha256Hex(payload)
        val apkUrl = server.url("/download/conduit-android-v0.2.0.apk").toString()
        val sumUrl = server.url("/download/checksums-sha256.txt").toString()

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("$expectedHash  conduit-android-v0.2.0.apk\n"),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(payload)),
        )

        val release = AppRelease(
            tagName = "v0.2.0",
            versionName = "0.2.0",
            version = SemanticVersion(0, 2, 0),
            title = "v0.2.0",
            notes = "",
            htmlUrl = "https://github.com/Hermes-Conduit-Android/conduit-android/releases/tag/v0.2.0",
            isPrerelease = false,
            apkAsset = ReleaseAsset("conduit-android-v0.2.0.apk", apkUrl, payload.size.toLong(), expectedHash),
            checksumAsset = ReleaseAsset("checksums-sha256.txt", sumUrl, 100L),
        )

        val cacheDir = tempFolder.newFolder("cache")
        val oldFile = File(UpdateCache.updatesDir(cacheDir).apply { mkdirs() }, "conduit-update-0.1.0.apk")
            .apply { writeText("old-apk") }

        val resolvedHash = client.resolveExpectedSha256(release)
        assertEquals(expectedHash, resolvedHash)

        var lastDownloaded = 0L
        val downloadedFile = client.downloadApk(release, cacheDir, resolvedHash) { down, _ ->
            lastDownloaded = down
        }

        assertFalse(oldFile.exists())
        assertTrue(downloadedFile.isFile)
        assertEquals(payload.size.toLong(), downloadedFile.length())
        assertEquals(payload.size.toLong(), lastDownloaded)
    }

    @Test
    fun downloadApkDeletesPartialFileOnChecksumMismatch() = runTest {
        val payload = "tampered-apk-content".toByteArray()
        val wrongHash = "0".repeat(64)
        val apkUrl = server.url("/download/conduit-android-v0.2.0.apk").toString()

        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(payload)))

        val release = AppRelease(
            tagName = "v0.2.0",
            versionName = "0.2.0",
            version = SemanticVersion(0, 2, 0),
            title = "v0.2.0",
            notes = "",
            htmlUrl = "https://github.com/Hermes-Conduit-Android/conduit-android/releases/tag/v0.2.0",
            isPrerelease = false,
            apkAsset = ReleaseAsset("conduit-android-v0.2.0.apk", apkUrl, payload.size.toLong(), wrongHash),
        )

        val cacheDir = tempFolder.newFolder("cache")
        var failedWithSecurity = false
        try {
            client.downloadApk(release, cacheDir, expectedSha256 = wrongHash)
        } catch (_: SecurityException) {
            failedWithSecurity = true
        }

        assertTrue(failedWithSecurity)
        assertEquals(0, UpdateCache.updatesDir(cacheDir).listFiles()?.size ?: 0)
    }

    @Test
    fun productionHostEnforcementRejectsNonGitHubAssets() = runTest {
        val strictClient = GitHubReleaseClient(
            http = OkHttpClient(),
            repo = "Hermes-Conduit-Android/conduit-android",
            apiBaseUrl = server.url("/").toString(),
            enforceGitHubHosts = true,
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "tag_name": "v0.2.0",
                      "draft": false,
                      "prerelease": false,
                      "assets": [
                        {
                          "name": "conduit-android-v0.2.0.apk",
                          "browser_download_url": "https://evil.example.com/conduit-android-v0.2.0.apk",
                          "size": 100
                        }
                      ]
                    }
                    """.trimIndent(),
                ),
        )

        val fetched = strictClient.fetchLatestRelease(UpdateChannel.STABLE) as ReleaseFetchResult.Fetched
        assertNull(fetched.release)
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(Locale.ROOT, it) }
}
