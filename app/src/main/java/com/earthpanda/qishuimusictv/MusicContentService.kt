package com.earthpanda.qishuimusictv

import android.app.Service
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.util.Log
import androidx.core.content.FileProvider
import com.ai.playback.PlaybackPhase
import com.bumptech.glide.Glide
import com.bumptech.glide.load.resource.bitmap.DownsampleStrategy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ExecutionException

class MusicArtworkProvider : FileProvider()

class MusicContentService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val messenger = Messenger(Handler(Looper.getMainLooper(), ::receive))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var session: Session? = null
    private var bound = false
    private var lastState: String? = null
    private var artworkJob: Job? = null
    private var artworkTrack: Track? = null
    private var artwork: Uri? = null
    private var artworkPending = false
    private var foreground = false
    private var started = false
    private var startRequestFailed = false
    private var lastNotificationKey: String? = null
    private val expire = Runnable {
        MusicPlayback.desktop(this, false, MusicPlayback.wantsPlayback)
        if (!bound && !MusicPlayback.wantsPlayback) stopSelf()
    }

    private data class Session(
        val uid: Int,
        val hostPackage: String,
        val token: Int,
        val callback: Messenger,
        val music: Boolean,
        val seek: Boolean,
    )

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
                runCatching { updatePlaybackNotification() }
                    .onFailure { Log.w(TAG, "foreground update failed: ${it.javaClass.simpleName}") }
                runCatching { sendState() }
                    .onFailure { Log.w(TAG, "state update failed: ${it.javaClass.simpleName}") }
            }
        }
    }

    override fun onBind(intent: Intent): IBinder? {
        if (intent.action != "com.gentv.tv.home.BIND_CONTENT") return null
        bound = true
        return messenger.binder
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    override fun onUnbind(intent: Intent): Boolean {
        bound = false
        val keepPlaying = MusicPlayback.wantsPlayback
        clearSession(cancelStarting = !keepPlaying)
        main.postDelayed(expire, 1_200)
        return true
    }

    override fun onRebind(intent: Intent) {
        bound = true
    }

    override fun onDestroy() {
        clearSession()
        if (foreground) stopForeground(STOP_FOREGROUND_REMOVE)
        foreground = false
        MusicPlayback.background(this, false)
        scope.cancel()
        MusicPlayback.desktop(this, false)
        super.onDestroy()
    }

    private fun receive(message: Message): Boolean {
        if (!bound) return true
        try {
            val host = defaultHome(message.sendingUid) ?: return true
            val data = message.data
            if (message.what == 1) {
                val target = ComponentName.unflattenFromString(data.getString("component").orEmpty())
                if (data.getInt("protocolMajor") != 1 || target != ComponentName(this, MainActivity::class.java)) return true
                val callback = message.replyTo ?: return true
                val music = data.getInt("musicPlayer") == 1
                session = Session(message.sendingUid, host, message.arg1, callback, music, music && data.getInt("musicSeek") == 1)
                lastState = null
                main.removeCallbacks(expire)
                MusicPlayback.desktop(this, music)
                send(2, "snapshot", snapshot(music))
                sendState()
                if (music) MusicPlayback.prepareStartingQueue()
            } else if (message.what == 5) {
                val active = session ?: return true
                if (!active.music || active.uid != message.sendingUid || active.token != message.arg1) return true
                when (data.getString("action")) {
                    "start" -> MusicPlayback.playStartingQueue()
                    "play" -> if (MusicPlayback.song != null) MusicPlayback.setPlaying(true)
                    "pause" -> MusicPlayback.setPlaying(false)
                    "previous" -> MusicPlayback.step(-1)
                    "next" -> MusicPlayback.step(1)
                    "seek" -> MusicPlayback.seek(data.getInt("position", 0).coerceAtLeast(0) * 1_000L)
                }
            }
        } catch (_: Exception) {
            detachHost()
        }
        return true
    }

    private fun updatePlaybackNotification() {
        val wantsPlayback = MusicPlayback.wantsPlayback && !MusicPlayback.playbackFailed
        if (!wantsPlayback) {
            if (foreground) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                MusicPlayback.background(this, false)
                foreground = false
                startRequestFailed = false
                lastNotificationKey = null
                if (!bound && session == null) stopSelf()
            }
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
        if (!foreground) {
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
                foreground = true
                MusicPlayback.background(this, true)
            } catch (error: RuntimeException) {
                Log.w(TAG, "foreground notification rejected: ${error.javaClass.simpleName}")
                MusicPlayback.background(this, false)
                return
            }
        }
        if (!started && !startRequestFailed) {
            try {
                startForegroundService(Intent(this, MusicContentService::class.java))
                started = true
            } catch (error: RuntimeException) {
                startRequestFailed = true
                Log.w(TAG, "started service rejected: ${error.javaClass.simpleName}")
            }
        }
        lastNotificationKey = key
    }

    private fun notificationManager() = getSystemService(NOTIFICATION_SERVICE) as NotificationManager

    private fun detachHost() {
        val keepPlaying = MusicPlayback.wantsPlayback
        clearSession(cancelStarting = !keepPlaying)
        MusicPlayback.desktop(this, false, keepPlaying)
    }

    private fun defaultHome(uid: Int): String? {
        if (uid < 0) return null
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val info = packageManager.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo
        return info?.takeIf { it.applicationInfo.uid == uid }?.packageName
    }

    private fun snapshot(music: Boolean): String {
        val target = ComponentName(this, MainActivity::class.java).flattenToShortString()
        val background = "android.resource://$packageName/" + R.drawable.music_background_default
        val item = JSONObject().put("id", "music-player").put("title", getString(R.string.music_home_open))
            .put("activity", target).put("actionId", "hot-chart")
        val snapshot = JSONObject().put("protocolMajor", 1).put("snapshotId", "music-home")
            .put("template", if (music) "music_player" else "feature")
            .put("title", getString(R.string.app_name)).put("background", background)
            .put("privacy", "public").put("ttlSeconds", 30).put("items", JSONArray().apply { if (music) put(item) })
        if (music) {
            val labels = JSONObject()
                .put("idleTitle", getString(R.string.music_home_empty))
                .put("start", getString(R.string.music_home_start))
                .put("loading", getString(R.string.music_home_loading))
                .put("unavailable", getString(R.string.music_home_unavailable))
                .put("play", getString(R.string.music_home_play))
                .put("pause", getString(R.string.music_home_pause))
                .put("previous", getString(R.string.music_home_previous))
                .put("next", getString(R.string.music_home_next))
                .put("noLyrics", getString(R.string.music_home_no_lyrics))
            snapshot.put("musicLabels", labels)
        }
        return snapshot.toString()
    }

    private fun sendState() {
        val active = session?.takeIf { it.music } ?: return
        val song = MusicPlayback.song
        val track = if (MusicPlayback.playbackFailed) null else MusicPlayback.currentTrack
        if (track != artworkTrack) updateArtwork(track)
        val player = MusicPlayback.player?.state?.value
        val position = player?.positionMs?.coerceAtLeast(0) ?: 0
        val index = if (track != null && MusicPlayback.lyrics.isNotEmpty()) MusicPlayback.lyricIndex(position) else -1
        val lines = MusicPlayback.lyrics
        val window = JSONArray()
        val start = if (index >= 0) index - 2 else 0
        for (offset in 0..4) window.put(clean(lines.getOrNull(start + offset)?.text, 100))
        val activeQueue = MusicPlayback.currentQueue
        val queueIndex = activeQueue.indexOfFirst { it.id == track?.id }
        val canSwitch = activeQueue.size > 1 && queueIndex >= 0
        val status = when {
            MusicPlayback.startingRequested -> "loading"
            song == null || track == null -> "idle"
            MusicPlayback.playbackLoading -> "loading"
            player?.phase == PlaybackPhase.PLAYING -> "playing"
            else -> "paused"
        }
        val duration = ((player?.durationMs ?: track?.durationMs ?: 0) / 1000).coerceIn(0, 172800)
        val seekable = active.seek && player?.seekable == true && duration > 0 &&
            player?.phase in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED, PlaybackPhase.BUFFERING)
        val payload = JSONObject().put("title", clean(track?.title, 80)).put("artist", clean(track?.artistName, 100))
            .put("status", status)
            .put("position", position / 1000).put("duration", duration)
            .put("lines", window).put("activeLine", if (index >= 0) 2 else -1)
            .put("previous", canSwitch).put("next", canSwitch)
            .put("imagePending", artworkPending).put("seekable", seekable)
        if (track == null && (MusicPlayback.startingUnavailable || MusicPlayback.playbackFailed)) {
            payload.put("notice", getString(R.string.music_home_unavailable))
        }
        artwork?.let { uri ->
            try {
                grantUriPermission(active.hostPackage, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                payload.put("image", uri.toString())
            } catch (_: SecurityException) {
                // The cover is optional when the host no longer has access.
            }
        }
        val state = payload.toString()
        if (state == lastState) return
        lastState = state
        send(4, "state", state)
    }

    private fun updateArtwork(track: Track?) {
        artworkJob?.cancel()
        artworkTrack = track
        artwork?.let { revokeUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        artwork = null
        val candidates = listOfNotNull(track?.largeCover, track?.cover).filter { it.startsWith("https://") }.distinct()
        artworkPending = candidates.isNotEmpty()
        if (!artworkPending) return
        artworkJob = scope.launch {
            val file = try {
                runInterruptible(Dispatchers.IO) {
                    val directory = File(cacheDir, "music-artwork").apply { mkdirs() }
                    val target = File.createTempFile("track-", ".jpg", directory)
                    try {
                        check(candidates.any { writeArtwork(it, target) })
                        check(target.length() in 1..2L * 1024 * 1024)
                        directory.listFiles()?.sortedByDescending { it.lastModified() }?.drop(8)?.forEach { it.delete() }
                        target
                    } catch (error: Exception) {
                        target.delete()
                        throw error
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (artworkTrack == track) {
                artworkPending = false
                artwork = file?.let { FileProvider.getUriForFile(this@MusicContentService, "$packageName.artwork", it) }
                sendState()
            }
        }
    }

    private fun writeArtwork(url: String, target: File): Boolean {
        val glide = Glide.with(applicationContext)
        val image = glide.asBitmap().load(url).downsample(DownsampleStrategy.AT_MOST).submit(720, 720)
        return try {
            target.outputStream().use { image.get().compress(Bitmap.CompressFormat.JPEG, 94, it) }
        } catch (_: ExecutionException) {
            false
        } finally {
            main.post { glide.clear(image) }
        }
    }

    private fun clean(text: String?, limit: Int): String = text.orEmpty()
        .filterNot { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }.trim().take(limit)

    private fun send(what: Int, key: String, value: String) {
        val active = session ?: return
        try {
            active.callback.send(Message.obtain(null, what).apply {
                arg1 = active.token
                data = Bundle().apply { putString(key, value) }
            })
        } catch (_: Exception) {
            detachHost()
        }
    }

    private fun clearSession(cancelStarting: Boolean = true) {
        if (cancelStarting && session?.music == true) MusicPlayback.cancelStartingRequest()
        session = null
        lastState = null
        artworkJob?.cancel()
        artworkTrack = null
        artworkPending = false
        artwork?.let { revokeUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        artwork = null
    }

    private companion object {
        const val TAG = "MusicContentService"
        const val CHANNEL_ID = "music-playback"
        const val NOTIFICATION_ID = 1
    }
}
