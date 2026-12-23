package com.the412banner.bfe.ui.media

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.compose.runtime.snapshotFlow
import com.the412banner.bfe.R
import com.the412banner.bfe.VideoPlayerActivity
import com.the412banner.bfe.i18n.L
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Keeps sound playing while the player isn't on screen (music, or a video played as audio) and shows it
 * in the notification shade and on the lock screen, with play / pause, previous / next and seeking;
 * headset buttons work through the same media session. The player itself stays with the activity's
 * [PlayerState]: this service only watches and steers it, and ends with it.
 */
class PlaybackService : Service() {

    companion object {
        private const val TAG = "BFE_PLAYBACK"
        private const val CHANNEL_ID = "playback_channel"
        private const val NOTIFICATION_ID = 9031
        private const val ACTION = "com.the412banner.bfe.playback.CONTROL"
        private const val EXTRA_WHAT = "what"
        private const val TOGGLE = 1
        private const val NEXT = 2
        private const val PREVIOUS = 3

        /** The player on duty; null when none plays as audio. Main thread only. */
        private var player: PlayerState? = null

        fun start(context: Context, state: PlayerState) {
            if (player === state) return
            player = state
            // Android 12+ refuses this from the background; the sound then plays as before, without controls.
            runCatching { context.startForegroundService(Intent(context, PlaybackService::class.java)) }
                .onFailure { Log.w(TAG, "couldn't start", it); player = null }
        }

        fun stop(context: Context, state: PlayerState) {
            if (player !== state) return
            player = null
            context.stopService(Intent(context, PlaybackService::class.java))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var session: MediaSession? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, L("Playback"), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) },
        )
        session = MediaSession(this, "bfe-player").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { player?.engine?.play() }
                override fun onPause() { player?.engine?.pause() }
                override fun onStop() { player?.engine?.pause() }
                override fun onSkipToNext() { player?.next() }
                override fun onSkipToPrevious() { player?.previous() }
                override fun onSeekTo(pos: Long) { player?.engine?.seekTo(pos) }
            })
            isActive = true
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val p = player
        // Every start has to be answered with a notification, also one that comes too late.
        val n = notification(p)
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        else startForeground(NOTIFICATION_ID, n)
        if (p == null) { stopSelf(); return START_NOT_STICKY }
        if (intent?.action == ACTION) when (intent.getIntExtra(EXTRA_WHAT, 0)) {
            TOGGLE -> p.engine.toggle()
            NEXT -> p.next()
            PREVIOUS -> p.previous()
        } else watch(p)
        return START_NOT_STICKY
    }

    private fun watch(p: PlayerState) {
        scope.launch {
            // The position only at jumps: the system counts on by itself between them.
            snapshotFlow { listOf(p.current?.key, p.engine.isPlaying, p.engine.lengthMs, p.hasNext, p.settings.speed) }.collect { publish(p) }
        }
        scope.launch {
            var last = 0L
            snapshotFlow { p.engine.timeMs }.collect { t ->
                if (t < last || t - last > 3_000) publishPosition(p)
                last = t
            }
        }
    }

    private fun publish(p: PlayerState) {
        session?.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, p.current?.name ?: "")
                .putLong(MediaMetadata.METADATA_KEY_DURATION, p.engine.lengthMs)
                .build(),
        )
        publishPosition(p)
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, notification(p))
    }

    private fun publishPosition(p: PlayerState) {
        var can = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_SEEK_TO
        if (p.hasNext) can = can or PlaybackState.ACTION_SKIP_TO_NEXT
        val playing = p.engine.isPlaying
        session?.setPlaybackState(
            PlaybackState.Builder()
                .setActions(can)
                .setState(if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED, p.engine.timeMs, if (playing) p.settings.speed else 0f)
                .build(),
        )
    }

    private fun notification(p: PlayerState?): Notification {
        fun action(what: Int, icon: Int, label: String) = Notification.Action.Builder(
            Icon.createWithResource(this, icon), label,
            PendingIntent.getService(
                this, what, Intent(this, PlaybackService::class.java).setAction(ACTION).putExtra(EXTRA_WHAT, what),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        ).build()
        val playing = p?.engine?.isPlaying == true
        val open = Intent(this, VideoPlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_pip_play)
            .setContentTitle(p?.current?.name ?: L("Playback"))
            .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .addAction(action(PREVIOUS, R.drawable.ic_pip_previous, L("Previous")))
            .addAction(if (playing) action(TOGGLE, R.drawable.ic_pip_pause, L("Pause")) else action(TOGGLE, R.drawable.ic_pip_play, L("Play")))
            .apply { if (p?.hasNext == true) addAction(action(NEXT, R.drawable.ic_pip_next, L("Next"))) }
            .setStyle(Notification.MediaStyle().setMediaSession(session?.sessionToken).setShowActionsInCompactView(0, 1))
            .build()
    }

    override fun onDestroy() {
        scope.cancel()
        session?.isActive = false
        session?.release()
        session = null
        super.onDestroy()
    }
}
