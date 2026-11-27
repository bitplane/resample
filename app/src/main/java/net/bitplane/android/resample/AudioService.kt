package net.bitplane.android.resample

import android.annotation.SuppressLint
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
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ServiceCompat

/**
 * Keeps recording and playback going when the app isn't on screen: a foreground service with a
 * notification to pause or stop from, and a media session for the lock screen and headset buttons.
 * It holds no state of its own; it shows the [Editor]'s, and is told to look again whenever that
 * changes.
 */
class AudioService : Service() {
    private val editor get() = (application as ResampleApp).editor
    private lateinit var session: MediaSession
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.channel_audio), NotificationManager.IMPORTANCE_LOW),
        )
        session = MediaSession(this, "Resample").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = editor.play()
                override fun onPause() = editor.stop()
                override fun onStop() = editor.stop()
            })
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PLAY -> editor.play()
            ACTION_PAUSE -> editor.stop()
            ACTION_PAUSE_RECORDING -> editor.toggleRecordingPause()
            ACTION_STOP_RECORDING -> editor.stopRecording()
        }
        update()
        return START_NOT_STICKY
    }

    /** Shows what the editor is doing; stops being a foreground service when it's doing nothing. */
    @SuppressLint("InlinedApi") // ServiceCompat ignores the types where they don't exist.
    private fun update() {
        val e = editor
        when {
            e.recording -> {
                hold(true)
                start(recordingNotification(e), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            }
            e.playing -> {
                hold(false)
                session.isActive = true
                // Without an artist, the system's media controls show "null" under the title.
                session.setMetadata(
                    MediaMetadata.Builder()
                        .putString(MediaMetadata.METADATA_KEY_TITLE, e.title)
                        .putString(MediaMetadata.METADATA_KEY_ARTIST, getString(R.string.app_name))
                        .putLong(MediaMetadata.METADATA_KEY_DURATION, millis(e, e.document.frames))
                        .build(),
                )
                session.setPlaybackState(state(PlaybackState.STATE_PLAYING, millis(e, e.playhead)))
                start(playingNotification(e, playing = true), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            }
            else -> {
                hold(false)
                session.setPlaybackState(state(PlaybackState.STATE_PAUSED, millis(e, e.cursor)))
                if (!e.visible && e.document.frames > 0) {
                    // Paused from the background: leave the notification, so it can be resumed.
                    getSystemService(NotificationManager::class.java).notify(ID, playingNotification(e, playing = false))
                    stopForeground(STOP_FOREGROUND_DETACH)
                } else {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    session.isActive = false
                }
                stopSelf()
            }
        }
    }

    private fun start(n: Notification, type: Int) = ServiceCompat.startForeground(this, ID, n, type)

    private fun hold(on: Boolean) {
        if (on && wakeLock == null) {
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Resample:recording")
                .apply { acquire(24 * 3600 * 1000L) }
        } else if (!on) {
            wakeLock?.release()
            wakeLock = null
        }
    }

    private fun millis(e: Editor, frames: Long) = maxOf(0L, frames) * 1000 / e.document.sampleRate

    /** Playing or paused at [position] ms; the system's controls run the progress bar on from there. */
    private fun state(s: Int, position: Long) = PlaybackState.Builder()
        .setState(s, position, if (s == PlaybackState.STATE_PLAYING) 1f else 0f)
        .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP)
        .build()

    private fun action(icon: Int, label: String, what: String) = Notification.Action.Builder(
        Icon.createWithResource(this, icon), label,
        PendingIntent.getService(this, what.hashCode(), Intent(this, AudioService::class.java).setAction(what), PendingIntent.FLAG_IMMUTABLE),
    ).build()

    private fun base() = Notification.Builder(this, CHANNEL)
        .setContentIntent(
            PendingIntent.getActivity(
                this, 0, Intent(this, ResampleActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE,
            ),
        )
        .setOnlyAlertOnce(true)
        .setCategory(Notification.CATEGORY_TRANSPORT)

    private fun recordingNotification(e: Editor) = base()
        .setSmallIcon(R.drawable.ic_record)
        .setContentTitle(
            getString(
                when {
                    e.recordingPaused -> R.string.recording_paused
                    e.recordingWaiting -> R.string.waiting_for_sound
                    else -> R.string.recording
                },
            ),
        )
        .setContentText(e.title)
        .setUsesChronometer(!e.recordingPaused)
        .setWhen(System.currentTimeMillis() - e.recordedMillis())
        .setShowWhen(true)
        .setOngoing(true)
        .addAction(
            if (e.recordingPaused) action(R.drawable.ic_record, getString(R.string.resume), ACTION_PAUSE_RECORDING)
            else action(R.drawable.ic_pause, getString(R.string.pause), ACTION_PAUSE_RECORDING),
        )
        .addAction(action(R.drawable.ic_stop, getString(R.string.stop), ACTION_STOP_RECORDING))
        .setStyle(Notification.MediaStyle().setShowActionsInCompactView(0, 1))
        .build()

    private fun playingNotification(e: Editor, playing: Boolean) = base()
        .setSmallIcon(R.drawable.ic_play)
        .setContentTitle(e.title)
        .setOngoing(playing)
        .addAction(
            if (playing) action(R.drawable.ic_pause, getString(R.string.pause), ACTION_PAUSE)
            else action(R.drawable.ic_play, getString(R.string.play), ACTION_PLAY),
        )
        .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0))
        .build()

    override fun onDestroy() {
        hold(false)
        session.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL = "audio"
        private const val ID = 1
        private const val ACTION_PLAY = "play"
        private const val ACTION_PAUSE = "pause"
        private const val ACTION_PAUSE_RECORDING = "pauseRecording"
        private const val ACTION_STOP_RECORDING = "stopRecording"

        /** Takes down a paused notification left from the background. */
        fun clear(context: Context) = context.getSystemService(NotificationManager::class.java).cancel(ID)

        /** Tells the service to look at the editor again, starting it if it's needed. */
        fun update(context: Context, needed: Boolean) {
            val intent = Intent(context, AudioService::class.java)
            if (needed) context.startForegroundService(intent)
            else runCatching { context.startService(intent) } // Not running, or not allowed to start: nothing to do.
        }
    }
}
