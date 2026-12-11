package com.earthpanda.qishuimusictv

import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Uri
import android.net.Network
import android.net.NetworkCapabilities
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
    private var artworkRetryTrackId: String? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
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
        registerNetworkRecovery()
        scope.launch {
            MusicPlayback.changes.collect {
                runCatching { sendState() }
                    .onFailure { Log.w("MusicContentService", "state update failed: ${it.javaClass.simpleName}") }
            }
        }
    }

    override fun onBind(intent: Intent): IBinder? {
        if (intent.action != "com.gentv.tv.home.BIND_CONTENT") return null
        Log.i(TAG, "Content host connected")
        bound = true
        return messenger.binder
    }

    override fun onUnbind(intent: Intent): Boolean {
        Log.i(TAG, "Content host disconnected")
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
        networkCallback?.let { callback ->
            runCatching { connectivityManager().unregisterNetworkCallback(callback) }
        }
        networkCallback = null
        scope.cancel()
        MusicPlayback.desktop(this, false)
        super.onDestroy()
    }

    private fun receive(message: Message): Boolean {
        if (!bound) return true
        try {
            val host = homeHost(message.sendingUid) ?: run {
                Log.w(TAG, "Content host rejected")
                return true
            }
            val data = message.data
            if (message.what == 1) {
                val target = ComponentName.unflattenFromString(data.getString("component").orEmpty())
                if (data.getInt("protocolMajor") != 1 || target != ComponentName(this, MainActivity::class.java)) {
                    Log.w(TAG, "Content request rejected")
                    return true
                }
                val callback = message.replyTo ?: return true
                val music = data.getInt("musicPlayer") == 1
                session = Session(message.sendingUid, host, message.arg1, callback, music, music && data.getInt("musicSeek") == 1)
                Log.i(TAG, "Content session accepted music=$music")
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
        } catch (error: Exception) {
            Log.w(TAG, "Content message failed: ${error.javaClass.simpleName}")
            detachHost()
        }
        return true
    }

    private fun detachHost() {
        val keepPlaying = MusicPlayback.wantsPlayback
        clearSession(cancelStarting = !keepPlaying)
        MusicPlayback.desktop(this, false, keepPlaying)
    }

    private fun homeHost(uid: Int): String? {
        if (uid < 0) return null
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        return packageManager.queryIntentActivities(home, 0)
            .firstOrNull { it.activityInfo.applicationInfo.uid == uid }
            ?.activityInfo
            ?.packageName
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
        if (artworkRetryTrackId != track?.id) artworkRetryTrackId = null
        artwork?.let { revokeUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        artwork = null
        val candidates = listOfNotNull(track?.largeCover, track?.cover).filter { it.startsWith("https://") }.distinct()
        artworkPending = candidates.isNotEmpty()
        if (!artworkPending) {
            artworkRetryTrackId = null
            return
        }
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
            } catch (error: Exception) {
                Log.w(TAG, "Artwork download failed: ${error.javaClass.simpleName}")
                null
            }
            if (artworkTrack == track) {
                artworkPending = false
                artwork = file?.let { FileProvider.getUriForFile(this@MusicContentService, "$packageName.artwork", it) }
                artworkRetryTrackId = if (artwork == null && candidates.isNotEmpty()) track?.id else null
                sendState()
            }
        }
    }

    private fun writeArtwork(url: String, target: File): Boolean {
        val glide = Glide.with(applicationContext)
        val image = glide.asBitmap().load(url).downsample(DownsampleStrategy.AT_MOST).submit(720, 720)
        return try {
            target.outputStream().use { image.get().compress(Bitmap.CompressFormat.JPEG, 94, it) }
        } catch (error: ExecutionException) {
            Log.w(TAG, "Artwork request failed: ${error.cause?.javaClass?.simpleName ?: error.javaClass.simpleName}")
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
        } catch (error: Exception) {
            Log.w(TAG, "Content callback failed: ${error.javaClass.simpleName}")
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
        artworkRetryTrackId = null
        artwork?.let { revokeUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        artwork = null
    }

    private fun registerNetworkRecovery() {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                main.post(::retryMissingArtwork)
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    main.post(::retryMissingArtwork)
                }
            }
        }
        try {
            connectivityManager().registerDefaultNetworkCallback(callback)
            networkCallback = callback
        } catch (error: RuntimeException) {
            Log.w(TAG, "Network recovery unavailable: ${error.javaClass.simpleName}")
        }
    }

    private fun retryMissingArtwork() {
        session?.takeIf { it.music } ?: return
        val track = MusicPlayback.currentTrack ?: return
        if (artwork != null || artworkRetryTrackId != track.id) return
        artworkTrack = null
        updateArtwork(track)
        sendState()
    }

    private fun connectivityManager() =
        getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager

    private companion object {
        const val TAG = "MusicContentService"
    }
}
