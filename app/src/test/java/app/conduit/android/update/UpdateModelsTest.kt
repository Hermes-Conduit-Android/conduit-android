package app.conduit.android.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateModelsTest {

    @Test
    fun defaultRepoWatchesHermesConduitAndroid() {
        assertEquals("Hermes-Conduit-Android/conduit-android", UpdatePolicy.DEFAULT_REPO)
    }

    @Test
    fun semverParsesStandardAndPrereleaseTags() {
        assertEquals(SemanticVersion(0, 1, 1), SemanticVersion.parse("v0.1.1"))
        assertEquals(SemanticVersion(1, 2, 0), SemanticVersion.parse("V1.2"))
        assertEquals(
            SemanticVersion(0, 2, 0, listOf("rc", "1")),
            SemanticVersion.parse("v0.2.0-rc.1+build.42"),
        )
        assertNull(SemanticVersion.parse(""))
        assertNull(SemanticVersion.parse("nightly"))
        assertNull(SemanticVersion.parse("v0.2.0-beta..1"))
    }

    @Test
    fun semverOrderingFollowsSemver2Precedence() {
        val ordered = listOf(
            "0.1.0",
            "0.1.1",
            "0.2.0-alpha.1",
            "0.2.0-beta.2",
            "0.2.0-beta.10",
            "0.2.0-rc.1",
            "0.2.0",
            "1.0.0",
        ).map { SemanticVersion.parse(it)!! }

        for (i in 0 until ordered.lastIndex) {
            assertTrue(
                "Expected ${ordered[i]} < ${ordered[i + 1]}",
                ordered[i] < ordered[i + 1],
            )
        }
        assertEquals(0, SemanticVersion.parse("0.2.0+a")!!.compareTo(SemanticVersion.parse("v0.2.0+b")!!))
    }

    @Test
    fun prereleaseTagsWithoutADotCompareByTheirNumber() {
        fun v(tag: String) = SemanticVersion.parse(tag)!!
        assertTrue(v("v0.3.1-rc9") < v("v0.3.1-rc10"))
        assertTrue(v("v0.3.1-rc2") < v("v0.3.1-rc10"))
        assertTrue(v("v0.3.1-rc10") < v("v0.3.1"))
        assertTrue(v("v0.3.1-rc.9") < v("v0.3.1-rc.10"))
        assertTrue(v("v0.3.1-rc10") > v("v0.3.1-rc9"))
        // Different words, a word with no number, leading zeros and very long numbers.
        assertTrue(v("v0.3.1-beta2") < v("v0.3.1-rc1"))
        assertTrue(v("v0.3.1-rc") < v("v0.3.1-rc1"))
        assertTrue(v("v0.3.1-rc02") < v("v0.3.1-rc10"))
        assertTrue(v("v0.3.1-rc99999999999999999999") < v("v0.3.1-rc100000000000000000000"))
        // A mixed form: rc.3 is two identifiers (rc, 3), and a word sorts before the same word
        // with a number, so rc2 is newer than rc.3, as text comparison has it too.
        assertTrue(v("v0.3.1-rc2") > v("v0.3.1-rc.3"))
    }

    @Test
    fun nightlyPrereleaseOrderingMatchesTheReleaseChannel() {
        val ordered = listOf(
            "0.3.3-rc1",
            "0.3.3-rc1.20270103",
            "0.3.3-rc1.20270104",
            "0.3.3-rc2",
            "0.3.3",
            "0.3.4-nightly.20270105",
            "0.3.4-rc1",
        ).map { SemanticVersion.parse(it)!! }
        for (i in 0 until ordered.lastIndex) {
            assertTrue(
                "Expected ${ordered[i]} < ${ordered[i + 1]}",
                ordered[i] < ordered[i + 1],
            )
        }
    }

    @Test
    fun prereleaseComparisonIsATotalOrder() {
        val versions = listOf(
            "0.3.1-1", "0.3.1-2", "0.3.1-10", "0.3.1-alpha", "0.3.1-beta2", "0.3.1-beta10",
            "0.3.1-rc", "0.3.1-rc1", "0.3.1-rc2", "0.3.1-rc02", "0.3.1-rc9", "0.3.1-rc10",
            "0.3.1-rc.3", "0.3.1-rc.9", "0.3.1-rc.10", "0.3.1-rc10a",
            "0.3.1-rc99999999999999999999", "0.3.1-rc100000000000000000000", "0.3.1",
        ).map { SemanticVersion.parse(it)!! }
        for (a in versions) for (b in versions) {
            assertEquals("antisymmetric: $a and $b", Integer.signum(a.compareTo(b)), -Integer.signum(b.compareTo(a)))
            for (c in versions) {
                if (a <= b && b <= c) assertTrue("transitive: $a, $b, $c", a <= c)
            }
        }
    }

    @Test
    fun autoUpdateDefaultsOnUnlessDataSaverIsEnabled() {
        val defaults = UpdateSettingsValues()
        assertTrue(defaults.effectiveAutoUpdate(dataSaverEnabled = false))
        assertFalse(defaults.effectiveAutoUpdate(dataSaverEnabled = true))

        val explicitlyOn = UpdateSettingsValues(autoUpdatePreference = true)
        assertTrue(explicitlyOn.effectiveAutoUpdate(dataSaverEnabled = false))
        assertFalse(explicitlyOn.effectiveAutoUpdate(dataSaverEnabled = true))

        val explicitlyOff = UpdateSettingsValues(autoUpdatePreference = false)
        assertFalse(explicitlyOff.effectiveAutoUpdate(dataSaverEnabled = false))
        assertFalse(explicitlyOff.effectiveAutoUpdate(dataSaverEnabled = true))
    }

    @Test
    fun autoDownloadDecisionRespectsWifiOnlyAndDataSaver() {
        val defaultWifiOnly = UpdateSettingsValues(autoUpdatePreference = null, wifiOnly = true)
        val allowCellular = UpdateSettingsValues(autoUpdatePreference = true, wifiOnly = false)
        val disabled = UpdateSettingsValues(autoUpdatePreference = false, wifiOnly = false)

        val wifi = UpdateNetworkState(isOnline = true, isWifi = true, isUnmetered = true, isDataSaverEnabled = false)
        val meteredWifi = UpdateNetworkState(isOnline = true, isWifi = true, isUnmetered = false, isDataSaverEnabled = false)
        val cellular = UpdateNetworkState(isOnline = true, isWifi = false, isUnmetered = false, isDataSaverEnabled = false)
        val unmeteredCellular = UpdateNetworkState(isOnline = true, isWifi = false, isUnmetered = true, isDataSaverEnabled = false)
        val dataSaver = UpdateNetworkState(isOnline = true, isWifi = false, isUnmetered = false, isDataSaverEnabled = true)
        val meteredWifiDataSaver = UpdateNetworkState(isOnline = true, isWifi = true, isUnmetered = false, isDataSaverEnabled = true)
        val offline = UpdateNetworkState(isOnline = false, isWifi = false, isUnmetered = false, isDataSaverEnabled = false)

        assertEquals(AutoDownloadDecision.Allow, UpdatePolicy.autoDownloadDecision(defaultWifiOnly, wifi))
        assertEquals(
            AutoDownloadDecision.Deferred(AutoDownloadDeferredReason.METERED_WIFI),
            UpdatePolicy.autoDownloadDecision(defaultWifiOnly, meteredWifi),
        )
        assertEquals(AutoDownloadDecision.Allow, UpdatePolicy.autoDownloadDecision(allowCellular, meteredWifi))
        assertEquals(
            AutoDownloadDecision.Deferred(AutoDownloadDeferredReason.WAITING_FOR_WIFI),
            UpdatePolicy.autoDownloadDecision(defaultWifiOnly, cellular),
        )
        assertEquals(
            AutoDownloadDecision.Deferred(AutoDownloadDeferredReason.WAITING_FOR_WIFI),
            UpdatePolicy.autoDownloadDecision(defaultWifiOnly, unmeteredCellular),
        )
        assertEquals(AutoDownloadDecision.Allow, UpdatePolicy.autoDownloadDecision(allowCellular, cellular))
        assertEquals(
            AutoDownloadDecision.Deferred(AutoDownloadDeferredReason.DATA_SAVER),
            UpdatePolicy.autoDownloadDecision(defaultWifiOnly, dataSaver),
        )
        assertEquals(
            AutoDownloadDecision.Deferred(AutoDownloadDeferredReason.DATA_SAVER),
            UpdatePolicy.autoDownloadDecision(defaultWifiOnly, meteredWifiDataSaver),
        )
        assertEquals(AutoDownloadDecision.Disabled, UpdatePolicy.autoDownloadDecision(disabled, wifi))
        assertEquals(AutoDownloadDecision.Disabled, UpdatePolicy.autoDownloadDecision(disabled, meteredWifi))
        assertEquals(AutoDownloadDecision.Disabled, UpdatePolicy.autoDownloadDecision(disabled, dataSaver))
        assertEquals(AutoDownloadDecision.Disabled, UpdatePolicy.autoDownloadDecision(defaultWifiOnly, offline))
    }

    @Test
    fun periodicCheckIntervalEnforcesThrottle() {
        val interval = UpdatePolicy.PERIODIC_CHECK_INTERVAL_MS
        assertTrue(UpdatePolicy.shouldRunPeriodicCheck(lastCheckedAtMillis = 0L, nowMillis = 1_000L))
        assertFalse(UpdatePolicy.shouldRunPeriodicCheck(lastCheckedAtMillis = 10_000L, nowMillis = 10_000L + interval - 1L))
        assertTrue(UpdatePolicy.shouldRunPeriodicCheck(lastCheckedAtMillis = 10_000L, nowMillis = 10_000L + interval))
    }

    @Test
    fun checksumParsersHandleGitHubDigestAndSha256SumFile() {
        val hashA = "c662bec2bbeeb893b40b1fab2f7902af879aa69f75b115b0a085063d422d7e9b"
        val hashB = "eb85dba3b18991384cac6d680d04721a3dc7a16918d0ad6ca46daceacee6f0df"

        assertEquals(hashA, UpdateChecksums.parseDigestHeader("sha256:${hashA.uppercase()}"))
        assertNull(UpdateChecksums.parseDigestHeader("sha1:deadbeef"))
        assertNull(UpdateChecksums.parseDigestHeader("sha256:short"))

        val checksumsTxt = """
            $hashA  conduit-android-v0.1.1.apk
            $hashB *dist/conduit-android-v0.1.1.aab
        """.trimIndent()
        assertEquals(hashA, UpdateChecksums.parseChecksumsFile(checksumsTxt, "conduit-android-v0.1.1.apk"))
        assertEquals(hashB, UpdateChecksums.parseChecksumsFile(checksumsTxt, "conduit-android-v0.1.1.aab"))
        assertNull(UpdateChecksums.parseChecksumsFile(checksumsTxt, "other.apk"))
    }

    @Test
    fun urlPolicyAllowsOnlyHttpsGitHubHosts() {
        assertTrue(UpdateUrlPolicy.isAllowedDownloadUrl("https://github.com/Hermes-Conduit-Android/conduit-android/releases/download/v0.1.1/conduit-android-v0.1.1.apk"))
        assertTrue(UpdateUrlPolicy.isAllowedDownloadUrl("https://objects.githubusercontent.com/github-production-release-asset/123"))
        assertTrue(UpdateUrlPolicy.isAllowedDownloadUrl("https://release-assets.githubusercontent.com/asset.apk"))
        assertFalse(UpdateUrlPolicy.isAllowedDownloadUrl("http://github.com/Hermes-Conduit-Android/conduit-android/releases/download/v0.1.1/app.apk"))
        assertFalse(UpdateUrlPolicy.isAllowedDownloadUrl("https://evilgithub.com/app.apk"))
        assertFalse(UpdateUrlPolicy.isAllowedDownloadUrl("https://example.com/app.apk"))
    }

    @Test
    fun pendingUpdateStateDrivesBadgeVisibility() {
        val release = AppRelease(
            tagName = "v0.2.0",
            versionName = "0.2.0",
            version = SemanticVersion(0, 2, 0),
            title = "v0.2.0",
            notes = "",
            htmlUrl = "https://github.com/Hermes-Conduit-Android/conduit-android/releases/tag/v0.2.0",
            isPrerelease = false,
            apkAsset = ReleaseAsset("conduit-android-v0.2.0.apk", "https://github.com/x.apk", 1024L),
        )
        assertFalse(UpdateState.Idle.hasPendingUpdate())
        assertFalse(UpdateState.Checking.hasPendingUpdate())
        assertFalse(UpdateState.UpToDate(123L).hasPendingUpdate())
        assertFalse(UpdateState.Error("offline", release = null).hasPendingUpdate())
        assertTrue(UpdateState.Available(release).hasPendingUpdate())
        assertTrue(UpdateState.Downloading(release, 100L, 1000L).hasPendingUpdate())
        assertTrue(UpdateState.ReadyToInstall(release, "/cache/updates/a.apk").hasPendingUpdate())
        assertTrue(UpdateState.NeedsInstallPermission(release, "/cache/updates/a.apk").hasPendingUpdate())
        assertTrue(UpdateState.Error("failed", release = release).hasPendingUpdate())
    }
}
