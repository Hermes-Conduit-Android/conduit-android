package app.conduit.android.data

import app.conduit.android.data.tr
import app.conduit.android.proto.HermesCallSettings
import app.conduit.android.proto.HermesCallsStatus
import app.conduit.android.proto.HermesTestCallResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The state behind Settings > Calls from Hermes, after iOS
 * `HermesCallSettingsSection`: the host's call settings for one profile, an
 * editable draft saved shortly after the last change (so a run of taps on a
 * stepper is one save), and the host's test ring.
 */
class CallsSettingsModel(
    private val scope: CoroutineScope,
    private val backend: CallsBackend,
    private val profile: String,
    private val debounceMillis: Long = 500,
    /**
     * This phone is Direct-armed (`canEnableCalls`' other arm): the host has
     * no relay pairing for this profile to ring, so a test ring reaches the
     * phone only as a `/calls/rings` feed row, and only while that feed is
     * polled. Read at tap time, not held from the page's first composition.
     */
    private val directArmed: () -> Boolean = { false },
    /**
     * One immediate rings poll for a profile, as the Direct watcher makes
     * it (`DirectHostPushWatcher.pollRingsOnce`): how many calls it rang.
     * Before the host's test ring it notes this phone as asking for this
     * profile's rings, which the host requires lately to record the ring
     * at all; after, it carries the just-recorded ring to the phone instead
     * of leaving it to the next sweep. A poll that fails rings nothing and
     * stops nothing: the host's answer below is still the truth told here.
     */
    private val pollRingsNow: suspend (String) -> Int = { 0 },
    /** Notified after [backend.save] persists updated call settings for [profile]. */
    private val onSettingsSaved: (String, HermesCallSettings) -> Unit = { _, _ -> },
) {
    data class State(
        /** Nil until read from the host. */
        val status: HermesCallsStatus? = null,
        val loading: Boolean = false,
        val loadFailed: Boolean = false,
        /** What the page shows: the host's settings with the user's edits on top. */
        val draft: HermesCallSettings = HermesCallSettings(),
        val saveFailed: Boolean = false,
        val testing: Boolean = false,
        /** What the last test call said, or why it couldn't be made. */
        val testMessage: String? = null,
        val testRang: Boolean = false,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private var saveJob: Job? = null

    /** The settings the host last said it holds. */
    private var hostSettings: HermesCallSettings? = null

    fun load() {
        _state.update { it.copy(loading = true, loadFailed = false) }
        scope.launch {
            try {
                val status = backend.status(profile)
                hostSettings = status.settings
                // The host's answer, unless a change of this page is on its way.
                _state.update { current ->
                    current.copy(
                        status = status,
                        loading = false,
                        draft = if (saveJob?.isActive == true) current.draft else status.settings,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                _state.update { it.copy(loading = false, loadFailed = true) }
            }
        }
    }

    /** Applies [edit] to the draft and saves it once the user stops tapping. */
    fun change(edit: (HermesCallSettings) -> HermesCallSettings) {
        _state.update { it.copy(draft = edit(it.draft), saveFailed = false) }
        val previous = saveJob
        previous?.cancel()
        saveJob = scope.launch {
            delay(debounceMillis)
            // Saves go one at a time, so the newest change lands last.
            previous?.join()
            val settings = _state.value.draft
            try {
                val saved = backend.save(settings, profile)
                hostSettings = saved
                _state.update { current ->
                    current.copy(status = current.status?.copy(settings = saved), draft = if (current.draft == settings) saved else current.draft)
                }
                runCatching { onSettingsSaved(profile, saved) }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                // One the host didn't take puts back what it holds.
                _state.update { it.copy(draft = hostSettings ?: it.draft, saveFailed = true) }
            }
        }
    }

    /** Saves a change still waiting when the page goes. */
    suspend fun flush() {
        saveJob?.join()
    }

    /** Rings the device calls go to, at once (plugin 0.239+), and says where it went or where it stopped. */
    fun testCall(thisInstallationId: String?) {
        if (_state.value.testing) return
        _state.update { it.copy(testing = true, testMessage = null) }
        scope.launch {
            try {
                val direct = directArmed()
                if (direct) pollRingsQuietly()
                val result: HermesTestCallResult = backend.testCall(profile)
                // A `computer` (or relay-failed) test ring is recorded only
                // in the feed, for whoever polls it: fetch it now, while the
                // user is still looking at this page, or the ring waits for
                // a later sweep and by then reads as missed.
                val rangViaFeed = direct &&
                    (result.outcome == HermesTestCallResult.Outcome.Computer ||
                        result.outcome == HermesTestCallResult.Outcome.RelayFailed) &&
                    pollRingsQuietly() > 0
                _state.update {
                    it.copy(
                        testing = false,
                        testMessage = result.message(thisInstallationId, directArmed = direct, rangViaDirectFeed = rangViaFeed),
                        testRang = result.rang || rangViaFeed,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                val unreadable = t is HermesCallsMalformed
                _state.update {
                    it.copy(
                        testing = false,
                        testRang = false,
                        testMessage = if (unreadable) {
                            tr("Hermes answered in a way this version of Conduit doesn't understand. Update Conduit and try again.")
                        } else {
                            tr("Couldn't reach Hermes to ring. Check your connection and try again.")
                        },
                    )
                }
            }
        }
    }

    /** One rings poll for [profile] that rings nothing on failure; cancellation still cancels. */
    private suspend fun pollRingsQuietly(): Int = try {
        pollRingsNow(profile)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        0
    }
}
