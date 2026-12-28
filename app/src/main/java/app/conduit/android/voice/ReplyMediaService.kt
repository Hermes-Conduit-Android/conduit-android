package app.conduit.android.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.conduit.android.ConduitApp
import app.conduit.android.MainActivity
import app.conduit.android.R
import app.conduit.android.data.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Keeps the reply in [ReplyPlayback] going with the phone locked or another app on screen, with
 * Pause and Stop in Android's media controls, and a seek bar and buttons for a reply with
 * [ReplyPlayback.Now.progress]. It says who is speaking and never what.
 *
 * It lives as long as there is something to control, and nobody else stops it: stopping a service
 * that was asked to go foreground before it has done so crashes the app.
 */
class ReplyMediaService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val replies get() = (application as ConduitApp).replies
    private lateinit var session: MediaSession
    private var following: Job? = null
    private var lastStart = 0
    private var claimed = false

    internal val controls = object : MediaSession.Callback() {
        override fun onPlay() = replies.resume()
        override fun onPause() = replies.pause()
        override fun onStop() = replies.stop()
        override fun onSeekTo(pos: Long) = replies.seekTo(pos)
        override fun onRewind() = replies.skip(forward = false)
        override fun onFastForward() = replies.skip(forward = true)
        override fun onCustomAction(action: String, extras: Bundle?) = act(action)
    }

    /** Headphones unplugged: a reply never carries on out loud. */
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) replies.pause()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        session = MediaSession(this, "ConduitReply").apply {
            setCallback(controls)
            isActive = true
        }
        ContextCompat.registerReceiver(this, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        act(intent?.action)
        ensureChannel(this)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0
        // Always first, even for a reply that has just ended: Android insists once it was asked to start.
        runCatching { ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(replies.now.value), type) }
            .onFailure {
                Log.w(VOICE_LOG_TAG, "no foreground service for the reply: ${it.javaClass.simpleName}")
                stopSelf(startId)
                return START_NOT_STICKY
            }
        following?.cancel()
        following = scope.launch { replies.now.collect(::show) }
        return START_NOT_STICKY
    }

    private fun act(action: String?) {
        when (action) {
            ACTION_PLAY -> replies.resume()
            ACTION_PAUSE -> replies.pause()
            ACTION_STOP -> replies.stop()
            ACTION_BACK -> replies.skip(forward = false)
            ACTION_FORWARD -> replies.skip(forward = true)
        }
    }

    private fun show(now: ReplyPlayback.Now) {
        if (!now.state.hasControls) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf(lastStart) // Ignored when a newer reply has already asked for it.
            return
        }
        session.setMetadata(metadata(now))
        session.setPlaybackState(playbackState(now.state, now.progress))
        if (now.state == ReplyState.Playing) claimHeadsetButtons()
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(now))
    }

    /**
     * Android gives a headset's buttons to the app that last made a sound, and the phone's own voice
     * is the speech engine's sound, not Conduit's. Without a moment of silence from Conduit itself,
     * pressing Pause would start whichever music app played before.
     */
    private fun claimHeadsetButtons() {
        if (claimed) return
        claimed = true
        scope.launch {
            runCatching {
                val silence = ByteArray(SILENCE_RATE / 5)
                val track = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(SILENCE_RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(silence.size)
                    .build()
                try {
                    track.write(silence, 0, silence.size)
                    track.play()
                    delay(200)
                } finally {
                    track.release()
                }
            }.onFailure { if (it !is CancellationException) Log.w(VOICE_LOG_TAG, "headset buttons may go elsewhere: ${it.javaClass.simpleName}") }
        }
    }

    internal fun metadata(now: ReplyPlayback.Now): MediaMetadata = MediaMetadata.Builder()
        .putString(MediaMetadata.METADATA_KEY_TITLE, now.name)
        .apply { now.progress?.durationMs?.let { putLong(MediaMetadata.METADATA_KEY_DURATION, it) } }
        .build()

    /** Android 13 and newer draw the buttons from this, not from the notification, so Stop, back and forward are custom actions. */
    internal fun playbackState(state: ReplyState, progress: ReplyProgress?): PlaybackState {
        val shown = when (state) {
            ReplyState.Thinking -> PlaybackState.STATE_BUFFERING
            ReplyState.Paused -> PlaybackState.STATE_PAUSED
            else -> PlaybackState.STATE_PLAYING
        }
        val toggles = if (state.isHeld) PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE else 0L
        val moves = if (progress == null) 0L else PlaybackState.ACTION_REWIND or PlaybackState.ACTION_FAST_FORWARD or
            if (progress.durationMs != null) PlaybackState.ACTION_SEEK_TO else 0L
        return PlaybackState.Builder()
            .setState(
                shown, progress?.positionMs ?: PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                if (state.sounds) progress?.speed ?: 1f else 0f, progress?.atMs ?: SystemClock.elapsedRealtime(),
            )
            .setActions(PlaybackState.ACTION_STOP or toggles or moves)
            .apply { progress?.skips?.forEach { addCustomAction(it.action, it.label, it.icon) } }
            .addCustomAction(ACTION_STOP, tr("Stop"), R.drawable.ic_media_stop)
            .build()
    }

    private fun notification(now: ReplyPlayback.Now): Notification {
        val paused = now.state == ReplyState.Paused
        val toggle = when {
            !now.state.isHeld -> null
            paused -> action(ACTION_PLAY, tr("Resume"), R.drawable.ic_media_play)
            else -> action(ACTION_PAUSE, tr("Pause"), R.drawable.ic_media_pause)
        }
        val skips = now.progress?.skips.orEmpty().map { action(it.action, it.label, it.icon) }
        val actions = listOfNotNull(skips.firstOrNull(), toggle, skips.lastOrNull(), action(ACTION_STOP, tr("Stop"), R.drawable.ic_media_stop))
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_conduit)
            .setContentTitle(now.name)
            .setContentText(tr(if (paused) "Paused" else if (now.state == ReplyState.Thinking) "Thinking" else "Speaking"))
            .setContentIntent(replies.opens?.let { PendingIntent.getActivity(this, 0, it, PENDING_FLAGS) })
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(*actions.indices.take(3).toIntArray()))
            .apply { actions.forEach(::addAction) }
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setShowWhen(false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .apply { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE) }
            .build()
    }

    private val ReplySkip.action get() = if (forward) ACTION_FORWARD else ACTION_BACK

    private fun action(name: String, title: String, icon: Int): Notification.Action = Notification.Action.Builder(
        Icon.createWithResource(this, icon), title,
        PendingIntent.getService(this, 0, Intent(this, ReplyMediaService::class.java).setAction(name), PENDING_FLAGS),
    ).build()

    /**
     * Swiping Conduit away in Recents ends what it was reading. The assistant's own screen does that for
     * itself, and a second one that only brought the first forward leaves a task behind that isn't the reply's.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        val conduit = ComponentName(this, MainActivity::class.java)
        if (rootIntent?.component == conduit && replies.opens?.component == conduit) replies.stop()
    }

    override fun onDestroy() {
        scope.cancel()
        unregisterReceiver(noisy)
        session.release()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL = "reply_playback"
        const val NOTIFICATION_ID = 42112
        private const val SILENCE_RATE = 16_000
        private const val ACTION_PLAY = "app.conduit.android.action.PLAY_REPLY"
        private const val ACTION_PAUSE = "app.conduit.android.action.PAUSE_REPLY"
        internal const val ACTION_BACK = "app.conduit.android.action.BACK_REPLY"
        internal const val ACTION_FORWARD = "app.conduit.android.action.FORWARD_REPLY"
        internal const val ACTION_STOP = "app.conduit.android.action.STOP_REPLY"
        private const val PENDING_FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

        /** Refused, a reply that starts out of sight still plays for as long as Android lets it. */
        fun start(context: Context) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, ReplyMediaService::class.java)) }
                .onFailure { Log.w(VOICE_LOG_TAG, "couldn't start the reply's service: ${it.javaClass.simpleName}") }
        }

        private fun ensureChannel(context: Context) {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, tr("Spoken replies"), NotificationManager.IMPORTANCE_LOW).apply {
                    description = tr("Pause and Stop for a reply being read aloud.")
                    setShowBadge(false)
                },
            )
        }
    }
}
