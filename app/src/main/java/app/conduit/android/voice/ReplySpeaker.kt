package app.conduit.android.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import app.conduit.android.data.VoiceBackend
import app.conduit.android.data.tr
import app.conduit.android.net.dashboardErrorMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Speaks replies through iOS' layered speech pipeline: a [VoiceSpeechStream]
 * (Hermes `speak-stream`, the user's speech server, or on-device Android
 * `TextToSpeech`), with streamed PCM played by a [PcmPlayer], one-shot
 * encoded fallback played by [MediaPlayer], and on-device `TextToSpeech`
 * render-tail pauses and speed changes supported. Main thread only, except
 * the stream callbacks from sockets.
 */
class ReplySpeaker(
    context: Context,
    /** Asked at the start of each reply; [ReadAloudController] sets its own on a speaker it takes over. */
    internal var backend: () -> VoiceBackend?,
    private val audioUsage: Int = AudioAttributes.USAGE_MEDIA,
) {
    constructor(context: Context, backend: () -> VoiceBackend?) : this(context, backend, AudioAttributes.USAGE_MEDIA)

    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** What happened to one [speak] or [beginStream]. */
    sealed class Outcome {
        data object Finished : Outcome()
        data object Stopped : Outcome()
        data class Failed(val message: String) : Outcome()
    }

    @Volatile var rate: Float = 1f
        private set
    @Volatile var isPaused = false
        private set
    var isSpeaking = false
        private set

    /** The reply being spoken is still being written: its [Stream] has not been told to finish. */
    val takesWords: Boolean get() = current?.takesWords == true

    /** Read-only progress for the assistant bubble. Null while sound is playing. */
    internal fun drainedPosition(previous: Long?): Long? =
        deviceStream?.let { if (it.sounding) null else 0L } ?: pcm?.drainedPosition(previous)

    /** 0..1, the streamed PCM voice level while playing; 0 for other audio paths. */
    val outputLevel: Float get() = synchronized(playerLock) { pcm?.outputLevel ?: 0f }

    @Volatile private var generation = 0L
    private var onStart: (() -> Unit)? = null
    private var onEnd: ((Outcome) -> Unit)? = null
    /** Set for a reply that can be moved about: only its audio is kept. */
    private var onSeekable: (() -> Unit)? = null
    /** What such a reply has been given to read, how much of it [expect] counted, and how long that will take. */
    private val words = StringBuilder()
    private var counted = 0
    private var letters = 0
    @Volatile private var expectedMs = 0L
    private var output = VoiceSpeechOutput.OnDevice
    /** The voice chosen, while this phone's reads in its place. */
    val fallbackFor: VoiceSpeechOutput?
        get() = output.takeIf { it != VoiceSpeechOutput.OnDevice && deviceStream != null }
    /** Read, as the same reply, once the words being read have ended. */
    private var afterwards = ""

    /** Whoever hands this over says whether more of its reply is still to be written. */
    var isPart = false
    private var current: Stream? = null
    private var activeVoiceStream: VoiceSpeechStream? = null
    private val playerLock = Any()
    @Volatile private var pcm: PcmPlayer? = null
    private var pcmDiscarded = false
    private var player: MediaPlayer? = null
    /** Paused or started while it still loads, a player fails: until then only [isPaused] changes. */
    private var playerReady = false
    private var playerFile: File? = null
    @Volatile private var startedSpeaking = false

    // The phone's voice.
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val ttsWaiting = ArrayList<(Throwable?) -> Unit>()
    private var deviceToken = 0L
    @Volatile private var deviceStream: DeviceStream? = null

    private sealed interface Command {
        data class Append(val text: String) : Command
        data object Finish : Command
    }

    /** One streaming reply's handle: [append] text as it arrives, then [finish] or [cancel]. */
    inner class Stream internal constructor(
        private val gen: Long,
        private val output: VoiceSpeechOutput,
    ) {
        private val commands = Channel<Command>(Channel.UNLIMITED)
        @Volatile private var closed = false
        @Volatile private var finishSent = false
        internal var job: Job? = null
        internal val takesWords get() = !closed && !finishSent

        /** Adds a piece of the reply; the stream speaks sentences as they finish. */
        fun append(text: String) {
            if (closed || finishSent) return
            commands.trySend(Command.Append(text))
            if (gen == generation) expect(text)
        }

        /** Ends the reply and waits for the speech to finish. */
        fun finish() {
            if (closed || finishSent) return
            finishSent = true
            commands.trySend(Command.Finish)
            if (gen == generation) expect("", isAll = true)
        }

        /** Stops this reply (and only this reply). */
        fun cancel() {
            if (gen == generation) stopInternal() else closeInternal()
        }

        internal fun start() {
            job = scope.launch { run() }
        }

        internal fun closeInternal() {
            if (closed) return
            closed = true
            commands.close()
        }

        private suspend fun run() {
            val filter = SpokenText.StreamFilter()
            val spokenText = StringBuilder()
            val stream = try {
                openStream(
                    gen = gen,
                    output = output,
                    onStartAudio = { sampleRate ->
                        ensurePcmPlayer(gen, sampleRate)
                    },
                    onPcm = { bytes, sampleRate ->
                        ensurePcmPlayer(gen, sampleRate)?.enqueue(bytes)
                    },
                    onEncoded = { bytes -> playEncoded(gen, bytes) },
                    openOnDevice = { openDeviceStream(gen) },
                )
            } catch (e: CancellationException) {
                if (gen == generation) end(gen, Outcome.Stopped)
                return
            } catch (e: Throwable) {
                if (gen == generation) end(gen, Outcome.Failed(dashboardErrorMessage(e)))
                return
            }
            if (gen != generation) {
                runCatching { stream.cancel() }
                return
            }
            activeVoiceStream = stream
            for (command in commands) {
                if (gen != generation) {
                    runCatching { stream.cancel() }
                    return
                }
                when (command) {
                    is Command.Append -> {
                        val spoken = filter.append(command.text)
                        if (spoken.isEmpty()) continue
                        if (output != VoiceSpeechOutput.OnDevice) spokenText.append(spoken)
                        try {
                            stream.append(spoken)
                        } catch (e: CancellationException) {
                            runCatching { stream.cancel() }
                            finishAfterCancelledStream(gen)
                            return
                        } catch (e: Throwable) {
                            runCatching { stream.cancel() }
                            if (gen == generation) end(gen, Outcome.Failed(dashboardErrorMessage(e)))
                            return
                        }
                    }
                    Command.Finish -> {
                        try {
                            val tail = filter.finish()
                            if (tail.isNotEmpty()) {
                                if (output != VoiceSpeechOutput.OnDevice) spokenText.append(tail)
                                stream.append(tail)
                            }
                            stream.finish()
                        } catch (e: CancellationException) {
                            runCatching { stream.cancel() }
                            finishAfterCancelledStream(gen)
                            return
                        } catch (e: Throwable) {
                            runCatching { stream.cancel() }
                            if (gen == generation) end(gen, Outcome.Failed(dashboardErrorMessage(e)))
                            return
                        }
                        if (gen != generation) return
                        try {
                            drainPcm(gen)
                        } catch (e: CancellationException) {
                            finishAfterCancelledStream(gen)
                            return
                        } catch (e: Throwable) {
                            if (gen == generation && !discardPendingAudio(gen) && output != VoiceSpeechOutput.OnDevice && spokenText.isNotEmpty()) {
                                try {
                                    val fallback = openDeviceStream(gen)
                                    activeVoiceStream = fallback
                                    fallback.append(spokenText.toString())
                                    fallback.finish()
                                    if (gen == generation) end(gen, Outcome.Finished)
                                } catch (fb: CancellationException) {
                                    finishAfterCancelledStream(gen)
                                } catch (fb: Throwable) {
                                    if (gen == generation) end(gen, Outcome.Failed(dashboardErrorMessage(fb)))
                                }
                                return
                            }
                            if (gen == generation) end(gen, Outcome.Failed(dashboardErrorMessage(e)))
                            return
                        }
                        if (gen == generation) end(gen, Outcome.Finished)
                        return
                    }
                }
            }
        }

        private fun finishAfterCancelledStream(gen: Long) {
            if (gen == generation) end(gen, Outcome.Failed(tr("Speech playback was interrupted.")))
        }
    }

    /**
     * Starts one streaming reply. [onStart] runs when sound begins; [onEnd]
     * once, when it finishes, is stopped, or fails.
     */
    fun beginStream(
        output: VoiceSpeechOutput,
        rate: Float,
        onStart: () -> Unit = {},
        onEnd: (Outcome) -> Unit,
    ): Stream = beginStream(output, rate, null, onStart, onEnd)

    /**
     * With [onSeekable] the audio is kept, for [progress], [seekTo] and [skip]. It runs
     * when [progress] changes other than by those or by time passing.
     */
    fun beginStream(
        output: VoiceSpeechOutput,
        rate: Float,
        onSeekable: (() -> Unit)?,
        onStart: () -> Unit,
        onEnd: (Outcome) -> Unit,
    ): Stream {
        stop()
        this.rate = rate
        this.output = output
        this.onStart = onStart
        this.onEnd = onEnd
        this.onSeekable = onSeekable
        isSpeaking = true
        isPaused = false
        val gen: Long
        synchronized(playerLock) {
            startedSpeaking = false
            pcmDiscarded = false
            gen = ++generation
        }
        val stream = Stream(gen, output)
        current = stream
        stream.start()
        return stream
    }

    /**
     * Speaks [text] in one go through the streaming pipeline. [onStart] runs
     * when sound begins; [onEnd] once, when it finishes, is stopped, or fails.
     * A speak while one runs ends that one first.
     */
    fun speak(
        text: String,
        output: VoiceSpeechOutput,
        rate: Float,
        onStart: () -> Unit = {},
        onEnd: (Outcome) -> Unit,
    ) {
        val stream = beginStream(output, rate, onStart, onEnd)
        stream.append(text)
        stream.finish()
    }

    /** Compatibility overload for callers that only switch between Hermes and this phone. */
    fun speak(
        text: String,
        useHermes: Boolean,
        rate: Float,
        onStart: () -> Unit = {},
        onEnd: (Outcome) -> Unit,
    ) {
        speak(text, if (useHermes) VoiceSpeechOutput.Hermes else VoiceSpeechOutput.OnDevice, rate, onStart, onEnd)
    }

    fun setRate(rate: Float) {
        this.rate = rate
        synchronized(playerLock) { pcm?.setRate(rate) }
        player?.let { p ->
            runCatching {
                val params = p.playbackParams.setSpeed(rate)
                p.playbackParams = params
                // A paused MediaPlayer starts if given a speed on some releases: keep it paused.
                if (isPaused) p.pause()
            }
        }
    }

    fun pause() {
        if (!isSpeaking || isPaused) return
        isPaused = true
        val device = deviceStream
        if (device != null) {
            device.pause()
            return
        }
        val p = synchronized(playerLock) { pcm }
        if (p != null) {
            p.pause()
            return
        }
        if (playerReady) runCatching { player?.pause() }
    }

    fun resume() {
        if (!isSpeaking || !isPaused) return
        isPaused = false
        val device = deviceStream
        if (device != null) {
            device.resume()
            return
        }
        val p = synchronized(playerLock) { pcm }
        if (p != null) {
            p.resume()
            return
        }
        val gen = generation
        runCatching {
            val p = player?.takeIf { playerReady } ?: return@runCatching
            runCatching { p.playbackParams = p.playbackParams.setSpeed(rate) }
            p.start()
            started(gen)
        }
    }

    fun stop() {
        if (!isSpeaking && current == null && player == null && pcm == null && deviceStream == null) return
        stopInternal()
    }

    /** Null only for a reply begun without [onSeekable]. Before there is audio it is at 0 and can't be moved. */
    val progress: ReplyProgress?
        get() {
            if (onSeekable == null) return null
            if (deviceStream != null || output == VoiceSpeechOutput.OnDevice) return ReplyProgress(positionMs = null)
            (synchronized(playerLock) { pcm } as? KeptPcmPlayer)?.progress?.let { return it }
            return player?.takeIf { playerReady }?.runCatching {
                val at = currentPosition.toLong()
                // A length the phone can't tell stays an estimate.
                if (duration > 0) ReplyProgress(at, duration.toLong(), rate)
                else ReplyProgress(at, maxOf(expectedMs, at), rate, estimated = true, reachMs = 0L)
            }?.getOrNull() ?: waiting(expectedMs)
        }

    private fun waiting(durationMs: Long) = ReplyProgress(0L, durationMs, speed = 0f, estimated = true, reachMs = 0L)

    /** What [progress] will be at first when [text] is read, for a reading that has yet to begin. */
    fun progressBefore(text: String, output: VoiceSpeechOutput): ReplyProgress =
        if (output == VoiceSpeechOutput.OnDevice || backend() == null) ReplyProgress(positionMs = null)
        else waiting(SpeechLength.ofLetters(SpeechLength.letters(text), output))

    /** Text still being written raises the length in steps of an eighth, not with every word. */
    private fun expect(text: String, isAll: Boolean = false) {
        if (onSeekable == null || output == VoiceSpeechOutput.OnDevice) return
        words.append(text)
        val more = words.length - counted
        if (more == 0 || !isAll && counted > 0 && more < maxOf(80, counted / 8)) return
        val grows = counted > 0
        counted = words.length
        letters = SpeechLength.letters(words.toString())
        val ms = SpeechLength.ofLetters(letters, output)
        if (ms <= expectedMs) return
        synchronized(playerLock) { expectedMs = ms; (pcm as? KeptPcmPlayer)?.expect(ms) }
        if (grows) onSeekable?.invoke()
    }

    /** Moves to [ms], or as far towards it as there is audio. */
    fun seekTo(ms: Long) {
        if ((progress?.reachMs ?: 0L) == 0L) return
        val streamed = synchronized(playerLock) { pcm }
        if (streamed != null) (streamed as? KeptPcmPlayer)?.seekTo(ms)
        else runCatching { player?.run { seekTo(ms.coerceIn(0L, duration.toLong().coerceAtLeast(0L)), MediaPlayer.SEEK_CLOSEST) } }
    }

    /** Back or forward [SKIP_MS], or a sentence with the phone's voice. */
    fun skip(forward: Boolean) {
        val at = (progress ?: return).positionMs ?: return deviceStream?.skip(forward) ?: Unit
        seekTo(at + if (forward) SKIP_MS else -SKIP_MS)
    }

    private fun seekable(gen: Long) { handler.post { if (gen == generation) onSeekable?.invoke() } }

    /** Swaps callbacks without stopping audio; returns whether sound started, or null if idle. */
    fun transferCallbacks(onStart: () -> Unit, onEnd: (Outcome) -> Unit): Boolean? = synchronized(playerLock) {
        if (!isSpeaking) return null
        this.onStart = onStart; this.onEnd = onEnd
        startedSpeaking || pcm?.hasPlaybackStarted() == true
    }

    /** Reads [text] after the words being read, under the same callbacks. */
    fun readAfterwards(text: String) { if (isSpeaking) afterwards += text }

    fun shutdown() {
        stop()
        tts?.shutdown(); tts = null; ttsReady = false; ttsWaiting.clear()
        scope.cancel()
    }

    private fun stopInternal() {
        synchronized(playerLock) { generation++ }
        val done = onEnd
        val stream = current
        current = null
        stream?.closeInternal()
        stream?.job?.cancel(); stream?.job = null
        activeVoiceStream?.let { runCatching { it.cancel() } }
        activeVoiceStream = null
        deviceStream?.let { runCatching { it.cancelInternal() } }
        deviceStream = null
        runCatching { tts?.stop() }
        releasePlayer()
        releasePcm()
        clear()
        done?.invoke(Outcome.Stopped)
    }

    private fun clear() {
        onStart = null; onEnd = null; onSeekable = null
        words.setLength(0); counted = 0; letters = 0; expectedMs = 0L
        isSpeaking = false; isPaused = false
        afterwards = ""; isPart = false
        synchronized(playerLock) {
            startedSpeaking = false
            pcmDiscarded = false
        }
    }

    private fun end(gen: Long, outcome: Outcome) {
        synchronized(playerLock) {
            if (gen != generation) return
            generation++
        }
        val begun = onStart
        val done = onEnd
        val more = if (outcome == Outcome.Finished) afterwards else ""
        val paused = isPaused
        current = null
        activeVoiceStream = null
        deviceStream?.let { runCatching { it.cancelInternal() } }
        deviceStream = null
        releasePlayer()
        releasePcm()
        clear()
        if (more.isNotBlank()) {
            val next = beginStream(output, rate, { begun?.invoke() }) { done?.invoke(it) }
            next.append(more)
            next.finish()
            if (paused) pause()
            return
        }
        done?.invoke(outcome)
    }

    private fun hasStarted(gen: Long): Boolean = synchronized(playerLock) {
        if (gen != generation) return false
        if (startedSpeaking) return true
        val progressed = pcm?.hasPlaybackStarted() == true
        if (progressed) {
            startedSpeaking = true
            // The player tells of its first sound only once, and this was it.
            if (onSeekable != null) handler.post { if (gen == generation) onStart?.invoke() }
        }
        progressed
    }

    private fun started(gen: Long) {
        val invoke = synchronized(playerLock) {
            if (gen != generation || startedSpeaking) return
            startedSpeaking = true
            true
        }
        if (!invoke) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (gen == generation) onStart?.invoke()
        } else {
            handler.post { if (gen == generation) onStart?.invoke() }
        }
    }

    private suspend fun openStream(
        gen: Long,
        output: VoiceSpeechOutput,
        onStartAudio: (Int) -> Unit,
        onPcm: (ByteArray, Int) -> Unit,
        onEncoded: suspend (ByteArray) -> Unit,
        openOnDevice: () -> VoiceSpeechStream,
    ): VoiceSpeechStream {
        val hermes = backend()
        if (output == VoiceSpeechOutput.OnDevice || hermes == null) return openOnDevice()
        return hermes.openSpeechStream(
            output = output,
            fallsBackToOnDevice = true,
            onStart = onStartAudio,
            onPcm16 = onPcm,
            onEncodedAudio = onEncoded,
            openOnDevice = openOnDevice,
            hasStartedPlayback = { hasStarted(gen) },
            onDiscardPendingAudio = { discardPendingAudio(gen) },
        )
    }

    private fun ensurePcmPlayer(gen: Long, sampleRate: Int): PcmPlayer? = synchronized(playerLock) {
        if (gen != generation || pcmDiscarded) return null
        pcm?.let { return it }
        val player = if (onSeekable == null) PcmStreamPlayer(audioUsage, onPlaybackStarted = { started(gen) })
        else KeptPcmPlayer(audioUsage, { started(gen) }, { seekable(gen) }) { KeptPcmPlayer.openFile(appContext) }.also { it.expect(expectedMs) }
        player.start(sampleRate, rate)
        if (isPaused) player.pause()
        pcm = player
        player
    }

    /**
     * Scopes pending PCM discard to [gen], atomically detaching the player and
     * rejecting any late primary PCM for [gen]. Returns true if playback had
     * already started (or if [gen] is stale) so fallback will never replay.
     */
    private fun discardPendingAudio(gen: Long): Boolean {
        val old: PcmPlayer?
        var alreadyStarted: Boolean
        synchronized(playerLock) {
            if (gen != generation) return true
            alreadyStarted = startedSpeaking
            pcmDiscarded = true
            old = pcm
            pcm = null
        }
        if (old != null) {
            val trackPlayed = runCatching { old.stopAndReportPlayed() }.getOrDefault(false)
            if (trackPlayed) {
                alreadyStarted = true
                synchronized(playerLock) {
                    if (gen == generation) startedSpeaking = true
                }
            }
        }
        return alreadyStarted
    }

    private fun releasePcm() {
        val p = synchronized(playerLock) {
            val old = pcm
            pcm = null
            old
        }
        runCatching { p?.stopNow() }
    }

    private fun releasePcmFor(gen: Long) {
        val p = synchronized(playerLock) {
            if (gen != generation) return
            val old = pcm
            pcm = null
            old
        }
        runCatching { p?.stopNow() }
    }

    private suspend fun drainPcm(gen: Long) {
        val p = synchronized(playerLock) { if (gen == generation) pcm else null } ?: return
        if (p is KeptPcmPlayer) SpeechLength.learn(output, letters, p.arrivedMs)
        try {
            p.drainAndFinish()
        } catch (e: CancellationException) {
            throw e
        }
        synchronized(playerLock) { if (pcm === p) pcm = null }
        runCatching { p.stopNow() }
    }

    // --- on-device voice stream ---

    private fun openDeviceStream(gen: Long): VoiceSpeechStream {
        releasePcmFor(gen)
        val stream = DeviceStream(gen)
        deviceStream = stream
        if (onSeekable != null) seekable(gen)
        return stream
    }

    private inner class DeviceStream(private val gen: Long) : VoiceSpeechStream {
        private val token = ++deviceToken
        private val pending = StringBuilder()
        private val sentences = ArrayList<String>()
        private var index = 0
        private var finishRequested = false
        @Volatile private var terminal = false
        @Volatile private var error: Throwable? = null
        @Volatile private var activeUtterance: String? = null
        var sounding = false; private set
        private var serial = 0
        @Volatile private var spoken = false
        private val done = CompletableDeferred<Boolean>()

        private fun isActive(): Boolean = !terminal && gen == generation

        override suspend fun append(text: String) {
            if (!isActive()) {
                error?.let { throw it }
                throw CancellationException()
            }
            val ready = ArrayList<String>()
            synchronized(this) {
                pending.append(text)
                val split = SpokenText.sentences(pending.toString())
                pending.setLength(0)
                pending.append(split.rest)
                for (sentence in split.finished) {
                    val words = SpokenText.plainMarkdown(sentence).trim()
                    if (words.isNotEmpty()) ready += words
                }
                sentences += ready
            }
            if (ready.isNotEmpty()) speakNext()
        }

        override suspend fun finish(): Boolean {
            var alreadyRequested = false
            var rest = ""
            synchronized(this) {
                if (terminal) {
                    error?.let { throw it }
                    return spoken
                }
                if (finishRequested) {
                    alreadyRequested = true
                } else {
                    finishRequested = true
                    rest = pending.toString().trim()
                    pending.setLength(0)
                }
            }
            if (!alreadyRequested) {
                if (rest.isNotEmpty()) {
                    val words = SpokenText.plainMarkdown(rest).trim()
                    if (words.isNotEmpty()) synchronized(this) { sentences += words }
                }
                speakNext()
            }
            return done.await()
        }

        override fun cancel() {
            cancelInternal()
        }

        internal fun cancelInternal() {
            if (terminal) return
            terminal = true
            activeUtterance = null
            synchronized(this) {
                pending.setLength(0)
                sentences.clear()
            }
            if (deviceStream === this) runCatching { tts?.stop() }
            done.completeExceptionally(CancellationException())
        }

        internal fun pause() {
            sounding = false
            activeUtterance = null
            if (deviceStream === this) runCatching { tts?.stop() }
        }

        internal fun resume() {
            speakNext()
        }

        /** To the sentence before or after this one; after the last so far, to whatever comes. */
        internal fun skip(forward: Boolean) {
            if (!isActive()) return
            synchronized(this) { index = (index + if (forward) 1 else -1).coerceIn(0, sentences.size) }
            activeUtterance = null
            if (deviceStream === this) runCatching { tts?.stop() }
            speakNext()
        }

        internal fun onUtteranceStart(id: String?) {
            if (!isActive() || isPaused || id == null || id != activeUtterance) return
            sounding = true
            started(gen)
        }

        internal fun onUtteranceDone(id: String?) {
            if (!isActive() || isPaused || id == null || id != activeUtterance) return
            sounding = false
            activeUtterance = null
            index++
            speakNext()
        }

        internal fun onUtteranceError(id: String?) {
            if (!isActive() || id == null || id != activeUtterance) return
            fail(IOException(tr("This phone's voice couldn't read that.")))
        }

        internal fun onTtsReady() {
            if (isActive()) speakNext()
        }

        internal fun fail(error: Throwable) {
            if (terminal) return
            terminal = true
            this.error = error
            sounding = false
            activeUtterance = null
            if (deviceStream === this) runCatching { tts?.stop() }
            done.completeExceptionally(error)
        }

        private fun completeSuccess() {
            if (terminal) return
            terminal = true
            activeUtterance = null
            done.complete(spoken)
        }

        private fun speakNext() {
            if (!isActive() || isPaused) return
            if (activeUtterance != null) return
            var finishNow = false
            var next: String? = null
            synchronized(this) {
                if (finishRequested && index >= sentences.size) {
                    finishNow = true
                } else {
                    next = sentences.getOrNull(index)
                }
            }
            if (finishNow) {
                completeSuccess()
                return
            }
            val sentence = next ?: return
            if (!ttsReady) {
                ensureTts(this)
                return
            }
            val engine = tts ?: return
            serial++
            val id = "$token:$index:$serial"
            activeUtterance = id
            engine.setSpeechRate(rate)
            // The reply's own language when the voice has it; else the phone's.
            engine.language = Locale.getDefault()
            spoken = true
            val result = engine.speak(sentence, TextToSpeech.QUEUE_FLUSH, null, id)
            if (result == TextToSpeech.ERROR) fail(IOException(tr("This phone's voice couldn't read that.")))
        }
    }

    private fun ensureTts(stream: DeviceStream) {
        if (ttsReady) {
            stream.onTtsReady()
            return
        }
        ttsWaiting.add { err ->
            if (err != null) stream.fail(err) else stream.onTtsReady()
        }
        if (tts != null) return
        tts = TextToSpeech(appContext) { status ->
            handler.post {
                if (status == TextToSpeech.SUCCESS) {
                    ttsReady = true
                    tts?.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .setUsage(audioUsage)
                            .build(),
                    )
                    tts?.setOnUtteranceProgressListener(utteranceListener)
                    val waiting = ArrayList(ttsWaiting); ttsWaiting.clear()
                    waiting.forEach { it(null) }
                } else {
                    val error = IOException(tr("This phone has no voice to read with. Install a text to speech engine in Android's settings."))
                    val waiting = ArrayList(ttsWaiting); ttsWaiting.clear()
                    tts?.shutdown(); tts = null; ttsReady = false
                    waiting.forEach { it(error) }
                }
            }
        }
    }

    private val utteranceListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {
            handler.post { deviceStream?.onUtteranceStart(utteranceId) }
        }

        override fun onDone(utteranceId: String?) {
            handler.post { deviceStream?.onUtteranceDone(utteranceId) }
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) {
            handler.post { deviceStream?.onUtteranceError(utteranceId) }
        }
    }

    // --- encoded fallback audio ---

    private suspend fun playEncoded(gen: Long, audio: ByteArray) {
        if (gen != generation) throw CancellationException()
        withContext(Dispatchers.Main.immediate) {
            releasePcmFor(gen)
            suspendCancellableCoroutine<Unit> { continuation ->
                if (gen != generation) {
                    continuation.resumeWithException(CancellationException())
                    return@suspendCancellableCoroutine
                }
                var createdFile: File? = null
                val file = try {
                    val temp = File.createTempFile("conduit-speech", ".audio", appContext.cacheDir)
                    createdFile = temp
                    temp.writeBytes(audio)
                    temp
                } catch (e: Exception) {
                    createdFile?.delete()
                    continuation.resumeWithException(IOException(tr("Hermes returned invalid fallback audio."), e))
                    return@suspendCancellableCoroutine
                }
                val p = MediaPlayer()
                player = p; playerReady = false
                playerFile = file
                var settled = false
                fun deleteFile() {
                    file.delete()
                    if (playerFile === file) playerFile = null
                }
                fun release() {
                    if (player === p) player = null
                    runCatching { p.setOnPreparedListener(null); p.setOnCompletionListener(null); p.setOnErrorListener(null) }
                    runCatching { p.stop() }
                    runCatching { p.release() }
                }
                fun finishOk() {
                    if (settled) return
                    settled = true
                    deleteFile()
                    release()
                    if (continuation.isActive) continuation.resume(Unit)
                }
                fun finishError(e: Throwable) {
                    if (settled) return
                    settled = true
                    deleteFile()
                    release()
                    if (continuation.isActive) continuation.resumeWithException(e)
                }
                continuation.invokeOnCancellation {
                    if (settled) return@invokeOnCancellation
                    settled = true
                    deleteFile()
                    release()
                }
                try {
                    p.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .setUsage(audioUsage)
                            .build(),
                    )
                    p.setDataSource(file.absolutePath)
                    p.setOnPreparedListener { mp ->
                        if (gen != generation || !continuation.isActive) return@setOnPreparedListener
                        playerReady = true
                        if (onSeekable != null) { SpeechLength.learn(output, letters, mp.duration.toLong()); seekable(gen) }
                        // Being given a speed starts a prepared player, so a paused one gets it on resume.
                        if (isPaused) return@setOnPreparedListener
                        runCatching { mp.playbackParams = mp.playbackParams.setSpeed(rate) }
                        try {
                            mp.start()
                            started(gen)
                        } catch (e: Exception) {
                            finishError(IOException(tr("Hermes returned invalid fallback audio."), e))
                        }
                    }
                    p.setOnCompletionListener {
                        if (gen == generation) finishOk() else {
                            deleteFile()
                            release()
                        }
                    }
                    p.setOnErrorListener { _, _, _ ->
                        finishError(IOException(tr("Hermes returned invalid fallback audio.")))
                        true
                    }
                    p.prepareAsync()
                } catch (e: Exception) {
                    finishError(IOException(tr("Hermes returned invalid fallback audio."), e))
                }
            }
        }
    }

    private fun releasePlayer() {
        player?.let {
            runCatching { it.setOnPreparedListener(null); it.setOnCompletionListener(null); it.setOnErrorListener(null); it.stop() }
            runCatching { it.release() }
        }
        player = null
        playerFile?.delete(); playerFile = null
    }

    companion object {
        const val SKIP_MS = 15_000L
    }
}
