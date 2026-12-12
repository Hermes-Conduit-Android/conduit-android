package app.conduit.android.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * One curated Edge TTS voice in the picker (iOS has no Edge voice catalog:
 * `HermesVoiceConfigurationService` edits `tts.edge.voice` as a free-text
 * Voice ID field, HermesVoiceConfigurationService.swift:1106, whose
 * default is `en-US-AriaNeural`; the host's current value
 * `zh-TW-HsiaoChenNeural` is first here for the same reason).
 */
data class EdgeSpeakingVoice(
    val id: String,
    val name: String,
    /** The locale/gender line under the name, drawn translated (`tr(descriptor)`). */
    val descriptor: String,
    /**
     * What the preview speaks in this voice: a short greeting in the
     * voice's own language only (catalog literal, not a `tr()` UI string),
     * so a candidate is always heard in its native tongue.
     */
    val sample: String,
)

/** The Edge voices the picker offers, and Hermes' own default among them. */
object EdgeSpeakingVoices {
    const val DEFAULT_VOICE_ID = "en-US-AriaNeural"

    // Every id below was synthesis-verified 2026-12-12 on the Hermes host
    // (edge_tts in the Hermes venv): this catalog's zh long sentence (94
    // chars, Traditional) + an English control per voice, male candidates
    // also transcribe-back checked with faster-whisper (small + large-v3).
    // zh-TW-YunJheNeural is LISTED as Male/General but fails every synth
    // attempt with NoAudioReceived — do not re-add it blindly; the phone
    // silently fell back to its female on-device voice when it was picked.
    val catalog: List<EdgeSpeakingVoice> = listOf(
        EdgeSpeakingVoice("zh-TW-HsiaoChenNeural", "HsiaoChen", "Female · Taiwan", "你好，這就是我的聲音。"),
        EdgeSpeakingVoice("zh-CN-YunxiNeural", "Yunxi", "Male · Mainland China", "你好，這就是我的聲音。"),
        EdgeSpeakingVoice("zh-CN-XiaoxiaoNeural", "Xiaoxiao", "Female · Mainland China", "你好，這就是我的聲音。"),
        EdgeSpeakingVoice("zh-CN-YunjianNeural", "Yunjian", "Male · Mainland China", "你好，這就是我的聲音。"),
        EdgeSpeakingVoice("en-US-AriaNeural", "Aria", "Female · United States", "Hello, this is my voice."),
        EdgeSpeakingVoice("en-US-GuyNeural", "Guy", "Male · United States", "Hello, this is my voice."),
        EdgeSpeakingVoice("en-GB-SoniaNeural", "Sonia", "Female · United Kingdom", "Hello, this is my voice."),
        EdgeSpeakingVoice("ja-JP-NanamiNeural", "Nanami", "Female · Japan", "こんにちは！これが私の声です。"),
        EdgeSpeakingVoice("ko-KR-SunHiNeural", "SunHi", "Female · Korea", "안녕하세요, 제 목소리는 이렇습니다."),
    )

    fun byId(id: String): EdgeSpeakingVoice? = catalog.firstOrNull { it.id == id }
}

/**
 * One profile's Hermes speech (`tts`) config as the picker reads it:
 * the provider it names, its Edge voice, and — for a non-Edge provider —
 * that provider's own `voice` when the config carries one (e.g.
 * `tts.gemini.voice`). Blank or non-string values read as unset.
 */
data class SpeakingVoiceConfig(
    /** `tts.provider`, trimmed; null when the profile sets none. */
    val provider: String?,
    /** `tts.edge.voice`, trimmed; null when unset. */
    val edgeVoice: String?,
    /** `tts.<provider>.voice` for a non-Edge provider; null when unreadable. */
    val providerVoice: String?,
) {
    /**
     * Whether picking an Edge voice applies. An unset provider is Hermes'
     * Edge default (iOS parser: `nestedString(config, "tts.provider") ?? "edge"`,
     * HermesVoiceConfigurationService.swift:935).
     */
    val isEdgeProvider: Boolean
        get() = provider == null || provider.equals(EDGE_PROVIDER, ignoreCase = true)

    /** The Edge voice in force: the configured one, else Hermes' default. */
    val edgeSelectionId: String
        get() = edgeVoice ?: EdgeSpeakingVoices.DEFAULT_VOICE_ID

    companion object {
        const val EDGE_PROVIDER = "edge"

        fun parse(config: JsonObject): SpeakingVoiceConfig {
            val tts = config["tts"] as? JsonObject
            val provider = tts?.str("provider")?.trim()?.takeIf { it.isNotEmpty() }
            val edgeVoice = (tts?.get("edge") as? JsonObject)?.str("voice")?.trim()?.takeIf { it.isNotEmpty() }
            val providerVoice = if (provider != null && !provider.equals(EDGE_PROVIDER, ignoreCase = true)) {
                val section = tts[provider] as? JsonObject
                    ?: tts[provider.lowercase()] as? JsonObject
                section?.str("voice")?.trim()?.takeIf { it.isNotEmpty() }
            } else {
                null
            }
            return SpeakingVoiceConfig(provider, edgeVoice, providerVoice)
        }

        /**
         * [config] with `tts.provider` set to Edge and `tts.edge.voice` to
         * [voiceId], keeping every other key (other providers' sections and
         * sub-keys included): the change the queued write puts back whole,
         * as iOS' `writeValue` does (HermesVoiceConfigurationService.swift:532-538).
         */
        fun withEdgeVoice(config: JsonObject, voiceId: String): JsonObject {
            val tts = (config["tts"] as? JsonObject)?.toMutableMap() ?: mutableMapOf()
            tts["provider"] = JsonPrimitive(EDGE_PROVIDER)
            val edge = (tts["edge"] as? JsonObject)?.toMutableMap() ?: mutableMapOf()
            edge["voice"] = JsonPrimitive(voiceId)
            tts["edge"] = JsonObject(edge)
            val out = config.toMutableMap()
            out["tts"] = JsonObject(tts)
            return JsonObject(out)
        }
    }
}

/**
 * Synthesizes [text] in [profile]'s saved Hermes voice and plays it to
 * completion (cancellation stops playback). The host has no per-call
 * voice override for Edge (`POST /api/audio/speak` takes only `text`
 * under the profile's saved config; the tts tool's per-call `voice_id`
 * is ElevenLabs-only), so a preview is only ever of a voice Hermes
 * already holds for that profile — the picker saves first, then plays.
 */
interface VoicePreviewer {
    suspend fun preview(profile: String, text: String)
}

/** The host reads and the one Edge-voice write the picker needs, for one profile. */
interface SpeakingVoiceBackend {
    suspend fun load(profile: String): SpeakingVoiceConfig

    /** Writes [voiceId] as the profile's Edge voice and re-reads the config it landed in. */
    suspend fun pick(profile: String, voiceId: String): SpeakingVoiceConfig
}

/**
 * The picker over [ProfileConfigApi]: a read is `GET /api/config`, and a
 * pick rides the same write queue as every other config save — a fresh
 * read, the `tts` section changed, and the whole config `PUT /api/config
 * {config, profile}` back (the queued de-facto deep-merge iOS uses; a
 * bare partial PUT would race other saves). The confirmed config is
 * re-read after the write, so a pick is only ever shown once Hermes
 * holds it.
 */
class SpeakingVoiceApi(private val config: ProfileConfigApi) : SpeakingVoiceBackend {

    override suspend fun load(profile: String): SpeakingVoiceConfig =
        SpeakingVoiceConfig.parse(config.readConfig(profile))

    override suspend fun pick(profile: String, voiceId: String): SpeakingVoiceConfig {
        config.update(profile) { cfg -> SpeakingVoiceConfig.withEdgeVoice(cfg, voiceId) }
        return load(profile)
    }
}

/**
 * The state behind Settings > Voice's speaking-voice picker, after
 * `CallsSettingsModel`, widened from one profile to every bot: the picker
 * names a target bot (defaulting to the active profile) and each bot's
 * voice is its own `tts.edge.voice` in its own profile config, read and
 * written under that profile's name. State is kept per profile — loading,
 * a failed read, a save in flight and a refused pick never leak across
 * bots — and switching the target re-reads that bot's config. A pick
 * only becomes the shown selection once the re-read confirms it; a write
 * Hermes refuses (or answers with a different voice) leaves the previous
 * voice shown, with its profile's `saveFailed` set — never a change that
 * didn't save (iOS `writeValue`'s snapshot rule, :540-547).
 */
class SpeakingVoiceModel(
    private val scope: CoroutineScope,
    private val backend: SpeakingVoiceBackend,
    private val previewer: VoicePreviewer,
    /** The bot the picker opens on: the active profile the caller named. */
    private val initialProfile: String,
    /**
     * The host's bot roster (`connection.profiles()`, ordered by the
     * caller): every bot whose speaking voice can be set here. A roster
     * that can't be read falls back to [initialProfile] alone.
     */
    private val loadProfiles: suspend () -> List<String>,
) {
    /** One bot's slice of the picker, kept apart from every other bot's. */
    data class ProfileState(
        /** True until this profile's first read ends (and while a re-read is out). */
        val loading: Boolean = true,
        /** The last read failed (host down, older Hermes): picks stay disabled. */
        val loadFailed: Boolean = false,
        /** The config Hermes last confirmed for this profile; null until one lands. */
        val config: SpeakingVoiceConfig? = null,
        /** The voice whose write is out for this profile, if any. */
        val savingVoiceId: String? = null,
        /** The last pick for this profile didn't land: its confirmed voice is shown. */
        val saveFailed: Boolean = false,
        /** The voice whose sample is being synthesized/played for this profile, if any. */
        val previewingVoiceId: String? = null,
        /**
         * The last preview for this profile couldn't be played. Kept apart
         * from [saveFailed]: the voice is saved and stays selected; only
         * the sample failed.
         */
        val previewFailed: Boolean = false,
    ) {
        val canPick: Boolean
            get() = config?.isEdgeProvider == true && savingVoiceId == null && !loadFailed

        /**
         * The Edge voice this bot has explicitly saved; null while Edge is
         * not the provider or no voice was ever written (Hermes' default
         * is in force then, but nothing is shown selected and picking any
         * voice — the default included — writes it explicitly).
         */
        val selectedVoiceId: String?
            get() = config?.takeIf { it.isEdgeProvider }?.edgeVoice
    }

    data class State(
        /** The bots the selector offers; the active profile alone until the roster lands. */
        val profiles: List<String> = emptyList(),
        /** The bot the picker is showing and would write. */
        val selectedProfile: String = "",
        /** True when the roster couldn't be read and only the active profile is offered. */
        val rosterFallback: Boolean = false,
        val byProfile: Map<String, ProfileState> = emptyMap(),
    ) {
        /** The selected bot's slice (a fresh loading slice until its first read). */
        val profileState: ProfileState
            get() = byProfile[selectedProfile] ?: ProfileState()

        val canPick: Boolean get() = profileState.canPick
        val selectedVoiceId: String? get() = profileState.selectedVoiceId
    }

    private val _state = MutableStateFlow(
        State(profiles = listOf(initialProfile), selectedProfile = initialProfile),
    )
    val state: StateFlow<State> = _state.asStateFlow()

    /** The one preview in flight, whichever bot it is for; null between previews. */
    private var previewJob: Job? = null

    /** The bot [previewJob] is playing for, so stopping clears its slice. */
    private var previewProfile: String? = null

    /**
     * Monotonic preview token: bumping it (on every start and stop) makes
     * any completion a cancelled preview reports stale, so a sample
     * finished after a bot switch or stop never touches state again.
     */
    private var previewToken = 0L

    /**
     * Reads the roster, then the selected bot's config. When the roster
     * can't be read the picker stays usable for the active profile alone.
     */
    fun load() {
        scope.launch {
            val profiles = try {
                val roster = loadProfiles()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                when {
                    roster.isEmpty() -> listOf(initialProfile) to true
                    roster.any { it.equals(_state.value.selectedProfile, ignoreCase = true) } -> roster to false
                    else -> listOf(_state.value.selectedProfile) + roster to false
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                listOf(_state.value.selectedProfile) to true
            }
            _state.update { it.copy(profiles = profiles.first, rosterFallback = profiles.second) }
            loadProfile(_state.value.selectedProfile)
        }
    }

    /** Shows [profile]'s bot and re-reads its config; its own state is untouched by others'. */
    fun select(profile: String) {
        val current = _state.value
        if (profile == current.selectedProfile) return
        if (profile !in current.profiles) return
        stopPreview()
        _state.update { it.copy(selectedProfile = profile) }
        loadProfile(profile)
    }

    /** Stops any preview in flight (bot switch, Speaks-with change, leaving the screen). */
    fun stopPreview() {
        previewToken++
        previewJob?.cancel()
        previewJob = null
        previewProfile?.let { profile -> updateProfile(profile) { it.copy(previewingVoiceId = null) } }
        previewProfile = null
    }

    /**
     * Plays the sample in [profile]'s saved voice, replacing any preview
     * in flight. A failure marks only that profile's `previewFailed`;
     * the saved selection is untouched.
     */
    private fun startPreview(profile: String, voiceId: String) {
        stopPreview()
        val sample = EdgeSpeakingVoices.byId(voiceId)?.sample ?: return
        val token = ++previewToken
        previewProfile = profile
        updateProfile(profile) { it.copy(previewingVoiceId = voiceId, previewFailed = false) }
        previewJob = scope.launch {
            try {
                previewer.preview(profile, sample)
                if (token == previewToken) {
                    updateProfile(profile) { it.copy(previewingVoiceId = null) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (token == previewToken) {
                    updateProfile(profile) { it.copy(previewingVoiceId = null, previewFailed = true) }
                }
            }
        }
    }

    /** Re-reads the selected bot's config (the load-error banner's Check). */
    fun retry() = loadProfile(_state.value.selectedProfile)

    private fun loadProfile(profile: String) {
        updateProfile(profile) { it.copy(loading = true, loadFailed = false) }
        scope.launch {
            try {
                val loaded = backend.load(profile)
                updateProfile(profile) { it.copy(loading = false, config = loaded) }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                updateProfile(profile) { it.copy(loading = false, loadFailed = true) }
            }
        }
    }

    /**
     * Picks [voiceId] for the selected bot only; only the re-read Hermes
     * answers moves that bot's selection to it, and only then is the
     * sample played in the new voice (the host cannot synthesize an
     * unsaved voice). Tapping the already-saved voice replays its sample
     * without writing anything. A pick still in flight when the user
     * switches bots lands on the bot it was made for — its preview does
     * not (the bot switch stops it, token-guarded).
     */
    fun pick(voiceId: String) {
        val target = _state.value.selectedProfile
        val slice = _state.value.profileState
        if (!slice.canPick) return
        if (EdgeSpeakingVoices.byId(voiceId) == null) return
        if (voiceId == slice.selectedVoiceId) {
            startPreview(target, voiceId)
            return
        }
        stopPreview()
        updateProfile(target) { it.copy(savingVoiceId = voiceId, saveFailed = false) }
        scope.launch {
            try {
                val confirmed = backend.pick(target, voiceId)
                if (confirmed.isEdgeProvider && confirmed.edgeVoice == voiceId) {
                    updateProfile(target) { it.copy(config = confirmed, savingVoiceId = null) }
                    // The user may have switched bots while the write was
                    // out: that bot's selection still lands, but its
                    // sample is not played into the bot now on screen.
                    if (_state.value.selectedProfile == target) startPreview(target, voiceId)
                } else {
                    // Hermes holds something else: that read is the host's
                    // truth on the next load, but this pick did not land.
                    updateProfile(target) { it.copy(savingVoiceId = null, saveFailed = true) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                updateProfile(target) { it.copy(savingVoiceId = null, saveFailed = true) }
            }
        }
    }

    private fun updateProfile(profile: String, change: (ProfileState) -> ProfileState) {
        _state.update { current ->
            val slice = current.byProfile[profile] ?: ProfileState()
            current.copy(byProfile = current.byProfile + (profile to change(slice)))
        }
    }
}

private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
