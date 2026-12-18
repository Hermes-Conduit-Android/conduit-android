package app.conduit.android.voice

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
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
) {
    /** Continuous composer dictation: generous silence windows so mid-sentence pauses don't clip words. */
    Dictation(
        partialResults = true,
        completeSilenceMillis = 3_500L,
        possiblyCompleteSilenceMillis = 2_500L,
        minimumLengthMillis = 5_000L,
    ),

    /** Hands-free Classic live voice turn: responsive end-of-turn without clipping natural phrases. */
    VoiceTurn(
        partialResults = true,
        completeSilenceMillis = 1_800L,
        possiblyCompleteSilenceMillis = 1_500L,
        minimumLengthMillis = 5_000L,
    ),

    /** Push-to-talk Classic live voice turn: stays open until the button is released. */
    VoiceTurnManual(
        partialResults = true,
        completeSilenceMillis = 60_000L,
        possiblyCompleteSilenceMillis = 60_000L,
        minimumLengthMillis = 60_000L,
    ),

    /** Foreground wake listener: 25 s segmented window recycled by WakeController before expiry. */
    Wake(
        partialResults = true,
        completeSilenceMillis = 25_000L,
        possiblyCompleteSilenceMillis = 25_000L,
        minimumLengthMillis = 25_000L,
    ),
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
 * The speech recognizers this phone can offer, best first: the system's default, the
 * on-device recognizer (API 31+), then every other installed service. Preferring the
 * system default avoids Android 16 `AiAiSpeechRecognitionService` pipe stalls.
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
    ): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, profile.partialResults)
        // The phone's language: a recognizer can only answer in languages it has.
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageTag)
        putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.applicationContext.packageName)
        // Google's RecognitionService reads these silence/length extras via getIntExtra (passing Long drops them).
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, profile.completeSilenceMillis.toInt())
        putExtra(
            RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
            profile.possiblyCompleteSilenceMillis.toInt(),
        )
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, profile.minimumLengthMillis.toInt())
        // The person's own words, as iOS' contextual strings (API 33+).
        if (Build.VERSION.SDK_INT >= 33 && words.isNotEmpty()) {
            putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, ArrayList(words))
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

    private fun otherInstalled(app: Context, setting: String? = voiceRecognitionSetting(app)): List<RecognizerService> {
        val installed = runCatching {
            app.packageManager
                .queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
                .mapNotNull { it.serviceInfo }
                .map { RecognizerService(it.packageName, it.name) }
                .distinct()
        }.getOrDefault(emptyList())
        return otherRecognitionServices(installed, app.packageName, setting)
    }

    fun makers(context: Context): List<RecognizerMaker> {
        val app = context.applicationContext
        val list = mutableListOf<RecognizerMaker>()
        val setting = voiceRecognitionSetting(app)
        val hasRecognition = runCatching { SpeechRecognizer.isRecognitionAvailable(app) }.getOrDefault(false)
        if (hasRecognition && shouldOfferSystemDefault(setting, app.packageName)) {
            list += RecognizerMaker("system default") { SpeechRecognizer.createSpeechRecognizer(app) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(app) }.getOrDefault(false)
        ) {
            list += RecognizerMaker("on-device") { SpeechRecognizer.createOnDeviceSpeechRecognizer(app) }
        }
        for (service in otherInstalled(app, setting)) {
            val component = ComponentName(service.packageName, service.className)
            list += RecognizerMaker(component.flattenToShortString()) {
                SpeechRecognizer.createSpeechRecognizer(app, component)
            }
        }
        return list
    }

    /** The highest-priority other recognition service for [ConduitRecognitionService] to proxy, or null. */
    internal fun delegateTarget(context: Context): RecognizerService? =
        otherInstalled(context.applicationContext).firstOrNull()
}
