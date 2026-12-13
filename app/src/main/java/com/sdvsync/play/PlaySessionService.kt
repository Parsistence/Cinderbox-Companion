package com.sdvsync.play

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.sdvsync.MainActivity
import com.sdvsync.R
import com.sdvsync.cinderbox.CinderboxPaths
import com.sdvsync.logging.AppLogger
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject

/**
 * Runs while the player is in the game and uploads each save as soon as the game has written it.
 *
 * It watches the save files rather than the game's process, so it needs no root. It can't tell when
 * the game closes, but doesn't need to: the game only saves at the end of an in-game day, and
 * anything missed is picked up by the next Play.
 */
class PlaySessionService : Service() {

    companion object {
        private const val TAG = "PlaySession"
        private const val CHANNEL_STATUS = "play_session"
        private const val CHANNEL_ALERTS = "play_session_alerts"
        private const val NOTIFICATION_STATUS = 20
        private const val NOTIFICATION_ALERT = 21
        private const val ACTION_FINISH = "com.sdvsync.play.FINISH"

        private const val POLL_MS = 5_000L
        private const val MAX_RETRY_MS = 5 * 60_000L
        private val IDLE_STOP_MS = TimeUnit.HOURS.toMillis(3)
        private val WAKE_LOCK_MS = TimeUnit.MINUTES.toMillis(3)

        private val _active = MutableStateFlow(false)
        val active: StateFlow<Boolean> = _active.asStateFlow()

        /** Must be called while the app is in the foreground. */
        fun start(context: Context) =
            ContextCompat.startForegroundService(context, Intent(context, PlaySessionService::class.java))

        fun stop(context: Context) {
            context.stopService(Intent(context, PlaySessionService::class.java))
        }
    }

    private val engine: PlaySyncEngine by inject()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val watcher = SaveFolderWatcher(File(CinderboxPaths.SAVES_DIR))
    private val backedUp = mutableSetOf<String>()
    private var watchJob: Job? = null
    private var finishJob: Job? = null
    private lateinit var wakeLock: PowerManager.WakeLock

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels()
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_STATUS,
            statusNotification(getString(R.string.play_session_watching)),
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        )
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "sdvsync:play-upload")
            .apply { setReferenceCounted(false) }
        _active.value = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (watchJob == null) watchJob = scope.launch { watch() }
        if (intent?.action == ACTION_FINISH) finish()
        return START_STICKY
    }

    override fun onDestroy() {
        _active.value = false
        scope.cancel()
        if (wakeLock.isHeld) wakeLock.release()
        super.onDestroy()
    }

    private suspend fun watch() {
        // uptimeMillis doesn't count sleep, so a session survives the device sleeping overnight.
        var lastActivity = SystemClock.uptimeMillis()
        var retryDelay = POLL_MS
        var retryAt = 0L

        while (scope.isActive) {
            val wasPending = watcher.hasPending
            val change = watcher.poll()
            val now = SystemClock.uptimeMillis()

            if (watcher.hasPending && !wasPending) {
                // Sleeping right after the day ends is common, so stay awake long enough to upload.
                wakeLock.acquire(WAKE_LOCK_MS)
                lastActivity = now
            }

            if (change != null && now >= retryAt) {
                if (upload()) {
                    watcher.markHandled(change)
                    retryDelay = POLL_MS
                    lastActivity = SystemClock.uptimeMillis()
                } else {
                    retryDelay = (retryDelay * 2).coerceAtMost(MAX_RETRY_MS)
                    retryAt = SystemClock.uptimeMillis() + retryDelay
                }
                if (!watcher.hasPending && wakeLock.isHeld) wakeLock.release()
            }

            if (now - lastActivity > IDLE_STOP_MS) {
                AppLogger.i(TAG, "No saves for a long time, ending the session")
                stopSelf()
                return
            }
            delay(POLL_MS)
        }
    }

    /** Returns false if it should be tried again later. */
    private suspend fun upload(): Boolean = try {
        val report = engine.sync(allowPull = false, backedUp = backedUp, onProgress = ::updateStatus)
        when {
            report.errors.isNotEmpty() -> {
                updateStatus(getString(R.string.play_session_retrying, report.errors.first()))
                false
            }
            report.conflicts.isNotEmpty() || report.waitingForPull.isNotEmpty() -> {
                // Retrying can't fix these; the player has to decide in the app.
                val names = report.conflicts.map { it.saveFolderName.substringBeforeLast('_') } + report.waitingForPull
                alert(getString(R.string.play_session_conflict, names.joinToString(", ")))
                updateStatus(getString(R.string.play_session_needs_attention))
                true
            }
            else -> {
                getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ALERT)
                updateStatus(report.transferred.firstOrNull() ?: getString(R.string.play_session_watching))
                true
            }
        }
    } catch (e: Exception) {
        if (!scope.isActive) throw e
        AppLogger.w(TAG, "Upload failed, will retry: ${e.message}")
        updateStatus(getString(R.string.play_session_retrying, e.message ?: e.javaClass.simpleName))
        false
    }

    private fun finish() {
        if (finishJob?.isActive == true) return
        finishJob = scope.launch {
            wakeLock.acquire(WAKE_LOCK_MS)
            // On failure keep watching, so the upload is still retried.
            if (upload()) stopSelf()
        }
    }

    private fun createChannels() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_STATUS,
                getString(R.string.play_session_channel),
                NotificationManager.IMPORTANCE_LOW
            )
        )
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ALERTS,
                getString(R.string.play_session_alert_channel),
                NotificationManager.IMPORTANCE_HIGH
            )
        )
    }

    private fun openAppIntent() = PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE
    )

    private fun statusNotification(text: String): Notification {
        val finish = PendingIntent.getService(
            this,
            1,
            Intent(this, PlaySessionService::class.java).setAction(ACTION_FINISH),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_STATUS)
            .setContentTitle(getString(R.string.play_session_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setContentIntent(openAppIntent())
            .addAction(0, getString(R.string.play_finish), finish)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun updateStatus(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_STATUS, statusNotification(text))
    }

    private fun alert(text: String) {
        val notification = NotificationCompat.Builder(this, CHANNEL_ALERTS)
            .setContentTitle(getString(R.string.play_conflict_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentIntent(openAppIntent())
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ALERT, notification)
    }
}
