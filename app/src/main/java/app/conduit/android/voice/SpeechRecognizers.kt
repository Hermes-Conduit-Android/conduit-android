package app.conduit.android.voice

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.util.Locale

/** One way to make a [SpeechRecognizer], with a name for the log. */
class RecognizerMaker(val name: String, val make: () -> SpeechRecognizer)

/**
 * Tuning for Android [RecognizerIntent.ACTION_RECOGNIZE_SPEECH] extras.
 * Pure Kotlin so silence windows and partial-result rules unit-test on the JVM.
 */
enum class SpeechRecognizerProfile(
    val partialResults: Boolean,
    val completeSilenceMillis: Long,
    val possiblyCompleteSilenceMillis: Long,
    val minimumLengthMillis: Long,
    val formattingStrategy: String? = RecognizerIntent.FORMATTING_OPTIMIZE_LATENCY,
    val segmentedSessionExtra: String? = RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
) {
    /** Continuous composer dictation: generous silence windows and segmented results so pauses don't clip speech. */
    Dictation(true, 10_000L, 6_000L, 10_000L),

    /** Hands-free voice turn (assistant overlay & Classic call): low-latency single-utterance endpointing. */
    VoiceTurn(true, 1_200L, 900L, 1_500L, segmentedSessionExtra = null),

    /** Push-to-talk Classic live voice turn: stays open across pauses until the button is released. */
    VoiceTurnManual(true, 60_000L, 60_000L, 60_000L, segmentedSessionExtra = RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS),

    /** Foreground wake listener: 25 s segmented window recycled by WakeController before expiry. */
    Wake(true, 25_000L, 25_000L, 25_000L, formattingStrategy = null, segmentedSessionExtra = RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS);

    val enableFormatting: Boolean get() = formattingStrategy != null
}

/** Minimal seam over [AudioManager] stream mute controls so [SpeechCueSuppressor] unit-tests on the JVM. */
interface AudioStreamController {
    fun isStreamMuted(stream: Int): Boolean
    fun streamVolume(stream: Int): Int
    fun muteStream(stream: Int)
    fun unmuteStream(stream: Int)
}

/** Production [AudioStreamController] backed by Android's [AudioManager] (flags = 0, no volume HUD). */
class AndroidAudioStreamController(private val audioManager: AudioManager) : AudioStreamController {
    override fun isStreamMuted(stream: Int): Boolean = audioManager.isStreamMute(stream)
    override fun streamVolume(stream: Int): Int = audioManager.getStreamVolume(stream)
    override fun muteStream(stream: Int) {
        audioManager.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, 0)
    }
    override fun unmuteStream(stream: Int) {
        audioManager.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, 0)
    }
}

/**
 * Process-wide reference-counted audio cue mute gate shared across dictation,
 * Classic voice turns, and wake-phrase listening so overlapping stop-chime tails
 * and restarts never prematurely unmute each other.
 */
internal class SpeechCueGate(
    private val audio: AudioStreamController?,
    private val streams: List<Int> = SpeechCueSuppressor.DEFAULT_STREAMS,
) {
    private val mutedStreams = LinkedHashSet<Int>()
    private var activeLeases = 0

    @Synchronized
    fun acquire() {
        val controller = audio ?: return
        activeLeases++
        if (activeLeases > 1) return
        for (stream in streams) {
            val alreadySilent = runCatching {
                controller.isStreamMuted(stream) || controller.streamVolume(stream) <= 0
            }.getOrDefault(true)
            if (alreadySilent) continue
            if (runCatching { controller.muteStream(stream) }.isSuccess) {
                mutedStreams.add(stream)
            }
        }
    }

    @Synchronized
    fun release() {
        val controller = audio ?: run {
            activeLeases = 0
            mutedStreams.clear()
            return
        }
        if (activeLeases <= 0) {
            activeLeases = 0
            return
        }
        activeLeases--
        if (activeLeases > 0) return
        val toRestore = mutedStreams.toList()
        mutedStreams.clear()
        for (stream in toRestore) {
            runCatching { controller.unmuteStream(stream) }
        }
    }
}

/**
 * Suppresses Android [SpeechRecognizer] listening/stop earcons during composer
 * dictation, half-duplex Classic voice turns, and wake-phrase listening,
 * guaranteeing every muted stream is restored once all active leases and
 * post-teardown stop-chime tails finish.
 *
 * Android's system speech services (Google App / Speech Services / Samsung Voice Input)
 * play start and stop chimes on `STREAM_MUSIC`, `STREAM_NOTIFICATION`, `STREAM_SYSTEM`,
 * or `STREAM_DTMF` with no public API to disable them. `STREAM_VOICE_CALL`, `STREAM_RING`,
 * and `STREAM_ALARM` are never touched so active calls, ringer/vibrate state, and alarms
 * are never disrupted.
 *
 * Safety invariants:
 * - Streams already muted or at volume 0 are skipped so a silent phone is never unmuted.
 * - Per-stream `SecurityException` (e.g. Do Not Disturb blocking notification/system
 *   stream adjustments) is caught individually so `STREAM_MUSIC` is still muted cleanly.
 * - [suppress] and [restore] are strictly idempotent per suppressor via [isSuppressed].
 * - Production instances created via [forContext] share a reference-counted [SpeechCueGate]
 *   so one recognizer finishing never unmutes streams while another is listening or in its
 *   stop-chime tail.
 * - Only streams actually muted by the gate are unmuted when the last lease releases.
 */
class SpeechCueSuppressor internal constructor(
    private val gate: SpeechCueGate,
) {
    constructor(
        audio: AudioStreamController?,
        streams: List<Int> = DEFAULT_STREAMS,
    ) : this(SpeechCueGate(audio, streams))

    @Volatile
    var isSuppressed: Boolean = false
        private set

    fun suppress() {
        synchronized(this) {
            if (isSuppressed) return
            isSuppressed = true
        }
        gate.acquire()
    }

    fun restore() {
        synchronized(this) {
            if (!isSuppressed) return
            isSuppressed = false
        }
        gate.release()
    }

    companion object {
        // Mute notification/system first: Android's AudioService updates STREAM_MUSIC across
        // all output devices/aliases asynchronously (~100 ms), which can otherwise delay
        // STREAM_NOTIFICATION muting past a recognizer's immediate start/stop earcon.
        val DEFAULT_STREAMS: List<Int> = listOf(
            AudioManager.STREAM_NOTIFICATION,
            AudioManager.STREAM_SYSTEM,
            AudioManager.STREAM_MUSIC,
            AudioManager.STREAM_DTMF,
        )

        @Volatile
        private var sharedGate: SpeechCueGate? = null

        private fun sharedGateFor(context: Context): SpeechCueGate {
            sharedGate?.let { return it }
            return synchronized(this) {
                sharedGate?.let { return it }
                val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                SpeechCueGate(audioManager?.let(::AndroidAudioStreamController), DEFAULT_STREAMS)
                    .also { sharedGate = it }
            }
        }

        fun forContext(context: Context): SpeechCueSuppressor =
            SpeechCueSuppressor(sharedGateFor(context))
    }
}

internal const val VOICE_LOG_TAG = "ConduitVoice"

/**
 * Pure policy for [VoiceListener] errors (issue #229): distinguishes user silence
 * from a broken recognizer that fails before ready-for-speech or immediately after.
 */
object RecognizerFallback {
    const val IMMEDIATE_FAILURE_WINDOW_MS = 500L

    enum class Kind { NoMatchOrTimeout, Audio, Busy, Other }
    enum class Action { PartialOrSilence, RetrySameMaker, TryNextMaker, FailMicrophone }

    fun action(
        kind: Kind,
        sinceReadyMs: Long?,
        heardWords: Boolean,
        busyRetried: Boolean = false,
        turnReleased: Boolean = false,
    ): Action {
        if (turnReleased) return Action.PartialOrSilence
        return when (kind) {
            Kind.NoMatchOrTimeout ->
                if (!heardWords && (sinceReadyMs == null || sinceReadyMs < IMMEDIATE_FAILURE_WINDOW_MS)) Action.TryNextMaker
                else Action.PartialOrSilence
            Kind.Audio -> if (!heardWords) Action.TryNextMaker else Action.FailMicrophone
            Kind.Busy -> if (heardWords) Action.FailMicrophone else if (busyRetried) Action.TryNextMaker else Action.RetrySameMaker
            Kind.Other -> if (!heardWords) Action.TryNextMaker else Action.PartialOrSilence
        }
    }
}

/**
 * The speech recognizers this phone can offer, best first: the system's default
 * (when it is not Conduit's own proxy), preferred installed services (such as Google App),
 * the on-device recognizer (API 31+), then fallback services (`com.google.android.as` and
 * `com.google.android.tts`). Keeping preferred services ahead of on-device avoids Android 16
 * `AiAiSpeechRecognitionService` pipe stalls even when Conduit is the default assistant.
 */
object SpeechRecognizers {
    /**
     * Whether a recognizer that failed should hand over to the next one: only
     * when nothing was heard yet, and only while the phone has another.
     */
    fun canTryNext(makerIndex: Int, makerCount: Int, heardWords: Boolean): Boolean =
        !heardWords && makerIndex + 1 < makerCount

    /** For this process only: reset on the next launch, which may have a new language too. */
    @Volatile
    private var unusable = false

    /** True once every recognizer failed before any words here: the next dictation goes to Hermes. */
    fun androidUnusable(): Boolean = unusable

    fun rememberAndroidUnusable() { unusable = true }

    fun buildIntent(
        context: Context,
        profile: SpeechRecognizerProfile,
        words: List<String>,
        languageTag: String = Locale.getDefault().toLanguageTag(),
        sdkInt: Int = Build.VERSION.SDK_INT,
        silenceMillis: Long? = null,
    ): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, profile.partialResults)
        // The phone's language: a recognizer can only answer in languages it has.
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageTag)
        putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.applicationContext.packageName)
        // Google's RecognitionService reads these silence/length extras via getIntExtra (passing Long drops them).
        putExtra(
            RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
            (silenceMillis ?: profile.completeSilenceMillis).toInt(),
        )
        putExtra(
            RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
            (silenceMillis ?: profile.possiblyCompleteSilenceMillis).toInt(),
        )
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, profile.minimumLengthMillis.toInt())
        // API 33+: custom words, low-latency formatting/punctuation, and optional segmented sessions.
        if (Build.VERSION.SDK_INT >= 33 && sdkInt >= 33) {
            if (words.isNotEmpty()) putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, ArrayList(words))
            profile.formattingStrategy?.let { putExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING, it) }
            profile.segmentedSessionExtra?.let { putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, it) }
        }
    }

    /** One installed recognition service, as needed by the makers chain and the proxy guard. */
    data class RecognizerService(val packageName: String, val className: String)

    /** True when the system default recognition service is Conduit's own proxy (never recurse). */
    fun isOwnRecognitionSetting(voiceRecognitionSetting: String?, ownPackage: String): Boolean =
        voiceRecognitionSetting?.trim()?.substringBefore('/')?.trim()
            ?.equals(ownPackage, ignoreCase = true) == true

    /** The system default is skipped when `voice_recognition_service` names this package. */
    fun shouldOfferSystemDefault(voiceRecognitionSetting: String?, ownPackage: String): Boolean =
        !isOwnRecognitionSetting(voiceRecognitionSetting, ownPackage)

    private fun parseSettingComponent(value: String?): RecognizerService? {
        val trimmed = value?.trim().orEmpty()
        val slash = trimmed.indexOf('/')
        if (slash <= 0) return null
        val pkg = trimmed.substring(0, slash).trim()
        val cls = trimmed.substring(slash + 1).trim().let { if (it.startsWith('.')) pkg + it else it }
        return if (pkg.isEmpty() || cls.isEmpty()) null else RecognizerService(pkg, cls)
    }

    /**
     * Explicit recognition services in priority order: the configured default (when it is
     * not Conduit), Google App, other services, then Android System Intelligence and Google TTS
     * (whose default routes are often broken). Never includes [ownPackage].
     */
    fun otherRecognitionServices(
        installed: List<RecognizerService>,
        ownPackage: String,
        voiceRecognitionSetting: String? = null,
    ): List<RecognizerService> {
        val configured = parseSettingComponent(voiceRecognitionSetting)
        return installed
            .filter { it.packageName != ownPackage }
            .sortedBy { service ->
                when {
                    configured != null && service.packageName == configured.packageName &&
                        service.className == configured.className -> 0
                    service.packageName == "com.google.android.googlequicksearchbox" -> 1
                    service.packageName == "com.google.android.as" -> 3
                    service.packageName == "com.google.android.tts" -> 4
                    else -> 2
                }
            }
    }

    private fun voiceRecognitionSetting(context: Context): String? =
        runCatching {
            Settings.Secure.getString(context.applicationContext.contentResolver, "voice_recognition_service")
        }.getOrNull()

    /** Whether a recognizer other than Conduit's own proxy is installed for mini apps to use. */
    fun hasOtherService(context: Context): Boolean =
        otherRecognitionServices(installedServices(context), context.packageName).isNotEmpty()

    internal sealed interface MakerSpec {
        data object SystemDefault : MakerSpec
        data object OnDevice : MakerSpec
        data class Explicit(val service: RecognizerService) : MakerSpec
    }

    private val deferredPackages = setOf("com.google.android.as", "com.google.android.tts")

    private fun installedServices(app: Context): List<RecognizerService> = runCatching {
        app.packageManager.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
            .mapNotNull { it.serviceInfo }.map { RecognizerService(it.packageName, it.name) }.distinct()
    }.getOrDefault(emptyList())

    /** Places preferred explicit services (e.g. Google App) ahead of [MakerSpec.OnDevice] to avoid AiAi stalls. */
    internal fun makerPlan(
        hasRecognition: Boolean,
        hasOnDevice: Boolean,
        installed: List<RecognizerService>,
        ownPackage: String,
        voiceRecognitionSetting: String?,
    ): List<MakerSpec> {
        val offerDefault = hasRecognition && shouldOfferSystemDefault(voiceRecognitionSetting, ownPackage)
        val configured = if (offerDefault) parseSettingComponent(voiceRecognitionSetting) else null
        val (fallback, preferred) = otherRecognitionServices(installed, ownPackage, voiceRecognitionSetting)
            .filterNot { it == configured }.partition { it.packageName in deferredPackages }
        return buildList {
            if (offerDefault) add(MakerSpec.SystemDefault)
            preferred.forEach { add(MakerSpec.Explicit(it)) }
            if (hasOnDevice) add(MakerSpec.OnDevice)
            fallback.forEach { add(MakerSpec.Explicit(it)) }
        }
    }

    const val EXTRA_UNSTABLE_TEXT = "android.speech.extra.UNSTABLE_TEXT"

    private val wordSplitRegex = Regex("[^\\p{L}\\p{N}']+")
    private val unspacedScripts = setOf(
        Character.UnicodeScript.HAN,
        Character.UnicodeScript.HIRAGANA,
        Character.UnicodeScript.KATAKANA,
        Character.UnicodeScript.THAI,
    )

    internal fun normalizedWords(text: String): List<String> =
        text.lowercase(Locale.ROOT).split(wordSplitRegex).filter(String::isNotEmpty)

    /** Top finalized hypothesis from `onResults` or `onSegmentResults`, preferring a punctuated twin when present. */
    fun extractFinalText(results: Bundle?): String =
        pickFormattedHypothesis(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty())

    /** Picks the top hypothesis, or a same-word candidate in [candidates] with richer punctuation. */
    fun pickFormattedHypothesis(candidates: List<String>): String {
        val trimmed = candidates.map(String::trim).filter(String::isNotEmpty)
        val top = trimmed.firstOrNull() ?: return ""
        val topWords = normalizedWords(top)
        return trimmed.filter { normalizedWords(it) == topWords }
            .maxByOrNull(DictationFormatter::punctuationScore) ?: top
    }

    /** Live partial hypothesis combining stabilized `RESULTS_RECOGNITION` with Google's `UNSTABLE_TEXT` tail. */
    fun extractPartialText(partialResults: Bundle?): String = mergePartialText(
        partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty(),
        partialResults?.getStringArrayList(EXTRA_UNSTABLE_TEXT)?.firstOrNull().orEmpty(),
    )

    /** Joins stabilized partial text with its unstable tail without duplicating overlapping prefixes. */
    fun mergePartialText(stable: String, unstable: String): String {
        val left = stable.trim()
        val right = unstable.trim()
        return when {
            left.isEmpty() -> right
            right.isEmpty() -> left
            right.startsWith(left, ignoreCase = true) && (right.length == left.length || !right[left.length].isLetterOrDigit()) -> right
            left.endsWith(right, ignoreCase = true) && (left.length == right.length || left[left.length - right.length - 1].isWhitespace()) -> left
            needsSpaceBetween(left.last(), right.first()) -> "$left $right"
            else -> "$left$right"
        }
    }

    private fun needsSpaceBetween(before: Char, after: Char): Boolean =
        after !in ",.!?;:)]}…'’" && before !in "([{'’" &&
            !(Character.UnicodeScript.of(before.code) in unspacedScripts && Character.UnicodeScript.of(after.code) in unspacedScripts)
    fun makers(context: Context): List<RecognizerMaker> {
        val app = context.applicationContext
        val setting = voiceRecognitionSetting(app)
        val hasRecognition = runCatching { SpeechRecognizer.isRecognitionAvailable(app) }.getOrDefault(false)
        val hasOnDevice = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(app) }.getOrDefault(false)
        return makerPlan(hasRecognition, hasOnDevice, installedServices(app), app.packageName, setting).mapNotNull { spec ->
            when (spec) {
                MakerSpec.SystemDefault -> RecognizerMaker("system default") { SpeechRecognizer.createSpeechRecognizer(app) }
                MakerSpec.OnDevice -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    RecognizerMaker("on-device") { SpeechRecognizer.createOnDeviceSpeechRecognizer(app) }
                } else null
                is MakerSpec.Explicit -> ComponentName(spec.service.packageName, spec.service.className).let { c ->
                    RecognizerMaker(c.flattenToShortString()) { SpeechRecognizer.createSpeechRecognizer(app, c) }
                }
            }
        }
    }

    /** The highest-priority other recognition service for [ConduitRecognitionService] to proxy, or null. */
    internal fun delegateTarget(context: Context): RecognizerService? =
        otherRecognitionServices(installedServices(context.applicationContext), context.applicationContext.packageName, voiceRecognitionSetting(context.applicationContext)).firstOrNull()
}
