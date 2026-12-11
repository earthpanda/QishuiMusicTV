package com.earthpanda.qishuimusictv

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.ai.playback.AndroidPlayer
import com.ai.playback.CommandResult
import com.ai.playback.NetworkRedirectResolver
import com.ai.playback.NetworkRedirectResult
import com.ai.playback.PlaybackOptions
import com.ai.playback.PlaybackPhase
import com.ai.playback.PlaybackSnapshot
import com.ai.playback.SeekMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull

internal data class Lyric(val atMs: Long, val text: String)

/** Maintains one playback queue and player for all entry points. State is updated on the main thread. */
internal object MusicPlayback {
    private lateinit var app: Context
    private val repo = SodaRepository()
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val foregroundOwners = mutableSetOf<Any>()
    private val backgroundPause = Runnable { if (!allowed) setPlaying(false) }
    private var desktopOwner: Any? = null
    private var backgroundOwner: Any? = null
    private var request: Job? = null
    private var chartPreparation: Job? = null
    private var lyricsRequest: Job? = null
    private var lyricsTrackId: String? = null
    private var startingQueue = emptyList<Track>()
    private var startingIndex = 0
    val startingTrack: Track? get() = startingQueue.getOrNull(startingIndex)
    val currentTrack: Track? get() = song ?: startingTrack
    val currentQueue: List<Track> get() = if (song != null) queue else startingQueue
    var startingRequested = false
        private set
    var startingUnavailable = false
        private set
    private var preparedAt = -60_000L
    private var playRequested = false
    val playbackRequested: Boolean get() = playRequested
    val wantsPlayback: Boolean get() = startingRequested || playRequested
    val changes = MutableStateFlow(0L)
    private val allowed: Boolean
        get() = foregroundOwners.isNotEmpty() || desktopOwner != null || backgroundOwner != null
    var generation = 0
        private set
    var song: Track? = null
        private set
    var queue: List<Track> = emptyList()
        private set
    var player: AndroidPlayer? = null
        private set
    var playbackLoading = false
        private set
    var playbackFailed = false
        private set
    var lyricsLoading = false
        private set
    var note = ""
        private set
    var lyrics: List<Lyric> = emptyList()
        private set
    var lyricOffsetMs: Long? = null
        private set

    fun initialize(context: Context) {
        app = context.applicationContext
    }

    private fun ensurePlaybackService() {
        if (!::app.isInitialized) return
        try {
            app.startForegroundService(Intent(app, MusicPlaybackService::class.java))
        } catch (error: RuntimeException) {
            Log.w("MusicPlayback", "Playback service start rejected: ${error.javaClass.simpleName}")
        }
    }

    fun foreground(owner: Any, visible: Boolean) {
        if (visible) foregroundOwners.add(owner) else foregroundOwners.remove(owner)
        main.removeCallbacks(backgroundPause)
        if (!allowed) main.postDelayed(backgroundPause, 900)
    }

    fun background(owner: Any, active: Boolean) {
        if (active) {
            backgroundOwner = owner
            main.removeCallbacks(backgroundPause)
        } else if (backgroundOwner === owner) {
            backgroundOwner = null
            if (!allowed) main.postDelayed(backgroundPause, 900)
        }
    }

    fun desktop(owner: Any, active: Boolean, keepPlaying: Boolean = false) {
        if (active) {
            desktopOwner = owner
            main.removeCallbacks(backgroundPause)
        } else if (desktopOwner === owner) {
            desktopOwner = null
            if (!keepPlaying) {
                cancelStartingRequest()
                if (!allowed) setPlaying(false)
            }
        }
    }

    fun play(track: Track, newQueue: List<Track>? = null) {
        if (!allowed) return
        cancelStartingRequest()
        lyricsRequest?.cancel()
        lyricsRequest = null
        lyricsTrackId = track.id
        if (newQueue != null) queue = newQueue
        song = track
        playRequested = true
        ensurePlaybackService()
        note = ""
        val keepPreparedLyrics = lyricsTrackId == track.id && lyrics.isNotEmpty()
        if (!keepPreparedLyrics) {
            lyrics = emptyList()
            lyricOffsetMs = null
        }
        playbackLoading = true
        playbackFailed = false
        lyricsLoading = !keepPreparedLyrics
        val token = ++generation
        request?.cancel()
        closePlayer()
        publish()
        request = scope.launch { startStream(track, token) }
    }

    fun prepareStartingQueue() {
        if (desktopOwner == null) return
        if (song != null) {
            startingUnavailable = false
            publish()
            return
        }
        if (startingQueue.isNotEmpty()) {
            startingUnavailable = false
            startingTrack?.let(::prepareLyrics)
            publish()
            return
        }
        if (queue.isNotEmpty()) {
            startingQueue = queue
            startingIndex = 0
            startingUnavailable = false
            preparedAt = SystemClock.elapsedRealtime()
            startingTrack?.let(::prepareLyrics)
            publish()
            return
        }
        if (chartPreparation?.isActive == true) return
        if (SystemClock.elapsedRealtime() - preparedAt < 60_000L) {
            startingTrack?.let(::prepareLyrics)
            return
        }
        chartPreparation = scope.launch {
            val chartTracks = runInterruptible(Dispatchers.IO) {
                repo.charts.take(2).firstNotNullOfOrNull { chart ->
                    try {
                        repo.chart(chart.id).takeIf { it.isNotEmpty() }
                    } catch (error: Exception) {
                        Log.w("MusicPlayback", "Starting chart ${chart.id} failed: ${error.javaClass.simpleName}")
                        null
                    }
                }.orEmpty()
            }
            val tracks = chartTracks.ifEmpty {
                try {
                    runInterruptible(Dispatchers.IO) { repo.feed(null) }
                } catch (error: Exception) {
                    Log.w("MusicPlayback", "Starting queue fallback failed: ${error.javaClass.simpleName}")
                    emptyList()
                }
            }
            startingQueue = tracks
            startingIndex = 0
            startingUnavailable = tracks.isEmpty()
            if (tracks.isNotEmpty()) {
                preparedAt = SystemClock.elapsedRealtime()
                Log.i("MusicPlayback", "Starting queue ready: ${tracks.size} tracks")
            } else {
                Log.w("MusicPlayback", "Starting queue unavailable after chart and recommendation fallback")
            }
            val first = startingTrack
            if (startingRequested && desktopOwner != null && song == null && first != null) {
                play(first, tracks)
            } else {
                cancelStartingRequest()
                first?.let(::prepareLyrics)
                publish()
            }
        }
    }

    private fun prepareLyrics(track: Track) {
        if (desktopOwner == null || song != null) return
        if (lyricsTrackId == track.id && (lyrics.isNotEmpty() || lyricsLoading)) return
        lyricsRequest?.cancel()
        lyricsTrackId = track.id
        lyrics = emptyList()
        lyricOffsetMs = null
        lyricsLoading = true
        publish()
        lyricsRequest = scope.launch {
            val stream = try {
                runInterruptible(Dispatchers.IO) {
                    repo.streamBases.firstNotNullOfOrNull { origin ->
                        try {
                            repo.stream(track, origin)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            null
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("MusicPlayback", "Lyrics preparation failed: ${error.javaClass.simpleName}")
                null
            }
            if (desktopOwner != null && song == null && startingTrack?.id == track.id) {
                if (stream != null) showStreamLyrics(stream) else lyricsLoading = false
                publish()
            } else {
                lyricsLoading = false
            }
        }
    }

    fun playStartingQueue() {
        if (desktopOwner == null) return
        if (song != null) {
            if (player?.state?.value?.phase != PlaybackPhase.PLAYING) setPlaying(true)
            return
        }
        val first = startingTrack
        if (first != null) {
            play(first, startingQueue)
            return
        }
        if (startingRequested) return
        startingRequested = true
        startingUnavailable = false
        ensurePlaybackService()
        prepareStartingQueue()
        publish()
    }

    fun cancelStartingRequest() {
        startingRequested = false
    }

    fun step(delta: Int) {
        val activeQueue = currentQueue
        val index = activeQueue.indexOfFirst { it.id == currentTrack?.id }
        if (activeQueue.size < 2) return
        val targetIndex = Math.floorMod((if (index >= 0) index else 0) + delta, activeQueue.size)
        val target = activeQueue[targetIndex]
        if (song != null) {
            play(target)
        } else {
            startingIndex = targetIndex
            lyricsRequest?.cancel()
            lyricsTrackId = null
            lyrics = emptyList()
            lyricOffsetMs = null
            lyricsLoading = true
            prepareLyrics(target)
            publish()
        }
    }

    fun seek(positionMs: Long) {
        val active = player ?: return
        val state = active.state.value
        val duration = state.durationMs?.takeIf { it > 0 } ?: return
        if (!state.seekable || state.phase !in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED, PlaybackPhase.BUFFERING)) return
        val target = positionMs.coerceIn(0L, (duration - 1_000L).coerceAtLeast(0L))
        if (active.seekTo(target, SeekMode.ACCURATE) is CommandResult.Accepted) publish()
    }

    fun setPlaying(play: Boolean) {
        if (play && !allowed) return
        playRequested = play
        if (play && song != null) ensurePlaybackService()
        val active = player
        if (!play) {
            active?.pause()
        } else if (active == null || active.state.value.phase in setOf(PlaybackPhase.FAILED, PlaybackPhase.ENDED, PlaybackPhase.IDLE)) {
            if (!playbackLoading) song?.let { play(it) }
        } else {
            active.play()
        }
        publish()
    }

    fun toggle() {
        val phase = player?.state?.value?.phase
        setPlaying(if (playbackLoading) !playRequested else phase != PlaybackPhase.PLAYING)
    }

    fun lyricIndex(position: Long): Int =
        lyricOffsetMs?.let { offset -> lyrics.indexOfLast { it.atMs <= position + offset } } ?: -1

    private fun publish() { changes.value++ }

    private suspend fun startStream(song: Track, token: Int) {
        val attempted = mutableSetOf<String>()
        var previousStream: Stream? = null
        var position = 0L
        for ((sourceIndex, origin) in repo.streamBases.withIndex()) {
            val stream = try {
                runInterruptible(Dispatchers.IO) { repo.stream(song, origin) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("MusicPlayback", "Playback info source=$sourceIndex failed: ${error.javaClass.simpleName}")
                continue
            }
            if (token != generation) return
            if (previousStream != null && stream != previousStream) {
                val sameTimeline = stream.preview != null && stream.preview == previousStream.preview &&
                    stream.lyricOffsetMs != null && stream.lyricOffsetMs == previousStream.lyricOffsetMs &&
                    stream.durationMs != null && previousStream.durationMs != null &&
                    kotlin.math.abs(stream.durationMs - previousStream.durationMs) <= 500L
                if (!sameTimeline) position = 0L
            }
            previousStream = stream
            showStreamLyrics(stream)
            for ((urlIndex, url) in stream.urls.withIndex()) {
                if (!attempted.add(url)) continue
                playbackLoading = true
                publish()
                val ended = try {
                    tryPlayback(url, sourceIndex, urlIndex, position) { state ->
                        if (state.phase == PlaybackPhase.PLAYING || state.phase == PlaybackPhase.PAUSED) {
                            position = state.positionMs
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.w("MusicPlayback", "Playback attempt failed: ${error.javaClass.simpleName}")
                    false
                }
                if (ended) {
                    main.post {
                        if (token == generation && allowed && playRequested) {
                            val index = queue.indexOfFirst { it.id == song.id }
                            val next = if (index >= 0) queue[(index + 1) % queue.size] else song
                            play(next)
                        }
                    }
                    return
                }
            }
        }
        lyricsLoading = false
        playbackLoading = false
        playbackFailed = true
        note = if (attempted.isEmpty()) "暂时无法获取可播放的音频" else "播放失败，请稍后重试"
        publish()
    }

    private fun showStreamLyrics(stream: Stream) {
        lyricsLoading = false
        val offset = stream.lyricOffsetMs
        lyricOffsetMs = offset
        val allLyrics = parseLyrics(stream.lyrics)
        lyrics = if (offset != null && stream.preview == true && stream.durationMs != null) {
            val first = allLyrics.indexOfLast { it.atMs <= offset }.coerceAtLeast(0)
            allLyrics.drop(first).takeWhile { it.atMs < offset + stream.durationMs }
        } else allLyrics
        note = when (stream.preview) {
            true -> if (offset == null) "试听 · 歌词时间待确认" else "试听"
            false -> "汽水音乐"
            null -> "播放时长待确认"
        }
    }

    private suspend fun tryPlayback(
        url: String,
        sourceIndex: Int,
        urlIndex: Int,
        position: Long,
        onState: (PlaybackSnapshot) -> Unit,
    ): Boolean {
        val resolved = withTimeoutOrNull(6_000L) { NetworkRedirectResolver.resolve(url) }
        if (resolved !is NetworkRedirectResult.Resolved) {
            val failure = resolved as? NetworkRedirectResult.Failed
            Log.w("MusicPlayback", "Media source=$sourceIndex candidate=$urlIndex unavailable: ${failure?.reason ?: "timeout"}, status=${failure?.httpStatus}")
            return false
        }
        val created = AndroidPlayer.create(app, videoEnabled = false)
        player = created
        fun update(state: PlaybackSnapshot) {
            playbackLoading = state.phase in setOf(PlaybackPhase.IDLE, PlaybackPhase.PREPARING, PlaybackPhase.BUFFERING)
            if (state.phase == PlaybackPhase.PLAYING && (!allowed || !playRequested)) created.pause()
            onState(state)
            publish()
        }
        try {
            val options = PlaybackOptions(startPositionMs = position, playWhenReady = allowed && playRequested)
            val result = created.loadNetwork(resolved.uri, options)
            if (result is CommandResult.Rejected) {
                Log.w("MusicPlayback", "Media load rejected: ${result.failure.code}")
                return false
            }
            val initial = withTimeoutOrNull(12_000L) {
                created.state.first { state ->
                    update(state)
                    state.phase in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED, PlaybackPhase.FAILED, PlaybackPhase.ENDED)
                }
            }
            if (initial == null) {
                Log.w("MusicPlayback", "Media source=$sourceIndex candidate=$urlIndex startup timed out")
                return false
            }
            val terminal = if (initial.phase == PlaybackPhase.FAILED || initial.phase == PlaybackPhase.ENDED) initial else {
                if (sourceIndex > 0 || urlIndex > 0) Log.i("MusicPlayback", "Media source=$sourceIndex candidate=$urlIndex ready")
                created.state.first { state ->
                    update(state)
                    state.phase == PlaybackPhase.FAILED || state.phase == PlaybackPhase.ENDED
                }
            }
            if (terminal.phase == PlaybackPhase.FAILED) Log.w("MusicPlayback", "Media playback failed: ${terminal.failure?.code}")
            return terminal.phase == PlaybackPhase.ENDED
        } finally {
            if (player === created) closePlayer()
        }
    }

    private fun closePlayer() {
        val active = player ?: return
        player = null
        active.close()
    }

    private fun parseLyrics(raw: String): List<Lyric> {
        val krc = Regex("^\\[(\\d+),\\d+]\\s*(.*)")
        val lrc = Regex("^\\[(\\d+):(\\d+)(?:[.:](\\d{1,3}))?]\\s*(.*)")
        return raw.lineSequence().mapNotNull { line ->
            val a = krc.find(line)
            val b = lrc.find(line)
            val time = when {
                a != null -> a.groupValues[1].toLongOrNull()
                b != null -> (b.groupValues[1].toLongOrNull() ?: 0) * 60_000 + (b.groupValues[2].toLongOrNull() ?: 0) * 1_000 + b.groupValues[3].padEnd(3, '0').take(3).toLongOrNull().let { it ?: 0 }
                else -> null
            } ?: return@mapNotNull null
            val words = (a?.groupValues?.get(2) ?: b?.groupValues?.get(4)).orEmpty().replace(Regex("<[^>]*>"), "").trim()
            if (words.isBlank()) null else Lyric(time, words)
        }.take(500).sortedBy { it.atMs }.toList()
    }

}
