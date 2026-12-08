package com.earthpanda.qishuimusictv

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.content.res.ColorStateList
import android.content.res.Resources
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.widget.AppCompatSeekBar
import androidx.fragment.app.FragmentActivity
import androidx.leanback.widget.HorizontalGridView
import androidx.leanback.widget.VerticalGridView
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.ai.playback.AndroidPlayer
import com.ai.playback.CommandResult
import com.ai.playback.NetworkRedirectResolver
import com.ai.playback.NetworkRedirectResult
import com.ai.playback.PlaybackOptions
import com.ai.playback.PlaybackPhase
import com.ai.playback.SeekMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.util.concurrent.Executors

private enum class Tab(val title: String, val icon: Int) {
    SEARCH("搜索", R.drawable.ic_nav_search), HOME("推荐", R.drawable.ic_nav_home), MOODS("心情与类型", R.drawable.ic_nav_moods),
    CHARTS("排行榜", R.drawable.ic_nav_charts), NEW("新歌", R.drawable.ic_nav_music), ARTISTS("歌手", R.drawable.ic_nav_artist)
}
private data class Screen(val title: String, val subtitle: String, val rows: List<MusicRow>, val retry: (() -> Unit)? = null)
private data class Lyric(val atMs: Long, val text: String)
private data class RemoteSeek(val keyCode: Int, val downTime: Long, val originMs: Long, val durationMs: Long, val generation: Int)

class MainActivity : FragmentActivity() {
    override fun getResources(): Resources = ScreenUnits.adapt(super.getResources())
    private val repo = SodaRepository()
    private val workers = Executors.newFixedThreadPool(3)
    private val main = Handler(Looper.getMainLooper())
    private var pendingTabLoad: Runnable? = null
    private lateinit var stage: FrameLayout
    private lateinit var sidebar: LinearLayout
    private var footerFocusOrigin: WeakReference<View>? = null
    private lateinit var nowPlaying: LinearLayout
    private lateinit var footerTitle: TextView
    private lateinit var footerArtist: TextView
    private lateinit var footerCover: ImageView
    private lateinit var footerPlay: TextView
    private lateinit var footerPrevious: TextView
    private lateinit var footerNext: TextView
    private var lastFocusedControl: View? = null
    private var contentDownTime: Long? = null
    private lateinit var footerElapsed: TextView
    private lateinit var footerDuration: TextView
    private val tabs = mutableMapOf<Tab, TextView>()
    private var activeTab = Tab.HOME
    private var generation = 0
    private var playbackGeneration = 0
    private var destroyed = false
    private var inPlayer = false
    private var inSubpage = false
    private var screen: Screen? = null
    private val tabScreens = mutableMapOf<Tab, Screen>()
    private val tabPositions = mutableMapOf<Tab, Int>()
    private val chartRows = mutableMapOf<String, List<MusicRow>>()
    private var searchKeyword = ""
    private var searchRows: List<MusicRow> = emptyList()
    private var currentGrid: VerticalGridView? = null
    private var savedPosition = 0
    private var rankingPage = false
    private var selectedChart = 0
    private var chartTabs: HorizontalGridView? = null
    private var currentSong: Track? = null
    private var queue: List<Track> = emptyList()
    private var player: AndroidPlayer? = null
    private val playbackScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observeJob: Job? = null
    private var playbackStartJob: Job? = null
    private var prepared = false
    private var playbackLoading = false
    private var lyricsLoading = false
    private var note = ""
    private var lyrics: List<Lyric> = emptyList()
    private var lyricOffsetMs: Long? = null
    private var lyricView: LyricsView? = null
    private var noteView: TextView? = null
    private var playerLoading: LoadingView? = null
    private var seekBar: SeekBar? = null
    private var seekPreviewMs: Long? = null
    private var seekPendingMs: Long? = null
    private var seekPendingUntil = 0L
    private var remoteSeek: RemoteSeek? = null
    private var touchSeekCancelled = false
    private val updateRemoteSeek = object : Runnable {
        override fun run() {
            val seek = remoteSeek ?: return
            if (seek.generation != playbackGeneration || seekBar?.hasFocus() != true) { cancelSeekPreview(); return }
            val seconds = ((SystemClock.uptimeMillis() - seek.downTime - ViewConfiguration.getLongPressTimeout()).coerceAtLeast(0) / 1000.0)
            val ramp = seconds.coerceAtMost(4.0)
            val distance = ramp * (0.02 + 0.16 * (ramp / 4.0) * (ramp / 4.0) / 3.0) + (seconds - ramp) * 0.18
            val offset = (10_000.0 + seek.durationMs * distance).coerceAtMost(seek.durationMs.toDouble()).toLong()
            previewSeek(seek.originMs + if (seek.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) offset else -offset)
            if (seekPreviewMs != 0L && seekPreviewMs != seek.durationMs - 1) main.postDelayed(this, 33)
        }
    }
    private val expireSeek = Runnable { seekPendingMs = null; updatePlayer() }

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
        sidebar = object : LinearLayout(this) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN &&
                    tabs[Tab.ARTISTS]?.hasFocus() == true && currentSong == null) return true
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0 &&
                    ((event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && tabs[Tab.ARTISTS]?.hasFocus() == true) ||
                        (event.keyCode == KeyEvent.KEYCODE_DPAD_UP && tabs[Tab.SEARCH]?.hasFocus() == true))) return true
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL; setPadding(pt(18), pt(24), pt(12), pt(16)); setBackgroundColor(Color.rgb(12, 12, 12))
        }
        body.addView(sidebar, LinearLayout.LayoutParams(pt(182), -1))
        sidebar.addView(label("♫  汽水音乐", 19, bold = true), LinearLayout.LayoutParams(-1, pt(48)))
        Tab.entries.forEach { tab ->
            val item = label(tab.title, 16).apply {
                gravity = Gravity.CENTER_VERTICAL; setPadding(pt(14), 0, pt(10), 0); contentDescription = tab.title
                val icon = getDrawable(tab.icon)!!.mutate().apply {
                    setBounds(0, 0, pt(18), pt(18)); setTint(if (tab == activeTab) ACCENT else MUTED)
                }
                setCompoundDrawables(icon, null, null, null); compoundDrawablePadding = pt(10)
                tvFocus(nav = true) { activeTab == tab }; setOnClickListener {
                    cancelPendingTab()
                    if (tab == Tab.HOME && activeTab == Tab.HOME && !inSubpage && !inPlayer) mode(null) else openTab(tab)
                }
                val focusStyle = onFocusChangeListener
                setOnFocusChangeListener { view, focused ->
                    focusStyle?.onFocusChange(view, focused)
                    cancelPendingTab()
                    if (focused) {
                        tabs.forEach { (key, other) ->
                            if (key != tab && !other.hasFocus()) {
                                other.background = shape(Color.TRANSPARENT)
                                other.setTextColor(MUTED); other.compoundDrawables[0]?.setTint(MUTED)
                            }
                        }
                        setTextColor(ACCENT); compoundDrawables[0]?.setTint(ACCENT)
                    } else {
                        main.post { if (!destroyed && !sidebar.hasFocus()) refreshTabSelection() }
                    }
                    if (focused && (activeTab != tab || inSubpage || inPlayer)) {
                        val task = Runnable { if (!destroyed && view.hasFocus()) openTab(tab) }
                        pendingTabLoad = task; main.postDelayed(task, 200)
                    }
                }
            }
            sidebar.addView(item, LinearLayout.LayoutParams(-1, pt(if (tab == Tab.SEARCH) 54 else 46)).apply {
                bottomMargin = pt(if (tab == Tab.SEARCH) 12 else 3)
            })
            tabs[tab] = item
        }
        sidebar.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))
        body.addView(View(this).apply { setBackgroundColor(Color.rgb(35, 39, 43)) }, LinearLayout.LayoutParams(pt(1).coerceAtLeast(1), -1))
        stage = object : FrameLayout(this) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean = handleStageKey(event) || super.dispatchKeyEvent(event)
        }.apply {
            clipChildren = false; clipToPadding = false
            setOnFocusChangeListener { view, focused ->
                if (!focused) { view.isFocusableInTouchMode = false; view.isFocusable = false }
            }
        }
        body.addView(stage, LinearLayout.LayoutParams(0, -1, 1f))
        root.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(View(this).apply { setBackgroundColor(Color.rgb(35, 39, 43)) }, LinearLayout.LayoutParams(-1, pt(1).coerceAtLeast(1)))
        val footer = object : LinearLayout(this) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean = handleFooterKey(event) || super.dispatchKeyEvent(event)
        }.apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            clipChildren = false; clipToPadding = false
            setPadding(pt(16), 0, pt(22), 0); setBackgroundColor(Color.rgb(7, 9, 12))
        }
        nowPlaying = LinearLayout(this).apply {
            id = View.generateViewId(); orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(pt(2), 0, pt(6), 0); tvFocus(nav = true)
            setOnClickListener { if (currentSong != null) showPlayer() }
        }
        footerCover = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = shape(SURFACE); clipToOutline = true }
        nowPlaying.addView(footerCover, LinearLayout.LayoutParams(pt(44), pt(44)))
        val songText = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL; setPadding(pt(10), 0, 0, 0) }
        footerTitle = label("还没有播放", 13, TEXT, true).apply { maxLines = 1 }
        footerArtist = label("", 11, MUTED).apply { maxLines = 1 }
        songText.addView(footerTitle, LinearLayout.LayoutParams(-1, -2))
        songText.addView(footerArtist, LinearLayout.LayoutParams(-1, -2).apply { topMargin = pt(3) })
        nowPlaying.addView(songText, LinearLayout.LayoutParams(0, pt(50), 1f))
        nowPlaying.marqueeOnFocus(footerTitle)
        footer.addView(nowPlaying, LinearLayout.LayoutParams(0, pt(64), 1f))

        val center = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; clipChildren = false; clipToPadding = false }
        val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; clipChildren = false; clipToPadding = false }
        seekBar = createSeekBar().apply { id = View.generateViewId() }
        fun footerControl(title: String, action: () -> Unit): TextView = label(title, 17, TEXT, true).apply {
            gravity = Gravity.CENTER; isFocusable = false; setOnClickListener { action() }
            setOnFocusChangeListener { _, focused ->
                setTextColor(if (focused) ACCENT else TEXT)
                animate().scaleX(if (focused) 1.18f else 1f).scaleY(if (focused) 1.18f else 1f).setDuration(120).start()
            }
            nextFocusDownId = seekBar!!.id
            controls.addView(this, LinearLayout.LayoutParams(pt(40), pt(40)))
        }
        footerPrevious = footerControl("|◀") { step(-1) }.apply { contentDescription = "上一首"; id = View.generateViewId() }
        footerPrevious.nextFocusLeftId = nowPlaying.id
        controls.addView(View(this), LinearLayout.LayoutParams(pt(14), pt(1)))
        footerPlay = footerControl("▶") { togglePlayback() }.apply { id = View.generateViewId() }
        tabs[Tab.ARTISTS]?.nextFocusDownId = footerPlay.id
        fun stylePlayButton(focused: Boolean) {
            footerPlay.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL; setColor(if (focused) ACCENT else Color.WHITE)
            }
            footerPlay.setTextColor(Color.BLACK)
            footerPlay.animate().scaleX(if (focused) 1.13f else 1f).scaleY(if (focused) 1.13f else 1f).setDuration(120).start()
        }
        footerPlay.setOnFocusChangeListener { _, focused -> stylePlayButton(focused) }
        stylePlayButton(false)
        seekBar?.nextFocusUpId = footerPlay.id
        controls.addView(View(this), LinearLayout.LayoutParams(pt(14), pt(1)))
        footerNext = footerControl("▶|") { step(1) }.apply { contentDescription = "下一首"; id = View.generateViewId() }
        footerNext.nextFocusRightId = footerNext.id
        center.addView(controls, LinearLayout.LayoutParams(-1, pt(40)))
        val timeline = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        footerElapsed = label("00:00", 11, MUTED).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        timeline.addView(footerElapsed, LinearLayout.LayoutParams(pt(50), pt(24)))
        timeline.addView(seekBar, LinearLayout.LayoutParams(pt(300), pt(24)).apply { marginStart = pt(6); marginEnd = pt(6) })
        footerDuration = label("--:--", 11, MUTED).apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL }
        timeline.addView(footerDuration, LinearLayout.LayoutParams(pt(50), pt(24)))
        center.addView(timeline, LinearLayout.LayoutParams(-1, pt(24)))
        footer.addView(center, LinearLayout.LayoutParams(pt(430), pt(64)))

        footer.addView(View(this), LinearLayout.LayoutParams(0, pt(64), 1f))
        root.addView(footer, LinearLayout.LayoutParams(-1, pt(74)))
        setContentView(root)
        root.viewTreeObserver.addOnGlobalFocusChangeListener { old, new ->
            if (new != null && isInside(new, footer) && old != null && !isInside(old, footer)) footerFocusOrigin = WeakReference(old)
            if (new === footerPrevious || new === footerPlay || new === footerNext) lastFocusedControl = new
        }
        updatePlayer()
    }

    private fun isInside(view: View, ancestor: View): Boolean {
        var node: View? = view
        while (node != null) {
            if (node === ancestor) return true
            node = node.parent as? View
        }
        return false
    }

    private fun handleFooterKey(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.downTime == contentDownTime) {
            if (event.action == KeyEvent.ACTION_UP) contentDownTime = null
            return true
        }
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                if (seekBar?.hasFocus() == true) {
                    footerPlay.requestFocus()
                } else {
                    val origin = footerFocusOrigin?.get()
                    if (origin?.isAttachedToWindow != true || !origin.isShown || !origin.isFocusable || !origin.requestFocus()) {
                        if (currentGrid?.isAttachedToWindow != true || currentGrid?.requestFocus() != true) tabs[activeTab]?.requestFocus()
                    }
                }
            }
            return true
        }
        return false
    }

    private fun handleStageKey(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_UP && focusChartTabsFromFirstRow()) return true
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode in setOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN) &&
            moveShelfFocus(if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP) -1 else 1)) return true
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && moveContentEndToPlayer(event.downTime)) return true
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT &&
            !inPlayer && activeTab != Tab.SEARCH && stage.hasFocus()
        ) {
            var ancestor: View? = currentFocus
            var horizontal: HorizontalGridView? = null
            while (ancestor != null && ancestor !== stage) {
                if (ancestor is HorizontalGridView) { horizontal = ancestor; break }
                ancestor = ancestor.parent as? View
            }
            if (horizontal == null || horizontal.selectedPosition <= 0) {
                if (tabs[activeTab]?.requestFocus() == true) return true
            }
        }
        return false
    }

    private fun focusChartTabsFromFirstRow(): Boolean {
        if (!rankingPage || inPlayer) return false
        val grid = currentGrid ?: return false
        var node: View? = currentFocus
        var row: View? = null
        while (node != null && node !== grid) {
            if (node.parent === grid) row = node
            node = node.parent as? View
        }
        if (row?.let(grid::getChildAdapterPosition) != 0) return false
        val tabs = chartTabs ?: return false
        tabs.setSelectedPosition(selectedChart)
        return tabs.requestFocus()
    }

    private fun moveContentEndToPlayer(downTime: Long): Boolean {
        val grid = currentGrid ?: return false
        val adapter = grid.adapter as? MusicRowsAdapter ?: return false
        var node: View? = currentFocus
        var row: View? = null
        while (node != null && node !== grid) {
            if (node.parent === grid) row = node
            node = node.parent as? View
        }
        val position = row?.let(grid::getChildAdapterPosition) ?: return false
        if (position != adapter.currentList.lastIndex) return false
        if (activeTab == Tab.ARTISTS && !inSubpage && adapter.currentList.size < (screen?.rows?.size ?: 0)) return false
        if (currentSong == null) return true
        contentDownTime = downTime
        if (lastFocusedControl?.requestFocus() != true) footerPlay.requestFocus()
        return true
    }

    private fun moveShelfFocus(delta: Int): Boolean {
        val vertical = currentGrid ?: return false
        val adapter = vertical.adapter as? MusicRowsAdapter ?: return false
        var node: View? = currentFocus
        var horizontal: HorizontalGridView? = null
        var rowView: View? = null
        while (node != null && node !== vertical) {
            if (node is HorizontalGridView) horizontal = node
            if (node.parent === vertical) rowView = node
            node = node.parent as? View
        }
        val shelf = horizontal ?: return false
        val currentRow = rowView?.let(vertical::getChildAdapterPosition) ?: return false
        if (currentRow !in adapter.currentList.indices) return false
        val nextRow = currentRow + delta
        val next = adapter.currentList.getOrNull(nextRow) as? MusicRow.Shelf ?: return false
        if (next.cards.isEmpty()) return false
        val column = shelf.selectedPosition.coerceAtLeast(0).coerceAtMost(next.cards.lastIndex)
        val token = generation
        vertical.setSelectedPosition(nextRow)
        vertical.post {
            if (destroyed || token != generation || currentGrid !== vertical) return@post
            val target = vertical.findViewHolderForAdapterPosition(nextRow)?.itemView as? ViewGroup ?: return@post
            val targetShelf = (0 until target.childCount).map(target::getChildAt).filterIsInstance<HorizontalGridView>().firstOrNull() ?: return@post
            targetShelf.setSelectedPosition(column)
            targetShelf.requestFocus()
        }
        return true
    }

    private fun clearStage() {
        cancelSeekPreview()
        chartTabs = null; lyricView = null; playerLoading = null; noteView = null
        if (stage.hasFocus()) {
            stage.isFocusableInTouchMode = true
            stage.descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
            stage.requestFocus()
            stage.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        stage.removeAllViews()
    }

    private fun openTab(tab: Tab) {
        cancelPendingTab()
        if (!inPlayer && !inSubpage && activeTab != tab) {
            currentGrid?.let { tabPositions[activeTab] = it.selectedPosition.coerceAtLeast(0) }
        }
        activeTab = tab; inPlayer = false; inSubpage = false; rankingPage = false
        refreshTabSelection()
        val cached = tabScreens[tab]
        if (cached != null && tab != Tab.CHARTS && tab != Tab.SEARCH) {
            ++generation
            render(cached, position = tabPositions[tab] ?: 0)
            return
        }
        when (tab) {
            Tab.HOME -> home()
            Tab.MOODS -> moods()
            Tab.CHARTS -> showRanking()
            Tab.NEW -> chart(repo.charts[1], false)
            Tab.ARTISTS -> artists()
            Tab.SEARCH -> searchPage()
        }
    }

    private fun cancelPendingTab() {
        pendingTabLoad?.let(main::removeCallbacks)
        pendingTabLoad = null
    }

    private fun refreshTabSelection() {
        tabs.forEach { (key, view) ->
            val selected = view.hasFocus() || (!sidebar.hasFocus() && key == activeTab)
            view.setTextColor(if (selected) ACCENT else MUTED)
            view.compoundDrawables[0]?.setTint(if (selected) ACCENT else MUTED)
            if (!view.hasFocus()) view.background = shape(if (selected) Color.rgb(38, 47, 54) else Color.TRANSPARENT)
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
            if (playlists.isNotEmpty()) playlists.chunked(4).forEachIndexed { index, group ->
                add(MusicRow.Shelf("discover:$index", if (index == 0) "探索更多新模式" else "",
                    group.map { MusicCard.Playlist(it) }, topSpacingPt = if (index == 0) 24 else 0))
            }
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
        artists.chunked(6).mapIndexed { i, group ->
            MusicRow.Shelf("artists:$i", "", group.map { MusicCard.Singer(it) }, singerGrid = true)
        }
    }

    private fun chart(chart: Chart, subpage: Boolean = true) {
        inSubpage = subpage
        load(chart.title, "") { repo.chart(chart.id).mapIndexed { i, song -> MusicRow.Song("${chart.id}:${song.id}", song, i + 1) } }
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

    private fun showRanking(restorePosition: Boolean = false) {
        ++generation
        inPlayer = false; inSubpage = false; rankingPage = true
        lyricView = null; noteView = null
        clearStage()
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pt(40), pt(29), pt(34), pt(20))
            clipChildren = false
        }
        page.addView(label("排行榜", 30, bold = true), LinearLayout.LayoutParams(-1, pt(58)))
        val tabGrid = HorizontalGridView(this).apply {
            setNumRows(1); setHorizontalSpacing(pt(10)); itemAnimator = null
            clipChildren = false; clipToPadding = false
        }
        val tabAdapter = ChartTabsAdapter { index ->
            if (index != selectedChart) {
                selectedChart = index
                (tabGrid.adapter as ChartTabsAdapter).select(index)
                loadRankingTracks(index, false)
            }
        }
        tabAdapter.setCharts(repo.charts, selectedChart)
        tabGrid.adapter = tabAdapter
        chartTabs = tabGrid
        page.addView(tabGrid, LinearLayout.LayoutParams(-1, pt(58)))
        val list = VerticalGridView(this).apply {
            setNumColumns(1); setWindowAlignment(VerticalGridView.WINDOW_ALIGN_LOW_EDGE)
            setPadding(pt(12), pt(12), pt(12), pt(12))
            setVerticalSpacing(pt(10)); itemAnimator = null; clipChildren = true; clipToPadding = true; setItemViewCacheSize(6)
        }
        val adapter = MusicRowsAdapter(::cardClick, { play(it) }, { loadRankingTracks(selectedChart, false) })
        list.adapter = adapter
        page.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        stage.addView(page)
        currentGrid = list
        loadRankingTracks(selectedChart, restorePosition)
    }

    private fun loadRankingTracks(index: Int, restorePosition: Boolean) {
        val chart = repo.charts.getOrNull(index) ?: return
        val grid = currentGrid ?: return
        val adapter = grid.adapter as? MusicRowsAdapter ?: return
        val token = ++generation
        chartRows[chart.id]?.let { rows ->
            screen = Screen("排行榜", "", rows)
            adapter.submitList(rows) {
                val position = if (restorePosition) savedPosition else tabPositions[Tab.CHARTS] ?: 0
                if (rows.isNotEmpty()) grid.setSelectedPosition(position.coerceIn(0, rows.lastIndex))
                if (restorePosition) grid.requestFocus()
            }
            return
        }
        adapter.submitList(listOf(MusicRow.Loading()))
        workers.execute {
            val result = runCatching { repo.chart(chart.id) }
            main.post {
                if (destroyed || token != generation || activeTab != Tab.CHARTS || !rankingPage || inPlayer) return@post
                val rows = result.fold(
                    { songs -> songs.mapIndexed { i, song -> MusicRow.Song("${chart.id}:${song.id}", song, i + 1) }.also { chartRows[chart.id] = it } },
                    { listOf(MusicRow.Message("error", it.message ?: "榜单暂时不可用，请稍后重试", true)) },
                )
                screen = Screen("排行榜", "", rows)
                adapter.submitList(rows) {
                    if (restorePosition && rows.isNotEmpty()) {
                        grid.setSelectedPosition(savedPosition.coerceIn(0, rows.lastIndex))
                        grid.requestFocus()
                    }
                }
            }
        }
    }

    private fun load(title: String, subtitle: String, block: () -> List<MusicRow>) {
        val token = ++generation
        val tabForResult = activeTab.takeIf { !inSubpage }
        val focusResult = stage.hasFocus()
        inPlayer = false
        render(Screen(title, subtitle, listOf(MusicRow.Loading())))
        workers.execute {
            val result = runCatching(block)
            main.post {
                if (destroyed || token != generation) return@post
                val rows = result.getOrElse { listOf(MusicRow.Message("error", it.message ?: "暂时无法加载，请稍后重试", true)) }
                val value = Screen(title, subtitle, rows.ifEmpty { listOf(MusicRow.Message("empty", "暂时没有内容")) }) { load(title, subtitle, block) }
                if (tabForResult != null && result.isSuccess && rows.isNotEmpty() && rows.any { it !is MusicRow.Message }) tabScreens[tabForResult] = value
                render(value, focusResult)
            }
        }
    }

    private fun render(value: Screen, focus: Boolean = false, position: Int = 0) {
        screen = value; inPlayer = false; lyricView = null; noteView = null; playerLoading = null
        clearStage()
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pt(40), pt(29), pt(34), pt(20)); clipChildren = true; clipToPadding = true }
        page.addView(label(value.title, 30, bold = true), LinearLayout.LayoutParams(-1, pt(42)))
        if (value.subtitle.isNotBlank()) page.addView(label(value.subtitle, 14, MUTED), LinearLayout.LayoutParams(-1, pt(46)))
        val grid = VerticalGridView(this).apply {
            setNumColumns(1)
            setWindowAlignment(VerticalGridView.WINDOW_ALIGN_LOW_EDGE)
            setPadding(pt(12), pt(12), pt(12), pt(12))
            setVerticalSpacing(pt(10)); itemAnimator = null; clipChildren = true; clipToPadding = true; setItemViewCacheSize(6)
        }
        val adapter = MusicRowsAdapter(::cardClick, { play(it) }, { value.retry?.invoke() })
        grid.adapter = adapter
        page.addView(grid, LinearLayout.LayoutParams(-1, 0, 1f)); stage.addView(page)
        currentGrid = grid
        val pagedArtists = activeTab == Tab.ARTISTS && !inSubpage && value.rows.all { it is MusicRow.Shelf && it.singerGrid }
        var visibleCount = if (pagedArtists) maxOf(4, position + 2).coerceAtMost(value.rows.size) else value.rows.size
        var pagePending = false
        if (pagedArtists) grid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (pagePending || visibleCount >= value.rows.size || grid.childCount == 0) return
                val last = (0 until grid.childCount).maxOf { grid.getChildAdapterPosition(grid.getChildAt(it)) }
                if (last < visibleCount - 2) return
                visibleCount = (visibleCount + 4).coerceAtMost(value.rows.size)
                pagePending = true
                adapter.submitList(value.rows.take(visibleCount)) { pagePending = false }
            }
        })
        adapter.submitList(value.rows.take(visibleCount)) {
            if (position > 0) grid.setSelectedPosition(position.coerceAtMost(value.rows.lastIndex.coerceAtLeast(0)))
            if (focus && value.rows.any { row -> when (row) {
                    is MusicRow.Loading -> false
                    is MusicRow.Message -> row.retry
                    else -> true
                } }) grid.requestFocus()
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
        ++generation; inPlayer = false; screen = null; clearStage()
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pt(40), pt(29), pt(34), pt(20)) }
        page.addView(label("搜索", 30, bold = true), LinearLayout.LayoutParams(-1, pt(50)))
        page.addView(label("搜索汽水音乐的歌曲与歌手", 14, MUTED), LinearLayout.LayoutParams(-1, pt(38)))
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val input = EditText(this).apply {
            hint = "输入歌曲或歌手"; setSingleLine(true); setTextColor(TEXT); setHintTextColor(MUTED)
            setTextPtSize(18f); setPadding(pt(16), 0, pt(16), 0); background = shape(SURFACE)
            inputType = InputType.TYPE_CLASS_TEXT; imeOptions = EditorInfo.IME_ACTION_SEARCH
            setText(searchKeyword)
        }
        bar.addView(input, LinearLayout.LayoutParams(0, pt(52), 1f))
        val button = label("搜索", 16, bold = true).apply { gravity = Gravity.CENTER; tvFocus() }
        bar.addView(button, LinearLayout.LayoutParams(pt(100), pt(52)).apply { leftMargin = pt(12) })
        page.addView(bar, LinearLayout.LayoutParams(-1, pt(56)))
        val grid = VerticalGridView(this).apply { setNumColumns(1); itemAnimator = null; setItemViewCacheSize(6) }
        val adapter = MusicRowsAdapter(::cardClick, { play(it) }, {})
        grid.adapter = adapter; currentGrid = grid
        page.addView(grid, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = pt(20) }); stage.addView(page)
        if (searchRows.isNotEmpty()) {
            screen = Screen("搜索结果", searchKeyword, searchRows)
            adapter.submitList(searchRows) { grid.setSelectedPosition((tabPositions[Tab.SEARCH] ?: 0).coerceIn(0, searchRows.lastIndex)) }
        }
        fun submit() {
            val keyword = input.text.toString().trim(); if (keyword.isEmpty()) return
            searchKeyword = keyword; searchRows = emptyList()
            val token = ++generation
            adapter.submitList(listOf(MusicRow.Loading()))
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
                    if (result.isSuccess && rows.any { it is MusicRow.Song }) searchRows = rows
                    adapter.submitList(rows)
                }
            }
        }
        button.setOnClickListener { submit() }
        input.setOnEditorActionListener { _, action, _ -> if (action == EditorInfo.IME_ACTION_SEARCH) { submit(); true } else false }
    }

    private fun play(song: Track, fromQueue: Boolean = false) {
        if (!inPlayer && !fromQueue) {
            savedPosition = currentGrid?.selectedPosition ?: 0
            queue = (currentGrid?.adapter as? MusicRowsAdapter)?.currentList?.filterIsInstance<MusicRow.Song>()?.map { it.track }.orEmpty()
        }
        main.removeCallbacks(expireSeek)
        seekPendingMs = null; seekPreviewMs = null
        cancelSeekPreview()
        currentSong = song; note = ""; lyrics = emptyList(); lyricOffsetMs = null; prepared = false; playbackLoading = true; lyricsLoading = true
        val token = ++playbackGeneration
        playbackStartJob?.cancel(); playbackStartJob = null
        observeJob?.cancel(); observeJob = null
        closePlayer()
        footerTitle.text = song.title; footerArtist.text = song.artistName
        nowPlaying.contentDescription = "${song.title}，${song.artistName}"
        Glide.with(footerCover).clear(footerCover); footerCover.setImageDrawable(null)
        if (song.cover.isNotBlank()) Glide.with(footerCover).load(song.cover).centerCrop().into(footerCover)
        if (inPlayer || !fromQueue) showPlayer() else updatePlayer()
        workers.execute {
            val result = runCatching { repo.stream(song) }
            main.post {
                if (destroyed || token != playbackGeneration) return@post
                lyricsLoading = false
                result.onFailure { playbackLoading = false; note = it.message ?: "暂时无法播放"; updatePlayer() }
                result.onSuccess { stream ->
                    lyricOffsetMs = stream.lyricOffsetMs
                    val allLyrics = parseLyrics(stream.lyrics)
                    val offset = stream.lyricOffsetMs
                    lyrics = if (offset != null && stream.preview == true && stream.durationMs != null) {
                        val first = allLyrics.indexOfLast { it.atMs <= offset }.coerceAtLeast(0)
                        allLyrics.drop(first).takeWhile { it.atMs < offset + stream.durationMs }
                    } else allLyrics
                    lyricView?.setLines(lyrics.map { it.text })
                    note = when (stream.preview) { true -> if (offset == null) "试听 · 歌词时间待确认" else "试听"; false -> "汽水音乐"; null -> "播放时长待确认" }
                    startStream(stream.url, token); updatePlayer()
                }
            }
        }
    }

    private fun startStream(url: String, token: Int) {
        playbackStartJob = playbackScope.launch {
            try {
                val resolved = NetworkRedirectResolver.resolve(url)
                if (destroyed || token != playbackGeneration) return@launch
                if (resolved is NetworkRedirectResult.Failed) {
                    Log.w("MusicPlayback", "Stream resolution failed: ${resolved.reason}, status=${resolved.httpStatus}")
                    playbackLoading = false; note = "暂时无法获取可播放的音频"; updatePlayer()
                    return@launch
                }
                val created = AndroidPlayer.create(this@MainActivity, videoEnabled = false)
                if (destroyed || token != playbackGeneration) { created.close(); return@launch }
                player = created
                observeJob = launch {
                    var endScheduled = false
                    created.state.collect { state ->
                        if (token != playbackGeneration) return@collect
                        prepared = state.phase in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED, PlaybackPhase.BUFFERING)
                        playbackLoading = state.phase in setOf(PlaybackPhase.IDLE, PlaybackPhase.PREPARING, PlaybackPhase.BUFFERING)
                        if (state.phase == PlaybackPhase.FAILED) {
                            Log.w("MusicPlayback", "Playback failed: ${state.failure}")
                            note = "播放失败，请稍后重试"
                        }
                        updatePlayer()
                        if (state.phase == PlaybackPhase.ENDED && !endScheduled) {
                            endScheduled = true
                            main.post {
                                if (!destroyed && token == playbackGeneration && player === created && created.state.value.phase == PlaybackPhase.ENDED) {
                                    val current = currentSong ?: return@post
                                    val index = queue.indexOfFirst { it.id == current.id }
                                    val next = if (index >= 0 && queue.isNotEmpty()) queue[(index + 1) % queue.size] else current
                                    play(next, fromQueue = true)
                                }
                            }
                        }
                    }
                }
                val result = created.loadNetwork((resolved as NetworkRedirectResult.Resolved).uri, PlaybackOptions(playWhenReady = true))
                if (result is CommandResult.Rejected) {
                    Log.w("MusicPlayback", "Load rejected: ${result.failure}")
                    playbackLoading = false; note = "播放失败，请稍后重试"; updatePlayer()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("MusicPlayback", "Unable to start playback", error)
                closePlayer()
                if (token == playbackGeneration) { prepared = false; playbackLoading = false; note = "播放失败，请稍后重试"; updatePlayer() }
            }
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

    private fun updatePlayer() {
        noteView?.text = listOfNotNull(currentSong?.artistName?.takeIf { it.isNotBlank() }, note.takeIf { it.isNotBlank() }).joinToString(" · ")
        playerLoading?.visibility = if (lyricsLoading) View.VISIBLE else View.GONE
        lyricView?.visibility = if (lyricsLoading) View.INVISIBLE else View.VISIBLE
        val state = player?.state?.value
        val hasSong = currentSong != null
        if (::footerPlay.isInitialized) {
            footerPrevious.isFocusable = hasSong; footerPlay.isFocusable = hasSong; footerNext.isFocusable = hasSong
            nowPlaying.isFocusable = hasSong
        }
        val playing = state?.phase == PlaybackPhase.PLAYING
        if (::footerPlay.isInitialized) {
            footerPlay.text = if (playing) "Ⅱ" else "▶"
            footerPlay.contentDescription = if (playing) "暂停" else "播放"
        }
        val actualPos = state?.positionMs ?: 0
        val duration = state?.durationMs?.takeIf { it > 0 }
        val pending = seekPendingMs
        if (pending != null && (state?.phase == PlaybackPhase.FAILED || SystemClock.elapsedRealtime() >= seekPendingUntil ||
                kotlin.math.abs(actualPos - pending) <= 1500)) {
            seekPendingMs = null; main.removeCallbacks(expireSeek)
        }
        val pos = seekPreviewMs ?: seekPendingMs ?: actualPos
        if (::footerElapsed.isInitialized) footerElapsed.text = time(pos)
        if (::footerDuration.isInitialized) footerDuration.text = duration?.let(::time) ?: "--:--"
        seekBar?.let { bar ->
            bar.isEnabled = duration != null && state?.seekable == true && state.phase in
                setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED, PlaybackPhase.BUFFERING)
            bar.isFocusable = bar.isEnabled
            if (duration != null) bar.progress = ((pos.coerceIn(0, duration) * bar.max) / duration).toInt()
            else bar.progress = 0
        }
        val index = lyricOffsetMs?.let { offset -> lyrics.indexOfLast { it.atMs <= actualPos + offset } } ?: -1
        lyricView?.showLine(index)
    }

    private fun time(ms: Long): String {
        val seconds = (ms.coerceAtLeast(0) / 1000).toInt()
        return "%02d:%02d".format(seconds / 60, seconds % 60)
    }

    private fun previewSeek(positionMs: Long) {
        val state = player?.state?.value ?: return
        val duration = state.durationMs?.takeIf { it > 0 } ?: return
        if (!state.seekable || state.phase !in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED, PlaybackPhase.BUFFERING)) return
        seekPreviewMs = positionMs.coerceIn(0, (duration - 1).coerceAtLeast(0))
        updatePlayer()
    }

    private fun commitSeekPreview() {
        val target = seekPreviewMs ?: return
        seekPreviewMs = null
        val active = player
        val state = active?.state?.value
        if (active == null || state?.seekable != true || (state.durationMs ?: 0) <= 0 ||
            state.phase !in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED, PlaybackPhase.BUFFERING)) {
            updatePlayer(); return
        }
        when (val result = active.seekTo(target, SeekMode.ACCURATE)) {
            is CommandResult.Rejected -> {
                Log.w("MusicPlayback", "Seek rejected: ${result.failure}")
                note = "当前音频暂时无法调整进度"
            }
            CommandResult.Accepted -> {
                seekPendingMs = target
                seekPendingUntil = SystemClock.elapsedRealtime() + 15_000
                main.removeCallbacks(expireSeek)
                main.postDelayed(expireSeek, 15_000)
            }
        }
        updatePlayer()
    }

    private fun cancelSeekPreview() {
        main.removeCallbacks(updateRemoteSeek)
        remoteSeek = null
        seekPreviewMs = null
    }

    private fun createSeekBar(): SeekBar = object : AppCompatSeekBar(this) {
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) { cancelSeekPreview(); touchSeekCancelled = false }
            if (event.actionMasked == MotionEvent.ACTION_CANCEL) touchSeekCancelled = true
            return super.onTouchEvent(event)
        }
    }.apply {
        max = 1000
        progressDrawable = getDrawable(R.drawable.bg_playback_progress)
        progressTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()), intArrayOf(ACCENT, Color.WHITE),
        )
        thumb = ProgressThumb(context)
        contentDescription = "播放进度，左右键快退或快进十秒"
        setPadding(pt(4), 0, pt(4), 0)
        setOnFocusChangeListener { _, focused ->
            if (!focused && remoteSeek != null) { cancelSeekPreview(); updatePlayer() }
        }
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(seekBar: SeekBar) { cancelSeekPreview() }
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val duration = player?.state?.value?.durationMs ?: return
                previewSeek(duration * progress / seekBar.max)
            }
            override fun onStopTrackingTouch(seekBar: SeekBar) {
                if (touchSeekCancelled) { cancelSeekPreview(); updatePlayer() } else commitSeekPreview()
            }
        })
        setOnKeyListener { _, keyCode, event ->
            if (keyCode != KeyEvent.KEYCODE_DPAD_LEFT && keyCode != KeyEvent.KEYCODE_DPAD_RIGHT) return@setOnKeyListener false
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                val state = player?.state?.value
                val duration = state?.durationMs?.takeIf { it > 0 && state.seekable } ?: return@setOnKeyListener true
                cancelSeekPreview()
                val base = seekPendingMs ?: state.positionMs
                remoteSeek = RemoteSeek(keyCode, event.downTime, base, duration, playbackGeneration)
                previewSeek(base + if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) 10_000 else -10_000)
                main.postAtTime(updateRemoteSeek, event.downTime + ViewConfiguration.getLongPressTimeout() + 33)
            } else if (event.action == KeyEvent.ACTION_UP) {
                val seek = remoteSeek
                if (seek != null && seek.keyCode == keyCode && seek.downTime == event.downTime) {
                    main.removeCallbacks(updateRemoteSeek); remoteSeek = null
                    if (event.isCanceled || seek.generation != playbackGeneration) { cancelSeekPreview(); updatePlayer() }
                    else commitSeekPreview()
                }
            }
            true
        }
    }

    private fun togglePlayback() {
        val active = player
        if (active == null || active.state.value.phase in setOf(PlaybackPhase.FAILED, PlaybackPhase.ENDED, PlaybackPhase.IDLE)) {
            if (!playbackLoading) currentSong?.let { play(it, fromQueue = true) }
            return
        }
        if (active.state.value.phase == PlaybackPhase.PLAYING) active.pause() else active.play()
        updatePlayer()
    }

    private fun showPlayer() {
        val alreadyShowingPlayer = inPlayer
        ++generation; inPlayer = true; clearStage()
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(pt(45), pt(30), pt(45), pt(30)) }
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        val cover = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = shape(SURFACE); clipToOutline = true }
        left.addView(cover, LinearLayout.LayoutParams(pt(250), pt(250)))
        currentSong?.cover?.takeIf(String::isNotBlank)?.let { Glide.with(this).load(it).centerCrop().into(cover) }
        left.addView(label(currentSong?.title.orEmpty(), 22, bold = true).apply { gravity = Gravity.CENTER; maxLines = 2 }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = pt(20) })
        left.addView(label(currentSong?.artistName.orEmpty(), 15, MUTED).apply { gravity = Gravity.CENTER; maxLines = 1 }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = pt(8) })
        row.addView(left, LinearLayout.LayoutParams(0, -2, .9f))
        val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pt(35), 0, 0, 0) }
        right.addView(label(currentSong?.title.orEmpty(), 21, TEXT, true).apply { maxLines = 1 })
        noteView = label(note, 14, MUTED).also { right.addView(it, LinearLayout.LayoutParams(-1, -2).apply { topMargin = pt(8); bottomMargin = pt(18) }) }
        val lyricArea = FrameLayout(this)
        lyricView = LyricsView(this).also {
            it.setLines(lyrics.map { lyric -> lyric.text })
            lyricArea.addView(it, FrameLayout.LayoutParams(-1, -1))
        }
        playerLoading = LoadingView(this, 32).also { lyricArea.addView(it, FrameLayout.LayoutParams(-1, -1)) }
        right.addView(lyricArea, LinearLayout.LayoutParams(-1, pt(474)))
        row.addView(right, LinearLayout.LayoutParams(0, -2, 1.1f)); stage.addView(row)
        updatePlayer()
        if (!alreadyShowingPlayer) footerPlay.requestFocus()
    }

    private fun step(delta: Int) {
        val index = queue.indexOfFirst { it.id == currentSong?.id }
        val next = index + delta
        if (index >= 0 && next in queue.indices) play(queue[next], fromQueue = true)
    }

    private fun leavePlayer() {
        inPlayer = false
        if (activeTab == Tab.CHARTS && rankingPage) { showRanking(restorePosition = true); return }
        val previous = screen
        if (previous != null) render(previous, true, savedPosition) else openTab(activeTab)
    }

    override fun onDestroy() {
        destroyed = true; ++generation; ++playbackGeneration; prepared = false
        playbackStartJob?.cancel(); observeJob?.cancel(); closePlayer(); playbackScope.cancel()
        workers.shutdownNow(); main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onStop() {
        cancelSeekPreview()
        super.onStop()
    }
}
