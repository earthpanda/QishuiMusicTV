package com.earthpanda.qishuimusictv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Owns the foreground playback lifetime independently from any home-screen binding. */
class MusicPlaybackService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var foreground = false
    private var lastNotificationKey: String? = null

    override fun onCreate() {
        super.onCreate()
        MusicPlayback.initialize(this)
        runCatching {
            notificationManager().createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW),
            )
        }.onFailure { Log.w(TAG, "notification channel unavailable: ${it.javaClass.simpleName}") }
        scope.launch {
            MusicPlayback.changes.collect {
                runCatching { updateNotification() }
                    .onFailure { Log.w(TAG, "foreground update failed: ${it.javaClass.simpleName}") }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        runCatching { updateNotification() }
            .onFailure { Log.w(TAG, "start notification failed: ${it.javaClass.simpleName}") }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (foreground) runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        foreground = false
        MusicPlayback.background(this, false)
        scope.cancel()
        super.onDestroy()
    }

    private fun updateNotification() {
        val wantsPlayback = MusicPlayback.wantsPlayback && !MusicPlayback.playbackFailed
        if (!wantsPlayback) {
            if (foreground) runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            foreground = false
            MusicPlayback.background(this, false)
            stopSelf()
            return
        }

        val track = MusicPlayback.currentTrack
        val key = buildString {
            append(track?.id.orEmpty())
            append('|').append(track?.title.orEmpty())
            append('|').append(track?.artistName.orEmpty())
        }
        if (foreground && key == lastNotificationKey) return

        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP,
            ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_media_play)
            .setContentTitle(track?.title?.ifBlank { null } ?: getString(R.string.music_home_loading))
            .setContentText(track?.artistName?.ifBlank { null } ?: getString(R.string.app_name))
            .setContentIntent(open)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setShowWhen(false)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            foreground = true
            MusicPlayback.background(this, true)
            lastNotificationKey = key
        } catch (error: RuntimeException) {
            Log.w(TAG, "foreground rejected: ${error.javaClass.simpleName}")
            MusicPlayback.background(this, false)
            stopSelf()
        }
    }

    private fun notificationManager() = getSystemService(NOTIFICATION_SERVICE) as NotificationManager

    private companion object {
        const val TAG = "MusicPlaybackService"
        const val CHANNEL_ID = "music-playback"
        const val NOTIFICATION_ID = 1
    }
}
