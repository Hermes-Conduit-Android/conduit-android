package app.conduit.android.update

import java.net.URI
import java.util.Locale

/** Which GitHub Releases stream the updater watches. */
enum class UpdateChannel(val storageKey: String) {
    STABLE("stable"),
    PRERELEASE("prerelease"),
    ;

    companion object {
        fun fromStored(value: String?): UpdateChannel =
            entries.firstOrNull { it.storageKey.equals(value, ignoreCase = true) } ?: STABLE
    }
}

/**
 * Saved update preferences on this device.
 *
 * [autoUpdatePreference] is nullable so that when the user has never explicitly toggled
 * auto-updates, the effective default follows the device's Data Saver state (on by default,
 * off whenever Data Saver is enabled).
 */
data class UpdateSettingsValues(
    val autoUpdatePreference: Boolean? = null,
    val wifiOnly: Boolean = true,
    val channel: UpdateChannel = UpdateChannel.STABLE,
) {
    /**
     * Effective auto-update state: always off while Android Data Saver is enabled;
     * otherwise honors the user's toggle and defaults to on.
     */
    fun effectiveAutoUpdate(dataSaverEnabled: Boolean): Boolean =
        if (dataSaverEnabled) false else (autoUpdatePreference ?: true)
}

/** Snapshot of device connectivity properties relevant to app updates. */
data class UpdateNetworkState(
    val isOnline: Boolean = true,
    val isWifi: Boolean = false,
    val isUnmetered: Boolean = isWifi,
    val isDataSaverEnabled: Boolean = false,
)

/** Why an automatic background download was not started even though an update exists. */
enum class AutoDownloadDeferredReason {
    DATA_SAVER,
    WAITING_FOR_WIFI,
    METERED_WIFI,
}

/** Decision returned by [UpdatePolicy.autoDownloadDecision]. */
sealed interface AutoDownloadDecision {
    data object Allow : AutoDownloadDecision
    data object Disabled : AutoDownloadDecision
    data class Deferred(val reason: AutoDownloadDeferredReason) : AutoDownloadDecision
}

/**
 * Pure SemVer 2.0 version parser and comparator.
 *
 * Accepts optional leading `v`/`V`, two- or three-part numeric cores (`0.1.1`, `1.2`),
 * optional dot-separated pre-release identifiers (`0.2.0-rc.1`), and optional build metadata
 * (`+...`, ignored in precedence comparisons per SemVer 2.0). A pre-release identifier that ends
 * a word with a number and no dot (`0.3.1-rc2`) compares by that number, as the project's tags
 * are written; see [comparePreReleaseWords].
 */
data class SemanticVersion(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val prerelease: List<String> = emptyList(),
) : Comparable<SemanticVersion> {

    val isPrerelease: Boolean get() = prerelease.isNotEmpty()

    override fun compareTo(other: SemanticVersion): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        if (patch != other.patch) return patch.compareTo(other.patch)

        // SemVer 2.0 §11.3: a normal version has higher precedence than a pre-release version.
        val selfPre = prerelease
        val otherPre = other.prerelease
        if (selfPre.isEmpty() && otherPre.isEmpty()) return 0
        if (selfPre.isEmpty()) return 1
        if (otherPre.isEmpty()) return -1

        val count = minOf(selfPre.size, otherPre.size)
        for (i in 0 until count) {
            val a = selfPre[i]
            val b = otherPre[i]
            if (a == b) continue
            val aNum = a.toLongOrNull()
            val bNum = b.toLongOrNull()
            return when {
                aNum != null && bNum != null -> aNum.compareTo(bNum)
                aNum != null -> -1 // Numeric identifiers always have lower precedence than non-numeric.
                bNum != null -> 1
                else -> comparePreReleaseWords(a, b)
            }
        }
        return selfPre.size.compareTo(otherPre.size)
    }

    override fun toString(): String = buildString {
        append("$major.$minor.$patch")
        if (prerelease.isNotEmpty()) {
            append('-')
            append(prerelease.joinToString("."))
        }
    }

    companion object {
        /**
         * Compares two non-numeric pre-release identifiers.
         *
         * SemVer 2.0 compares them as text, which sorts `rc10` before `rc9`. This project's tags
         * end a word with a number and no dot (`v0.3.1-rc2`, not `rc.2`), so two identifiers that
         * are the same word followed by digits compare by that number instead. That departs from
         * strict SemVer on purpose.
         *
         * The order stays total: identifiers are compared by their word, then by whether they
         * carry a number at the end, then by that number (as digit strings, so a long one can't
         * overflow), then as text.
         */
        private fun comparePreReleaseWords(a: String, b: String): Int {
            val (aWord, aDigits) = splitWordAndNumber(a)
            val (bWord, bDigits) = splitWordAndNumber(b)
            val byWord = aWord.compareTo(bWord)
            if (byWord != 0) return byWord
            if (aDigits != null && bDigits != null) {
                val byNumber = compareDigits(aDigits, bDigits)
                if (byNumber != 0) return byNumber
            } else if (aDigits != null || bDigits != null) {
                // A word on its own sorts before the same word with a number, as text does.
                return if (aDigits == null) -1 else 1
            }
            return a.compareTo(b)
        }

        /** The word before the trailing digits of [s], and those digits (leading zeros kept), or null. */
        private fun splitWordAndNumber(s: String): Pair<String, String?> {
            var end = s.length
            while (end > 0 && s[end - 1] in '0'..'9') end--
            return if (end == s.length) s to null else s.substring(0, end) to s.substring(end)
        }

        /** Compares two digit strings as numbers, by length and then as text, without parsing them. */
        private fun compareDigits(a: String, b: String): Int {
            val an = a.trimStart('0')
            val bn = b.trimStart('0')
            if (an.length != bn.length) return an.length.compareTo(bn.length)
            return an.compareTo(bn)
        }

        private val SEMVER_REGEX = Regex(
            """^[vV]?(\d+)\.(\d+)(?:\.(\d+))?(?:-([0-9A-Za-z.-]+))?(?:\+[0-9A-Za-z.-]+)?$""",
        )

        fun parse(raw: String?): SemanticVersion? {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            val match = SEMVER_REGEX.matchEntire(trimmed) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val minor = match.groupValues[2].toIntOrNull() ?: return null
            val patch = match.groupValues[3].ifEmpty { "0" }.toIntOrNull() ?: return null
            val preRaw = match.groupValues[4]
            val pre = if (preRaw.isEmpty()) {
                emptyList()
            } else {
                val parts = preRaw.split('.')
                if (parts.any { it.isEmpty() }) return null
                parts
            }
            return SemanticVersion(major, minor, patch, pre)
        }
    }
}

/** One downloadable file attached to a GitHub release. */
data class ReleaseAsset(
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long,
    val sha256Digest: String? = null,
)

/** A GitHub release that ships an installable Android APK. */
data class AppRelease(
    val tagName: String,
    val versionName: String,
    val version: SemanticVersion,
    val title: String,
    val notes: String,
    val htmlUrl: String,
    val isPrerelease: Boolean,
    val publishedAt: String? = null,
    val apkAsset: ReleaseAsset,
    val checksumAsset: ReleaseAsset? = null,
)

/** Live state of the app updater, observed by the bottom nav badge, Settings banner, and Updates screen. */
sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class UpToDate(val checkedAtMillis: Long) : UpdateState
    data class Available(
        val release: AppRelease,
        val deferredReason: AutoDownloadDeferredReason? = null,
    ) : UpdateState

    data class Downloading(
        val release: AppRelease,
        val bytesDownloaded: Long,
        val totalBytes: Long,
    ) : UpdateState {
        val progress: Float?
            get() = if (totalBytes > 0L) {
                (bytesDownloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
            } else {
                null
            }
    }

    data class ReadyToInstall(
        val release: AppRelease,
        val apkPath: String,
    ) : UpdateState

    data class NeedsInstallPermission(
        val release: AppRelease,
        val apkPath: String,
    ) : UpdateState

    data class Error(
        val message: String,
        val release: AppRelease? = null,
    ) : UpdateState
}

/** Whether [UpdateState] represents a pending update that has not yet been installed. */
fun UpdateState.hasPendingUpdate(): Boolean = when (this) {
    is UpdateState.Available,
    is UpdateState.Downloading,
    is UpdateState.ReadyToInstall,
    is UpdateState.NeedsInstallPermission,
    -> true

    is UpdateState.Error -> release != null
    UpdateState.Idle,
    UpdateState.Checking,
    is UpdateState.UpToDate,
    -> false
}

/** SHA-256 parsing helpers for `checksums-sha256.txt` and GitHub's asset `digest` field. */
object UpdateChecksums {
    private val HEX_64 = Regex("^[0-9a-fA-F]{64}$")
    private val CHECKSUM_LINE = Regex("""^([0-9a-fA-F]{64})\s+\*?(.+)$""")

    /** Parses GitHub's `"sha256:<64-hex>"` asset digest string, or returns null if absent/invalid. */
    fun parseDigestHeader(digest: String?): String? {
        val raw = digest?.trim().orEmpty()
        if (!raw.startsWith("sha256:", ignoreCase = true)) return null
        val hex = raw.substring("sha256:".length).trim()
        return if (HEX_64.matches(hex)) hex.lowercase(Locale.ROOT) else null
    }

    /** Extracts the SHA-256 hex digest matching [targetFileName] from a `sha256sum` file. */
    fun parseChecksumsFile(content: String, targetFileName: String): String? {
        val wanted = targetFileName.trim()
        if (wanted.isEmpty()) return null
        for (rawLine in content.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val match = CHECKSUM_LINE.matchEntire(line) ?: continue
            val hash = match.groupValues[1]
            val name = match.groupValues[2].trim().substringAfterLast('/')
            if (name == wanted) return hash.lowercase(Locale.ROOT)
        }
        return null
    }
}

/** Host & transport allowlist for GitHub API and release asset downloads. */
object UpdateUrlPolicy {
    private val ALLOWED_EXACT_HOSTS = setOf(
        "github.com",
        "api.github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
    )

    /** Release assets and metadata may only be fetched over HTTPS from GitHub hosts. */
    fun isAllowedDownloadUrl(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        return host in ALLOWED_EXACT_HOSTS || host.endsWith(".githubusercontent.com")
    }
}

/** Pure policy rules for periodic checks and automatic background downloads. */
object UpdatePolicy {
    const val DEFAULT_REPO = "Hermes-Conduit-Android/conduit-android"
    const val PERIODIC_CHECK_INTERVAL_MS: Long = 6L * 60L * 60L * 1000L

    /** Whether enough time has elapsed since the previous check for a background check on app open. */
    fun shouldRunPeriodicCheck(
        lastCheckedAtMillis: Long,
        nowMillis: Long,
        minIntervalMillis: Long = PERIODIC_CHECK_INTERVAL_MS,
    ): Boolean {
        if (lastCheckedAtMillis <= 0L) return true
        return (nowMillis - lastCheckedAtMillis) >= minIntervalMillis
    }

    /** Decides whether an available update should begin downloading automatically. */
    fun autoDownloadDecision(
        settings: UpdateSettingsValues,
        network: UpdateNetworkState,
    ): AutoDownloadDecision {
        if (!network.isOnline) return AutoDownloadDecision.Disabled
        if (network.isDataSaverEnabled) {
            return if (settings.autoUpdatePreference == false) {
                AutoDownloadDecision.Disabled
            } else {
                AutoDownloadDecision.Deferred(AutoDownloadDeferredReason.DATA_SAVER)
            }
        }
        if (!settings.effectiveAutoUpdate(dataSaverEnabled = false)) {
            return AutoDownloadDecision.Disabled
        }
        if (settings.wifiOnly) {
            if (!network.isWifi) {
                return AutoDownloadDecision.Deferred(AutoDownloadDeferredReason.WAITING_FOR_WIFI)
            }
            if (!network.isUnmetered) {
                return AutoDownloadDecision.Deferred(AutoDownloadDeferredReason.METERED_WIFI)
            }
        }
        return AutoDownloadDecision.Allow
    }

    /** Returns true when [candidate] is strictly newer than [installed]. */
    fun isNewer(installed: SemanticVersion, candidate: SemanticVersion): Boolean =
        candidate > installed
}
