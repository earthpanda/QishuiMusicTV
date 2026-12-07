package com.earthpanda.qishuimusictv

import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.fragment.app.FragmentActivity
import androidx.leanback.widget.VerticalGridView
import com.bumptech.glide.Glide
import com.ai.playback.AndroidPlayer
import com.ai.playback.CommandResult
import com.ai.playback.PlaybackOptions
import com.ai.playback.PlaybackPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.Executors

private enum class Tab(val title: String, val glyph: String) {
    SEARCH("搜索", "⌕"), HOME("推荐", "⌂"), MOODS("心情与类型", "◈"),
    CHARTS("排行榜", "▤"), NEW("新歌", "♫"), ARTISTS("歌手", "◉")
}
private data class Screen(val title: String, val subtitle: String, val rows: List<MusicRow>, val retry: (() -> Unit)? = null)
private data class Lyric(val atMs: Long, val text: String)

class MainActivity : FragmentActivity() {
    private val repo = SodaRepository()
    private val workers = Executors.newFixedThreadPool(3)
    private val main = Handler(Looper.getMainLooper())
    private lateinit var stage: FrameLayout
    private lateinit var sidebar: LinearLayout
    private lateinit var nowPlaying: TextView
    private lateinit var footerCover: ImageView
    private lateinit var footerPlay: TextView
    private lateinit var footerTime: TextView
    private val tabs = mutableMapOf<Tab, TextView>()
    private var activeTab = Tab.HOME
    private var generation = 0
    private var playbackGeneration = 0
    private var destroyed = false
    private var inPlayer = false
    private var inSubpage = false
    private var screen: Screen? = null
    private var currentGrid: VerticalGridView? = null
    private var savedPosition = 0
    private var currentSong: Track? = null
    private var queue: List<Track> = emptyList()
    private var player: AndroidPlayer? = null
    private val playbackScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observeJob: Job? = null
    private var prepared = false
    private var note = ""
    private var lyrics: List<Lyric> = emptyList()
    private var lyricView: TextView? = null
    private var playButton: TextView? = null
    private var noteView: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        buildShell()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (inPlayer) { leavePlayer(); return }
                if (inSubpage) { openTab(activeTab); tabs[activeTab]?.requestFocus(); return }
                if (activeTab != Tab.HOME) { openTab(Tab.HOME); tabs[Tab.HOME]?.requestFocus(); return }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
                isEnabled = true
            }
        })
        openTab(Tab.HOME)
        tabs[Tab.HOME]?.requestFocus()
    }

    private fun buildShell() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.rgb(12, 12, 12)); clipChildren = false }
        val body = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; clipChildren = false }
        sidebar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(24), dp(12), dp(16)); setBackgroundColor(Color.rgb(17, 17, 16))
        }
        body.addView(sidebar, LinearLayout.LayoutParams(dp(182), -1))
        sidebar.addView(label("♫  汽水音乐", 19, bold = true), LinearLayout.LayoutParams(-1, dp(48)))
        val heightDp = resources.displayMetrics.heightPixels / resources.displayMetrics.density
        val compactNav = heightDp < 450
        Tab.entries.forEach { tab ->
            val item = label(if (tab == Tab.SEARCH) "⌕" else "${tab.glyph}   ${tab.title}", if (tab == Tab.SEARCH) 29 else 16).apply {
                gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), 0, dp(10), 0); contentDescription = tab.title
                tvFocus(nav = true) { activeTab == tab }; setOnClickListener {
                    if (tab == Tab.HOME && activeTab == Tab.HOME && !inSubpage && !inPlayer) mode(null) else openTab(tab)
                }
            }
            sidebar.addView(item, LinearLayout.LayoutParams(-1, dp(if (compactNav) 36 else if (tab == Tab.SEARCH) 54 else 46)).apply {
                bottomMargin = dp(if (compactNav) 2 else if (tab == Tab.SEARCH) 12 else 3)
            })
            tabs[tab] = item
        }
        sidebar.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))
        stage = FrameLayout(this).apply { clipChildren = false; clipToPadding = false }
        body.addView(stage, LinearLayout.LayoutParams(0, -1, 1f))
        root.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(6), dp(22), dp(6)); setBackgroundColor(Color.rgb(19, 18, 17))
        }
        footerCover = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = shape(SURFACE); clipToOutline = true }
        footer.addView(footerCover, LinearLayout.LayoutParams(dp(48), dp(48)))
        nowPlaying = label("还没有播放", 13, MUTED).apply {
            maxLines = 2; setPadding(dp(10), 0, dp(6), 0); gravity = Gravity.CENTER_VERTICAL; tvFocus(nav = true)
            setOnClickListener { if (currentSong != null) showPlayer() }
        }
        footer.addView(nowPlaying, LinearLayout.LayoutParams(0, dp(52), 1f))
        fun footerControl(title: String, action: () -> Unit): TextView = label(title, 19, TEXT, true).apply {
            gravity = Gravity.CENTER; tvFocus(nav = true); setOnClickListener { action() }
            footer.addView(this, LinearLayout.LayoutParams(dp(50), dp(50)))
        }
        footerControl("|◀") { step(-1) }
        footerPlay = footerControl("▶") { togglePlayback() }
        footerControl("▶|") { step(1) }
        footerTime = label("00:00 / 00:00", 12, MUTED).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        footer.addView(footerTime, LinearLayout.LayoutParams(0, dp(50), 1f))
        root.addView(footer, LinearLayout.LayoutParams(-1, dp(64)))
        setContentView(root)
    }

    private fun openTab(tab: Tab) {
        activeTab = tab; inPlayer = false; inSubpage = false
        tabs.forEach { (key, view) ->
            view.setTextColor(if (key == tab) ACCENT else MUTED)
            if (!view.hasFocus()) view.background = shape(if (key == tab) Color.rgb(43, 38, 32) else Color.TRANSPARENT)
        }
        when (tab) {
            Tab.HOME -> home()
            Tab.MOODS -> moods()
            Tab.CHARTS -> load("排行榜", "从汽水音乐发现热门歌曲") {
                val charts = repo.charts.mapNotNull { runCatching { repo.chartInfo(it) }.getOrNull() }
                if (charts.isEmpty()) error("榜单暂时不可用")
                listOf(MusicRow.Shelf("charts", "汽水榜单", charts.map { MusicCard.Ranking(it) }))
            }
            Tab.NEW -> chart(repo.charts[1], false)
            Tab.ARTISTS -> artists()
            Tab.SEARCH -> searchPage()
        }
    }

    private fun home() = load("听歌模式", "按场景选歌") {
        val modes = runCatching { repo.modes() }.getOrDefault(emptyList())
        val playlists = runCatching { repo.recommendations() }.getOrDefault(emptyList())
        if (modes.isEmpty() && playlists.isEmpty()) error("内容暂时不可用，请稍后重试")
        val wanted = listOf("快乐时光", "深夜 EMO", "治愈", "失恋必听", "助眠模式", "动感健身", "通勤必听", "旅行", "民谣", "摇滚", "粤语", "古典")
        val chosen = wanted.mapNotNull { name -> modes.firstOrNull { it.title == name } }
        buildList {
            chosen.chunked(4).forEachIndexed { index, group -> add(MusicRow.Shelf("moods:$index", "", group.map { MusicCard.Mood(it) }, compact = true)) }
            if (playlists.isNotEmpty()) add(MusicRow.Shelf("discover", "探索更多新模式", playlists.map { MusicCard.Playlist(it) }))
            else add(MusicRow.Message("discover-error", "推荐歌单暂时不可用，请稍后重试", true))
        }
    }

    private fun moods() = load("心情与类型", "选择适合此刻的音乐") {
        val modes = repo.modes()
        val moodNames = listOf("快乐时光", "失恋必听", "深夜 EMO", "治愈", "Chill 放松", "浪漫情歌", "佛系时间")
        val sceneNames = listOf("助眠模式", "图书馆", "专注模式", "动感健身", "通勤必听", "驾车", "旅行", "雨天", "海边", "打游戏")
        val mood = moodNames.mapNotNull { name -> modes.firstOrNull { it.title == name } }
        val scene = sceneNames.mapNotNull { name -> modes.firstOrNull { it.title == name } }
        val used = (mood + scene).map { it.id }.toSet()
        buildList {
            listOf("心情" to mood, "场景" to scene, "更多类型" to modes.filterNot { it.id in used }).forEach { (title, group) ->
                group.chunked(4).forEachIndexed { index, items ->
                    add(MusicRow.Shelf("$title:$index", if (index == 0) title else "", items.map { MusicCard.Mood(it) }, compact = true))
                }
            }
        }
    }

    private fun artists() = load("歌手", "从汽水热歌榜发现歌手") {
        val artists = repo.chart(repo.charts[0].id).flatMap { it.artists }.filter { it.id.isNotBlank() }.distinctBy { it.id }
        artists.chunked(12).mapIndexed { i, group ->
            MusicRow.Shelf("artists:$i", if (i == 0) "热门歌曲的歌手" else "更多歌手", group.map { MusicCard.Singer(it) })
        }
    }

    private fun chart(chart: Chart, subpage: Boolean = true) {
        inSubpage = subpage
        load(chart.title, chart.subtitle) { repo.chart(chart.id).mapIndexed { i, song -> MusicRow.Song("${chart.id}:${song.id}", song, i + 1) } }
    }

    private fun mode(mode: Mode?) {
        inSubpage = true
        load(mode?.title ?: "随便听听", "汽水音乐 · 听歌模式") {
            repo.feed(mode).mapIndexed { i, song -> MusicRow.Song("feed:${song.id}", song, i + 1) }
        }
    }

    private fun artist(artist: Artist) {
        inSubpage = true
        load(artist.name, "歌手 · 汽水音乐") {
            repo.artistTracks(artist.id).mapIndexed { i, song -> MusicRow.Song("artist:${song.id}", song, i + 1) }
        }
    }

    private fun playlist(playlist: SodaPlaylist) {
        inSubpage = true
        load(playlist.title, "汽水歌单") {
            repo.playlist(playlist).mapIndexed { i, song -> MusicRow.Song("playlist:${song.id}", song, i + 1) }
        }
    }

    private fun load(title: String, subtitle: String, block: () -> List<MusicRow>) {
        val token = ++generation
        val focusResult = stage.hasFocus()
        inPlayer = false
        render(Screen(title, subtitle, listOf(MusicRow.Message("loading", "正在加载…"))))
        workers.execute {
            val result = runCatching(block)
            main.post {
                if (destroyed || token != generation) return@post
                val rows = result.getOrElse { listOf(MusicRow.Message("error", it.message ?: "暂时无法加载，请稍后重试", true)) }
                render(Screen(title, subtitle, rows.ifEmpty { listOf(MusicRow.Message("empty", "暂时没有内容")) }) { load(title, subtitle, block) }, focusResult)
            }
        }
    }

    private fun render(value: Screen, focus: Boolean = false, position: Int = 0) {
        screen = value; inPlayer = false; lyricView = null; playButton = null; noteView = null
        stage.removeAllViews()
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(40), dp(29), dp(34), dp(20)); clipChildren = false }
        page.addView(label(value.title, 30, bold = true), LinearLayout.LayoutParams(-1, dp(42)))
        page.addView(label(value.subtitle, 14, MUTED), LinearLayout.LayoutParams(-1, dp(46)))
        val grid = VerticalGridView(this).apply {
            setNumColumns(1)
            setWindowAlignment(VerticalGridView.WINDOW_ALIGN_LOW_EDGE)
            setVerticalSpacing(dp(6)); itemAnimator = null; clipChildren = false; clipToPadding = false; setItemViewCacheSize(6)
        }
        val adapter = MusicRowsAdapter(::cardClick, ::play, { value.retry?.invoke() })
        grid.adapter = adapter
        page.addView(grid, LinearLayout.LayoutParams(-1, 0, 1f)); stage.addView(page)
        currentGrid = grid
        adapter.submitList(value.rows) {
            if (position > 0) grid.setSelectedPosition(position.coerceAtMost(value.rows.lastIndex.coerceAtLeast(0)))
            if (focus && value.rows.any { it !is MusicRow.Message || it.retry }) grid.requestFocus()
        }
    }

    private fun cardClick(card: MusicCard) = when (card) {
        is MusicCard.Start -> mode(null)
        is MusicCard.Mood -> mode(card.mode)
        is MusicCard.Ranking -> chart(card.chart)
        is MusicCard.Playlist -> playlist(card.playlist)
        is MusicCard.Singer -> artist(card.artist)
    }

    private fun searchPage() {
        ++generation; inPlayer = false; screen = null; stage.removeAllViews()
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(40), dp(29), dp(34), dp(20)) }
        page.addView(label("搜索", 30, bold = true), LinearLayout.LayoutParams(-1, dp(50)))
        page.addView(label("搜索汽水音乐的歌曲与歌手", 14, MUTED), LinearLayout.LayoutParams(-1, dp(38)))
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val input = EditText(this).apply {
            hint = "输入歌曲或歌手"; setSingleLine(true); setTextColor(TEXT); setHintTextColor(MUTED)
            textSize = 18f; setPadding(dp(16), 0, dp(16), 0); background = shape(SURFACE)
            inputType = InputType.TYPE_CLASS_TEXT; imeOptions = EditorInfo.IME_ACTION_SEARCH
        }
        bar.addView(input, LinearLayout.LayoutParams(0, dp(52), 1f))
        val button = label("搜索", 16, bold = true).apply { gravity = Gravity.CENTER; tvFocus() }
        bar.addView(button, LinearLayout.LayoutParams(dp(100), dp(52)).apply { leftMargin = dp(12) })
        page.addView(bar, LinearLayout.LayoutParams(-1, dp(56)))
        val grid = VerticalGridView(this).apply { setNumColumns(1); itemAnimator = null; setItemViewCacheSize(6) }
        val adapter = MusicRowsAdapter(::cardClick, ::play, {})
        grid.adapter = adapter; currentGrid = grid
        page.addView(grid, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(20) }); stage.addView(page)
        fun submit() {
            val keyword = input.text.toString().trim(); if (keyword.isEmpty()) return
            val token = ++generation
            adapter.submitList(listOf(MusicRow.Message("loading", "正在搜索…")))
            workers.execute {
                val result = runCatching { repo.search(keyword) }
                main.post {
                    if (destroyed || token != generation || activeTab != Tab.SEARCH) return@post
                    val rows = result.fold(
                        { tracks -> tracks.mapIndexed { i, song -> MusicRow.Song("search:${song.id}", song, i + 1) }
                            .ifEmpty { listOf(MusicRow.Message("empty", "没有找到相关歌曲")) } },
                        { listOf(MusicRow.Message("error", it.message ?: "搜索暂时不可用，请稍后重试")) },
                    )
                    screen = Screen("搜索结果", keyword, rows)
                    adapter.submitList(rows)
                }
            }
        }
        button.setOnClickListener { submit() }
        input.setOnEditorActionListener { _, action, _ -> if (action == EditorInfo.IME_ACTION_SEARCH) { submit(); true } else false }
    }

    private fun play(song: Track) {
        if (!inPlayer) {
            savedPosition = currentGrid?.selectedPosition ?: 0
            queue = screen?.rows?.filterIsInstance<MusicRow.Song>()?.map { it.track }.orEmpty()
        }
        currentSong = song; note = "正在准备播放…"; lyrics = emptyList(); prepared = false
        val token = ++playbackGeneration
        observeJob?.cancel(); observeJob = null
        player?.close(); player = null
        nowPlaying.text = "正在收听\n${song.title}"
        Glide.with(footerCover).clear(footerCover); footerCover.setImageDrawable(null)
        if (song.cover.isNotBlank()) Glide.with(footerCover).load(song.cover).centerCrop().into(footerCover)
        showPlayer()
        workers.execute {
            val result = runCatching { repo.stream(song) }
            main.post {
                if (destroyed || token != playbackGeneration) return@post
                result.onFailure { note = it.message ?: "暂时无法播放"; updatePlayer() }
                result.onSuccess { stream ->
                    lyrics = parseLyrics(stream.lyrics)
                    note = when (stream.preview) { true -> "试听"; false -> "汽水音乐"; null -> "播放时长待确认" }
                    startStream(stream.url, token); updatePlayer()
                }
            }
        }
    }

    private fun startStream(url: String, token: Int) {
        playbackScope.launch {
            try {
                val created = AndroidPlayer.create(this@MainActivity)
                if (destroyed || token != playbackGeneration) { created.close(); return@launch }
                player = created
                observeJob = launch {
                    created.state.collect { state ->
                        if (token != playbackGeneration) return@collect
                        prepared = state.phase in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED, PlaybackPhase.BUFFERING)
                        if (state.phase == PlaybackPhase.FAILED) note = "播放失败，请稍后重试"
                        updatePlayer()
                    }
                }
                val result = created.loadNetwork(url, PlaybackOptions(playWhenReady = true))
                if (result is CommandResult.Rejected) { note = "播放失败，请稍后重试"; updatePlayer() }
            } catch (_: Exception) {
                if (token == playbackGeneration) { prepared = false; note = "播放失败，请稍后重试"; updatePlayer() }
            }
        }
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

    private fun updatePlayer() {
        noteView?.text = note
        val state = player?.state?.value
        val playing = state?.phase == PlaybackPhase.PLAYING
        playButton?.text = if (playing) "暂停" else "播放"
        if (::footerPlay.isInitialized) footerPlay.text = if (playing) "Ⅱ" else "▶"
        val pos = state?.positionMs ?: 0
        if (::footerTime.isInitialized) footerTime.text = "${time(pos)} / ${time(state?.durationMs ?: currentSong?.durationMs ?: 0)}"
        val index = lyrics.indexOfLast { it.atMs <= pos }.coerceAtLeast(0)
        lyricView?.text = if (lyrics.isEmpty()) "暂无歌词" else lyrics.drop(index).take(5).joinToString("\n\n") { it.text }
    }

    private fun time(ms: Long): String {
        val seconds = (ms.coerceAtLeast(0) / 1000).toInt()
        return "%02d:%02d".format(seconds / 60, seconds % 60)
    }

    private fun togglePlayback() {
        val active = player ?: return
        if (active.state.value.phase == PlaybackPhase.PLAYING) active.pause() else active.play()
        updatePlayer()
    }

    private fun showPlayer() {
        ++generation; inPlayer = true; stage.removeAllViews()
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(45), dp(30), dp(45), dp(30)) }
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        val cover = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = shape(SURFACE); clipToOutline = true }
        left.addView(cover, LinearLayout.LayoutParams(dp(225), dp(225)))
        currentSong?.cover?.takeIf(String::isNotBlank)?.let { Glide.with(this).load(it).centerCrop().into(cover) }
        left.addView(label(currentSong?.title.orEmpty(), 22, bold = true).apply { gravity = Gravity.CENTER; maxLines = 2 }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(20) })
        left.addView(label(currentSong?.artistName.orEmpty(), 15, MUTED).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        row.addView(left, LinearLayout.LayoutParams(0, -2, .9f))
        val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(35), 0, 0, 0) }
        right.addView(label("正在收听", 14, ACCENT, true))
        noteView = label(note, 14, MUTED).also { right.addView(it, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8); bottomMargin = dp(18) }) }
        lyricView = label("", 18).also { it.maxLines = 10; right.addView(it, LinearLayout.LayoutParams(-1, dp(235))) }
        val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun control(title: String, action: () -> Unit): TextView = label(title, 15, bold = true).apply {
            gravity = Gravity.CENTER; tvFocus(); setOnClickListener { action() }
            controls.addView(this, LinearLayout.LayoutParams(dp(85), dp(46)).apply { marginEnd = dp(10) })
        }
        control("上一首") { step(-1) }
        playButton = control("播放") { togglePlayback() }
        control("下一首") { step(1) }
        control("返回") { leavePlayer() }
        right.addView(controls); row.addView(right, LinearLayout.LayoutParams(0, -2, 1.1f)); stage.addView(row)
        updatePlayer(); playButton?.requestFocus()
    }

    private fun step(delta: Int) {
        val index = queue.indexOfFirst { it.id == currentSong?.id }
        val next = index + delta
        if (index >= 0 && next in queue.indices) play(queue[next])
    }

    private fun leavePlayer() {
        inPlayer = false
        val previous = screen
        if (previous != null) render(previous, true, savedPosition) else openTab(activeTab)
    }

    override fun onDestroy() {
        destroyed = true; ++generation; ++playbackGeneration; prepared = false
        observeJob?.cancel(); player?.close(); player = null; playbackScope.cancel()
        workers.shutdownNow(); main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
