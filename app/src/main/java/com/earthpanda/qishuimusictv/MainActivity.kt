package com.earthpanda.qishuimusictv

import android.graphics.Color
import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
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
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.widget.AppCompatSeekBar
import androidx.fragment.app.FragmentActivity
import androidx.leanback.widget.HorizontalGridView
import androidx.leanback.widget.VerticalGridView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.example.appupdater.AppUpdater
import com.ai.playback.AndroidPlayer
import com.ai.playback.CommandResult
import com.ai.playback.NetworkRedirectResolver
import com.ai.playback.NetworkRedirectResult
import com.ai.playback.PlaybackOptions
import com.ai.playback.PlaybackPhase
import com.ai.playback.PlaybackSnapshot
import com.ai.playback.SeekMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference
import java.util.concurrent.Executors

private enum class Tab(val title: String, val icon: Int) {
    SEARCH("搜索", R.drawable.ic_nav_search), HOME("推荐", R.drawable.ic_nav_home), MOODS("心情与类型", R.drawable.ic_nav_moods),
    CHARTS("排行榜", R.drawable.ic_nav_charts), NEW("新歌", R.drawable.ic_nav_music), ARTISTS("歌手", R.drawable.ic_nav_artist),
    FAVORITES("我喜欢", R.drawable.ic_nav_favorite), SETTINGS("设置", R.drawable.ic_nav_settings)
}
private const val UPDATE_REPOSITORY = "earthpanda/QishuiMusicTV"
private const val SIDEBAR_TAB_DELAY_MS = 200L
private enum class SearchKind(val title: String) { ALL("综合"), TRACK("歌曲"), ARTIST("歌手"), ALBUM("专辑"), PLAYLIST("歌单") }
private data class Screen(val title: String, val subtitle: String, val rows: List<MusicRow>, val retry: (() -> Unit)? = null)
private data class Lyric(val atMs: Long, val text: String)
private data class RemoteSeek(val keyCode: Int, val downTime: Long, val originMs: Long, val durationMs: Long, val generation: Int)

class MainActivity : FragmentActivity() {
    override fun getResources(): Resources = ScreenUnits.adapt(super.getResources())
    private val repo = SodaRepository()
    private val workers = Executors.newFixedThreadPool(3)
    private val accountWorker = Executors.newSingleThreadExecutor()
    private val account by lazy { SodaAccount(applicationContext) }
    private var accountEpoch = 0
    private var qrBitmap: Bitmap? = null
    private var qrDeadlineElapsedMs = 0L
    private var qrReadyElapsedMs = 0L
    private var qrMessage = "正在获取二维码"
    private var qrTask: Runnable? = null
    private var qrSequence = 0
    private var qrScanned = false
    private var qrNeedsManualRefresh = false
    private var qrAutoRefreshes = 0
    private var qrPollFailures = 0
    private var accountResumePending = false
    private var accountResumeFocus = false
    private val main = Handler(Looper.getMainLooper())
    private var pendingTabLoad: Runnable? = null
    private var pendingChartLoad: Runnable? = null
    private var pendingSearchTab: Runnable? = null
    private lateinit var stage: FrameLayout
    private lateinit var contentHost: FrameLayout
    private lateinit var playerDetails: PlayerDetailsView
    private lateinit var sidebar: LinearLayout
    private var footerFocusOrigin: WeakReference<View>? = null
    private var nowPlayingFocusOrigin: WeakReference<View>? = null
    private var playerFocusOrigin: WeakReference<View>? = null
    private lateinit var backHint: TextView
    private lateinit var detailsGuide: TextView
    private var visitedFooter = false
    private val hideBackHint = Runnable { backHint.visibility = View.GONE }
    private val hideDetailsGuide = Runnable { dismissDetailsGuide() }
    private lateinit var nowPlaying: LinearLayout
    private lateinit var footerTitle: TextView
    private lateinit var footerArtist: TextView
    private lateinit var footerCover: ImageView
    private lateinit var footerPlay: TextView
    private lateinit var footerPrevious: TextView
    private lateinit var footerNext: TextView
    private lateinit var footerFavorite: ImageView
    private lateinit var queueOverlay: FrameLayout
    private lateinit var queuePanel: LinearLayout
    private lateinit var queueList: VerticalGridView
    private lateinit var queueTitle: TextView
    private lateinit var queueEmpty: TextView
    private lateinit var queueUnderlyingRoot: ViewGroup
    private lateinit var queueAdapter: PlaybackQueueAdapter
    private var queueFocusOrigin: WeakReference<View>? = null
    private var favoriteState: Boolean? = null
    private var favoriteBusy = false
    private var favoriteGeneration = 0
    private var lastFocusedControl: View? = null
    private var contentDownTime: Long? = null
    private var footerRightDownTime: Long? = null
    private var sidebarVerticalDownTime: Long? = null
    private var sidebarRightDownTime: Long? = null
    private lateinit var footerElapsed: TextView
    private lateinit var footerDuration: TextView
    private val tabs = mutableMapOf<Tab, TextView>()
    private val updateButtonId = View.generateViewId()
    private val searchInputId = View.generateViewId()
    private val favoritesActionId = View.generateViewId()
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
    private var searchResults: SodaSearchResults? = null
    private var searchKind = SearchKind.ALL
    private var currentGrid: VerticalGridView? = null
    private var rankingPage = false
    private var selectedChart = 0
    private var chartTabs: HorizontalGridView? = null
    private var searchTabs: HorizontalGridView? = null
    private var currentSong: Track? = null
    private var queue: List<Track> = emptyList()
    private var player: AndroidPlayer? = null
    private val playbackScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var playbackStartJob: Job? = null
    private var prepared = false
    private var playbackLoading = false
    private var lyricsLoading = false
    private var note = ""
    private var lyrics: List<Lyric> = emptyList()
    private var lyricOffsetMs: Long? = null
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
        lifecycleScope.launch(Dispatchers.IO) { AppUpdater.cleanupInstalled(applicationContext) }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (::queueOverlay.isInitialized && queueOverlay.visibility == View.VISIBLE) { hideQueue(); return }
                dismissBackHint()
                dismissDetailsGuide()
                if (inPlayer) { leavePlayer(); return }
                if (inSubpage) {
                    openTab(activeTab, focusContent = true)
                    return
                }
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
                    tabs[Tab.SETTINGS]?.hasFocus() == true && currentSong == null) return true
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0 &&
                    ((event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && tabs[Tab.SETTINGS]?.hasFocus() == true) ||
                        (event.keyCode == KeyEvent.KEYCODE_DPAD_UP && tabs[Tab.SEARCH]?.hasFocus() == true))) return true
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL; setPadding(pt(18), pt(24), pt(12), pt(16)); setBackgroundColor(Color.rgb(12, 12, 12))
        }
        body.addView(sidebar, LinearLayout.LayoutParams(pt(182), -1))
        sidebar.addView(label("♫  汽水音乐", 19, bold = true), LinearLayout.LayoutParams(-1, pt(48)))
        val focusedState = intArrayOf(android.R.attr.state_focused)
        val activeState = intArrayOf(android.R.attr.state_activated)
        val defaultState = intArrayOf()
        val tabColors = ColorStateList(arrayOf(focusedState, activeState, defaultState), intArrayOf(ACCENT, ACCENT, MUTED))
        Tab.entries.forEach { tab ->
            if (tab == Tab.SETTINGS) sidebar.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))
            if (tab == Tab.FAVORITES) {
                sidebar.addView(label("我的音乐", 12, MUTED).apply {
                    gravity = Gravity.BOTTOM; setPadding(pt(14), 0, 0, pt(5))
                }, LinearLayout.LayoutParams(-1, pt(34)))
            }
            val item = label(tab.title, 16).apply {
                id = View.generateViewId()
                isFocusable = true
                gravity = Gravity.CENTER_VERTICAL; setPadding(pt(14), 0, pt(10), 0); contentDescription = tab.title
                val icon = getDrawable(tab.icon)!!.mutate().apply {
                    setBounds(0, 0, pt(18), pt(18))
                }
                setCompoundDrawables(icon, null, null, null); compoundDrawablePadding = pt(10)
                compoundDrawableTintList = tabColors
                setTextColor(tabColors)
                background = StateListDrawable().apply {
                    addState(focusedState, shape(Color.rgb(52, 66, 77), ACCENT))
                    addState(activeState, shape(Color.rgb(38, 47, 54)))
                    addState(defaultState, shape(Color.TRANSPARENT))
                }
                setOnClickListener {
                    if (inSubpage || inPlayer) {
                        showBackHint()
                        return@setOnClickListener
                    }
                    cancelPendingTab()
                    if (tab == Tab.HOME && activeTab == Tab.HOME) mode(null)
                    else if (tab == Tab.SEARCH) focusSearchInput()
                    else openTab(tab, focusContent = tab == Tab.SETTINGS || (tab == Tab.FAVORITES && !account.hasSession))
                }
                if (tab == Tab.SETTINGS) nextFocusRightId = updateButtonId
            }
            sidebar.addView(item, LinearLayout.LayoutParams(-1, pt(if (tab == Tab.SEARCH) 54 else 46)).apply {
                bottomMargin = pt(if (tab == Tab.SEARCH) 12 else 3)
            })
            tabs[tab] = item
        }
        tabs.values.zipWithNext().forEach { (upper, lower) ->
            upper.nextFocusDownId = lower.id
            lower.nextFocusUpId = upper.id
        }
        body.addView(View(this).apply { setBackgroundColor(Color.rgb(35, 39, 43)) }, LinearLayout.LayoutParams(pt(1).coerceAtLeast(1), -1))
        stage = object : FrameLayout(this) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean = handleStageKey(event) || super.dispatchKeyEvent(event)
        }.apply {
            clipChildren = false; clipToPadding = false
            setOnFocusChangeListener { view, focused ->
                if (!focused) { view.isFocusableInTouchMode = false; view.isFocusable = false }
            }
        }
        contentHost = FrameLayout(this)
        stage.addView(contentHost, FrameLayout.LayoutParams(-1, -1))
        playerDetails = PlayerDetailsView(this).apply { visibility = View.GONE }
        stage.addView(playerDetails, FrameLayout.LayoutParams(-1, -1))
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
            setPadding(pt(16), 0, pt(16), 0)
            setOnClickListener { if (currentSong != null) showPlayer() }
            setOnFocusChangeListener { _, _ -> styleNowPlaying() }
        }
        footerCover = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = shape(SURFACE); clipToOutline = true }
        nowPlaying.addView(footerCover, LinearLayout.LayoutParams(pt(44), pt(44)))
        val songText = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL; setPadding(pt(10), 0, 0, 0) }
        footerTitle = label("还没有播放", 13, TEXT, true).apply {
            maxLines = 1
            gravity = Gravity.CENTER_VERTICAL
        }
        footerArtist = label("", 11, MUTED).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        footerFavorite = ImageView(this).apply {
            id = View.generateViewId()
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(pt(6), pt(5), pt(6), pt(5))
            tvFocus(nav = true)
            setOnClickListener { toggleFavorite() }
            visibility = View.GONE
            val focusStyle = onFocusChangeListener
            setOnFocusChangeListener { view, focused ->
                focusStyle?.onFocusChange(view, focused)
                updateFavorite()
            }
        }
        songText.addView(footerTitle, LinearLayout.LayoutParams(-2, pt(28)))
        songText.addView(footerArtist, LinearLayout.LayoutParams(-2, pt(16)))
        nowPlaying.addView(songText, LinearLayout.LayoutParams(-2, -2))
        nowPlaying.marqueeOnFocus(footerTitle)
        val songGroup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(nowPlaying, LinearLayout.LayoutParams(-2, pt(64)))
            addView(footerFavorite, LinearLayout.LayoutParams(pt(34), pt(28)).apply {
                marginStart = pt(4)
                topMargin = pt(10)
            })
        }
        val nowPlayingArea = FrameLayout(this).apply {
            setPadding(0, 0, pt(32), 0)
            addView(songGroup, FrameLayout.LayoutParams(-2, pt(64), Gravity.START or Gravity.CENTER_VERTICAL))
            addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
                val textWidth = view.width - view.paddingRight - pt(44 + 16 + 16 + 10)
                val titleWidth = (textWidth - pt(38)).coerceAtLeast(0)
                if (footerTitle.maxWidth != titleWidth) footerTitle.maxWidth = titleWidth
                if (footerArtist.maxWidth != titleWidth) footerArtist.maxWidth = titleWidth
            }
        }
        footer.addView(nowPlayingArea, LinearLayout.LayoutParams(0, pt(64), 1f))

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
        footerPrevious.nextFocusLeftId = footerFavorite.id
        footerFavorite.nextFocusLeftId = nowPlaying.id
        footerFavorite.nextFocusRightId = footerPrevious.id
        footerFavorite.nextFocusDownId = seekBar!!.id
        controls.addView(View(this), LinearLayout.LayoutParams(pt(14), pt(1)))
        footerPlay = footerControl("▶") { togglePlayback() }.apply { id = View.generateViewId() }
        tabs[Tab.SETTINGS]?.nextFocusDownId = footerPlay.id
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

        footer.addView(label("按 MENU 弹出播放队列", 12, MUTED).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }, LinearLayout.LayoutParams(0, pt(64), 1f))
        root.addView(footer, LinearLayout.LayoutParams(-1, pt(74)))
        backHint = navigationHint(R.string.press_back_up)
        detailsGuide = navigationHint(R.string.details_guide, Color.rgb(194, 151, 89))
        val shell = FrameLayout(this).apply {
            addView(root, FrameLayout.LayoutParams(-1, -1))
            addView(backHint, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = pt(84)
            })
            addView(detailsGuide, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply {
                marginStart = pt(16)
                bottomMargin = pt(84)
            })
        }
        queueOverlay = FrameLayout(this).apply {
            visibility = View.GONE; isClickable = true; setBackgroundColor(0x99000000.toInt())
            setOnClickListener { hideQueue() }
        }
        queuePanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(pt(20), pt(22), pt(20), pt(14))
            setBackgroundColor(Color.rgb(20, 21, 23)); isClickable = true
            elevation = pt(16).toFloat(); clipChildren = false; clipToPadding = false
        }
        queueTitle = label("播放队列", 20, bold = true).apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        queuePanel.addView(queueTitle, LinearLayout.LayoutParams(-1, pt(48)))
        queuePanel.addView(View(this).apply { setBackgroundColor(Color.rgb(48, 48, 48)) }, LinearLayout.LayoutParams(-1, pt(1).coerceAtLeast(1)))
        val queueContent = FrameLayout(this)
        queueList = VerticalGridView(this).apply {
            setNumColumns(1); setVerticalSpacing(pt(4)); itemAnimator = null
            clipChildren = false; clipToPadding = false; setPadding(pt(4), pt(10), pt(4), pt(10))
        }
        queueAdapter = PlaybackQueueAdapter { song ->
            if (song.id != currentSong?.id) {
                play(song, fromQueue = true)
            } else if (player?.state?.value?.phase != PlaybackPhase.PLAYING && !playbackLoading) {
                togglePlayback()
            }
        }
        queueList.adapter = queueAdapter
        queueList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                queueAdapter.onViewportChanged(recyclerView)
            }
        })
        queueContent.addView(queueList, FrameLayout.LayoutParams(-1, -1))
        queueEmpty = label("播放队列为空", 15, MUTED).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
            isFocusableInTouchMode = true
        }
        queueContent.addView(queueEmpty, FrameLayout.LayoutParams(-1, -1))
        queuePanel.addView(queueContent, LinearLayout.LayoutParams(-1, 0, 1f))
        queueOverlay.addView(queuePanel, FrameLayout.LayoutParams(pt(360), -1, Gravity.END))
        shell.addView(queueOverlay, FrameLayout.LayoutParams(-1, -1))
        queueUnderlyingRoot = root
        setContentView(shell)
        shell.viewTreeObserver.addOnGlobalFocusChangeListener { previous, focused ->
            val tab = tabs.entries.firstOrNull { it.value === focused }?.key
            if (tab != null) {
                tabs[activeTab]?.isActivated = false
                scheduleSidebarTab(tab)
            } else if (previous is TextView && tabs.containsValue(previous)) {
                cancelPendingTab()
                tabs[activeTab]?.isActivated = true
            }
        }
        shell.viewTreeObserver.addOnGlobalFocusChangeListener { old, new ->
            dismissBackHint()
            if (new === nowPlaying) {
                nowPlayingFocusOrigin = old?.takeIf { isInside(it, footer) && it !== nowPlaying }?.let { WeakReference(it) }
            }
            if (new == null || !isInside(new, footer)) {
                visitedFooter = false
                dismissDetailsGuide()
            } else if (old != null && !isInside(old, footer)) {
                footerFocusOrigin = WeakReference(old)
            }
            if (new === footerPrevious || new === footerPlay || new === footerNext) {
                lastFocusedControl = new
                if (!inPlayer && !visitedFooter && currentSong != null) {
                    visitedFooter = true
                    showDetailsGuide()
                }
            }
        }
        updatePlayer()
    }

    private fun navigationHint(message: Int, border: Int? = null) = label(getString(message), 14).apply {
        setPadding(pt(14), pt(8), pt(14), pt(8))
        background = shape(Color.rgb(36, 47, 56), border)
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        visibility = View.GONE
    }

    private fun showBackHint() {
        dismissDetailsGuide()
        backHint.visibility = View.VISIBLE
        main.removeCallbacks(hideBackHint)
        main.postDelayed(hideBackHint, 2_500)
    }

    private fun dismissBackHint() {
        main.removeCallbacks(hideBackHint)
        backHint.visibility = View.GONE
    }

    private fun showDetailsGuide() {
        val preferences = getPreferences(MODE_PRIVATE)
        val count = preferences.getInt("details_guide_count", 0)
        if (count >= 3) return
        dismissBackHint()
        detailsGuide.visibility = View.VISIBLE
        styleNowPlaying()
        preferences.edit().putInt("details_guide_count", count + 1).apply()
        main.postDelayed(hideDetailsGuide, 7_000)
    }

    private fun dismissDetailsGuide() {
        main.removeCallbacks(hideDetailsGuide)
        if (detailsGuide.visibility == View.GONE) return
        detailsGuide.visibility = View.GONE
        styleNowPlaying()
    }

    private fun styleNowPlaying() {
        val focused = nowPlaying.isFocused
        val guided = ::detailsGuide.isInitialized && detailsGuide.visibility == View.VISIBLE
        nowPlaying.background = when {
            focused -> shape(Color.rgb(52, 66, 77), ACCENT)
            guided -> shape(Color.rgb(39, 32, 24))
            else -> null
        }
        if (guided) detailsGuide.setText(if (focused) R.string.details_guide_selected else R.string.details_guide)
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
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && nowPlaying.isFocused) {
                footerRightDownTime = event.downTime
                if (!restoreFocus(nowPlayingFocusOrigin?.get()) && !restoreFocus(footerFavorite)) {
                    if (!restoreFocus(footerPrevious)) restoreFocus(footerPlay)
                }
                return true
            }
            if (footerRightDownTime == event.downTime) {
                if (event.action == KeyEvent.ACTION_UP) footerRightDownTime = null
                return true
            }
        }
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.downTime == contentDownTime) {
            if (event.action == KeyEvent.ACTION_UP) contentDownTime = null
            return true
        }
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                if (seekBar?.hasFocus() == true) {
                    footerPlay.requestFocus()
                } else if (inPlayer) {
                    showBackHint()
                } else {
                    val origin = footerFocusOrigin?.get()
                    if (!restoreFocus(origin) && !focusContent()) {
                        if (inSubpage) focusStage() else tabs[activeTab]?.requestFocus()
                    }
                }
            }
            return true
        }
        return false
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (::queueOverlay.isInitialized && queueOverlay.visibility == View.VISIBLE && event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) hideQueue()
            return true
        }
        if (event.keyCode == KeyEvent.KEYCODE_MENU) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                if (queueOverlay.visibility == View.VISIBLE) hideQueue() else showQueue()
            }
            return true
        }
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
            if (event.action == KeyEvent.ACTION_DOWN && sidebar.hasFocus()) {
                sidebarVerticalDownTime = event.downTime
                cancelPendingTab()
            } else if (event.action == KeyEvent.ACTION_UP && sidebarVerticalDownTime == event.downTime) {
                sidebarVerticalDownTime = null
                focusedSidebarTab()?.let(::scheduleSidebarTab)
            }
        }
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
            if (sidebarRightDownTime == event.downTime) {
                if (event.action == KeyEvent.ACTION_UP) sidebarRightDownTime = null
                return true
            }
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && !inSubpage && !inPlayer) {
                val tab = focusedSidebarTab()
                if (tab != null && (tab == Tab.SEARCH || tab == Tab.FAVORITES || tab != activeTab)) {
                    sidebarRightDownTime = event.downTime
                    when (tab) {
                        Tab.SEARCH -> focusSearchInput()
                        Tab.FAVORITES -> focusFavoritesContent()
                        else -> openTab(tab, focusContent = true)
                    }
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun focusSearchInput() {
        cancelPendingTab()
        if (activeTab != Tab.SEARCH) openTab(Tab.SEARCH)
        contentHost.findViewById<EditText>(searchInputId)?.requestFocus()
    }

    private fun focusFavoritesContent() {
        cancelPendingTab()
        if (activeTab != Tab.FAVORITES) {
            openTab(Tab.FAVORITES, focusContent = true)
            return
        }
        currentGrid?.let { grid ->
            val rows = screen?.rows.orEmpty()
            if (rows.any { it is MusicRow.Loading }) {
                focusStage()
                return
            }
            if (rows.any { it is MusicRow.Song || it is MusicRow.Message && it.retry } && grid.requestFocus()) return
        }
        if (!restoreFocus(contentHost.findViewById(favoritesActionId))) focusStage()
    }

    private fun showQueue() {
        cancelPendingTab()
        cancelPendingChart()
        pendingSearchTab?.let(main::removeCallbacks)
        pendingSearchTab = null
        cancelSeekPreview(); dismissBackHint(); dismissDetailsGuide()
        queueFocusOrigin = currentFocus?.let { WeakReference(it) }
        queueUnderlyingRoot.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        queueUnderlyingRoot.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        queueOverlay.visibility = View.VISIBLE
        updateSongListPlayback(playing = false)
        refreshQueue()
        queueOverlay.post {
            if (queueOverlay.visibility == View.VISIBLE) {
                if (queue.isEmpty()) queueEmpty.requestFocus() else queueList.requestFocus()
            }
        }
    }

    private fun hideQueue() {
        queueOverlay.visibility = View.GONE
        queueAdapter.setPlaying(false)
        updateSongListPlayback()
        queueUnderlyingRoot.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        queueUnderlyingRoot.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        val origin = queueFocusOrigin?.get(); queueFocusOrigin = null
        if (restoreFocus(origin)) return
        if (inPlayer) restoreFocus(nowPlaying)
        else if (!focusContent()) tabs[activeTab]?.requestFocus()
    }

    private fun refreshQueue() {
        queueTitle.text = "播放队列 · ${queue.size} 首"
        queueEmpty.visibility = if (queue.isEmpty()) View.VISIBLE else View.GONE
        queueList.visibility = if (queue.isEmpty()) View.GONE else View.VISIBLE
        queueAdapter.update(queue, currentSong?.id)
        queueAdapter.setPlaying(player?.state?.value?.phase == PlaybackPhase.PLAYING)
        if (queue.isNotEmpty()) queueList.setSelectedPosition(queueAdapter.currentPosition.coerceAtLeast(0))
    }

    private fun attachMusicGrid(grid: VerticalGridView, adapter: MusicRowsAdapter) {
        grid.adapter = adapter
        currentGrid = grid
        updateSongListPlayback()
        grid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                adapter.onViewportChanged(recyclerView)
            }
        })
    }

    private fun updateSongListPlayback(playing: Boolean = player?.state?.value?.phase == PlaybackPhase.PLAYING) {
        val adapter = currentGrid?.adapter as? MusicRowsAdapter ?: return
        adapter.setPlayback(currentSong?.id, playing && queueOverlay.visibility != View.VISIBLE)
    }

    private fun handleStageKey(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_UP && focusChartTabsFromFirstRow()) return true
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_UP && focusSearchTabsFromFirstRow()) return true
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode in setOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN) &&
            moveShelfFocus(if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP) -1 else 1)) return true
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && moveContentEndToPlayer(event.downTime)) return true
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) return handleContentLeft(event)
        return false
    }

    private fun handleContentLeft(event: KeyEvent): Boolean {
        val focused = currentFocus ?: return false
        var ancestor: View? = focused
        while (ancestor != null && ancestor !== stage) {
            if (ancestor is HorizontalGridView && ancestor.selectedPosition > 0) return false
            ancestor = ancestor.parent as? View
        }
        if (inSubpage || inPlayer) {
            if (event.repeatCount == 0) showBackHint()
            return true
        }
        if (activeTab == Tab.SEARCH) {
            if (focused is EditText && maxOf(focused.selectionStart, focused.selectionEnd) > 0) return false
            val next = focused.focusSearch(View.FOCUS_LEFT)
            if (next != null && next !== focused && isInside(next, contentHost)) return false
        }
        return tabs[activeTab]?.requestFocus() == true
    }

    private fun restoreFocus(view: View?): Boolean =
        view?.isAttachedToWindow == true && view.isShown && view.isFocusable && view.requestFocus()

    private fun focusContent(): Boolean =
        currentGrid?.takeIf { (it.adapter?.itemCount ?: 0) > 0 }?.requestFocus() == true ||
            contentHost.requestFocus()

    private fun focusStage() {
        stage.isFocusableInTouchMode = true
        stage.descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
        stage.requestFocus()
        stage.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
    }

    private fun updateSidebarFocus() {
        sidebar.descendantFocusability =
            if (inPlayer || inSubpage) ViewGroup.FOCUS_BLOCK_DESCENDANTS else ViewGroup.FOCUS_AFTER_DESCENDANTS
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

    private fun focusSearchTabsFromFirstRow(): Boolean {
        if (activeTab != Tab.SEARCH || inPlayer || inSubpage) return false
        val grid = currentGrid ?: return false
        val adapter = grid.adapter as? MusicRowsAdapter ?: return false
        var node: View? = currentFocus
        var row: View? = null
        while (node != null && node !== grid) {
            if (node.parent === grid) row = node
            node = node.parent as? View
        }
        val position = row?.let(grid::getChildAdapterPosition) ?: return false
        if (position !in adapter.currentList.indices || adapter.currentList.take(position).any {
                it is MusicRow.Song || it is MusicRow.SearchCard || it is MusicRow.Shelf || (it is MusicRow.Message && it.retry)
            }) return false
        val tabs = searchTabs ?: return false
        tabs.setSelectedPosition(searchKind.ordinal)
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
        adapter.prepareShelfSelection(vertical, nextRow, column)
        vertical.setSelectedPosition(nextRow)
        return true
    }

    private fun clearStage() {
        cancelSeekPreview()
        cancelPendingChart()
        pendingSearchTab?.let(main::removeCallbacks)
        pendingSearchTab = null
        chartTabs = null
        searchTabs = null
        currentGrid = null
        if (contentHost.hasFocus()) focusStage()
        contentHost.removeAllViews()
    }

    private fun openTab(tab: Tab, focusContent: Boolean = false) {
        cancelPendingTab()
        dismissBackHint()
        accountEpoch++
        qrTask?.let(main::removeCallbacks); qrTask = null
        if (!inPlayer && !inSubpage && activeTab != tab) {
            currentGrid?.let { tabPositions[activeTab] = it.selectedPosition.coerceAtLeast(0) }
        }
        tabs[activeTab]?.isActivated = false
        activeTab = tab; inPlayer = false; inSubpage = false; rankingPage = false
        updateSidebarFocus()
        tabs[tab]?.isActivated = !sidebar.hasFocus()
        val cached = tabScreens[tab]
        if (cached != null && tab !in setOf(Tab.CHARTS, Tab.SEARCH, Tab.FAVORITES)) {
            ++generation
            render(cached, focus = focusContent, position = tabPositions[tab] ?: 0)
            return
        }
        if (focusContent) focusStage()
        when (tab) {
            Tab.HOME -> home()
            Tab.MOODS -> moods()
            Tab.CHARTS -> showRanking(focusContent)
            Tab.NEW -> chart(repo.charts[1], false)
            Tab.ARTISTS -> artists()
            Tab.SEARCH -> searchPage(focusContent)
            Tab.FAVORITES -> accountPage(tab, focusContent)
            Tab.SETTINGS -> showSettings(focusContent)
        }
    }

    private fun showSettings(focusContent: Boolean) {
        ++generation
        screen = null
        clearStage()
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(pt(24), pt(24), pt(24), pt(24))
        }
        val version = label("当前版本 ${BuildConfig.VERSION_NAME}", 26, bold = true).apply {
            gravity = Gravity.CENTER
        }
        page.addView(version, LinearLayout.LayoutParams(-1, -2))
        val checkUpdate = label("检测更新", 17, bold = true).apply {
            id = updateButtonId
            gravity = Gravity.CENTER
            tvFocus()
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = android.widget.Button::class.java.name
                }
            }
            setOnClickListener { AppUpdater.checkAndPrompt(this@MainActivity, lifecycleScope, UPDATE_REPOSITORY) }
        }
        page.addView(checkUpdate, LinearLayout.LayoutParams(pt(180), pt(48)).apply { topMargin = pt(20) })
        contentHost.addView(page, FrameLayout.LayoutParams(-1, -1))
        if (focusContent) checkUpdate.requestFocus()
    }

    private fun enterSubpage() {
        cancelPendingTab()
        currentGrid?.let { tabPositions[activeTab] = it.selectedPosition.coerceAtLeast(0) }
        if (!stage.hasFocus()) focusStage()
        inSubpage = true
        updateSidebarFocus()
    }

    private fun cancelPendingTab() {
        pendingTabLoad?.let(main::removeCallbacks)
        pendingTabLoad = null
    }

    private fun focusedSidebarTab(): Tab? = tabs.entries.firstOrNull { it.value.isFocused }?.key

    private fun scheduleSidebarTab(tab: Tab) {
        cancelPendingTab()
        if (sidebarVerticalDownTime != null || tab == activeTab || inSubpage || inPlayer || !hasWindowFocus()) return
        val task = Runnable {
            pendingTabLoad = null
            if (!destroyed && tabs[tab]?.isFocused == true && hasWindowFocus()) openTab(tab)
        }
        pendingTabLoad = task
        main.postDelayed(task, SIDEBAR_TAB_DELAY_MS)
    }

    private fun cancelPendingChart() {
        pendingChartLoad?.let(main::removeCallbacks)
        pendingChartLoad = null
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
        if (subpage) enterSubpage()
        load(chart.title, "", "榜单暂时没有歌曲") { repo.chart(chart.id).mapIndexed { i, song -> MusicRow.Song("${chart.id}:${song.id}", song, i + 1) } }
    }

    private fun mode(mode: Mode?) {
        enterSubpage()
        load(mode?.title ?: "随便听听", "汽水音乐 · 听歌模式", "暂时没有歌曲") {
            repo.feed(mode).mapIndexed { i, song -> MusicRow.Song("feed:${song.id}", song, i + 1) }
        }
    }

    private fun artist(artist: Artist) {
        enterSubpage()
        load(artist.name, "歌手 · 汽水音乐", "暂时没有歌曲") {
            repo.artistTracks(artist.id).mapIndexed { i, song -> MusicRow.Song("artist:${song.id}", song, i + 1) }
        }
    }

    private fun playlist(playlist: SodaPlaylist) {
        enterSubpage()
        load(playlist.title, "汽水歌单", "歌单暂时没有歌曲") {
            repo.playlist(playlist).mapIndexed { i, song -> MusicRow.Song("playlist:${song.id}", song, i + 1) }
        }
    }

    private fun album(album: SodaAlbum) {
        enterSubpage()
        load(album.title, "汽水专辑", "专辑暂时没有歌曲") {
            repo.albumTracks(album.id).mapIndexed { i, song -> MusicRow.Song("album:${album.id}:${song.id}", song, i + 1) }
        }
    }

    private fun accountPage(tab: Tab, focusContent: Boolean) {
        val epoch = accountEpoch
        if (account.hasSession) {
            clearStage()
            val loading = FrameLayout(this).apply { addView(LoadingView(this@MainActivity), FrameLayout.LayoutParams(-1, -1)) }
            contentHost.addView(loading, FrameLayout.LayoutParams(-1, -1))
            accountWorker.execute {
                val result = runCatching {
                    val profile = account.profile()
                    profile to account.playlists(profile)
                }
                main.post {
                    if (destroyed || epoch != accountEpoch || activeTab != tab) return@post
                    val focus = stage.isFocused
                    result.onSuccess { (profile, lists) ->
                        if (currentSong != null && favoriteState == null && !favoriteBusy) currentSong?.let(::refreshFavorite)
                        showFavorites(profile, lists, focus)
                    }.onFailure {
                        showAccountError(tab, focus)
                    }
                }
            }
        } else showAccountLogin(tab, focusContent, epoch)
    }

    private fun showAccountError(tab: Tab, focusContent: Boolean) {
        clearStage()
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(pt(40), pt(35), pt(34), 0)
            addView(label(tab.title, 30, bold = true), LinearLayout.LayoutParams(-1, pt(70)))
            addView(label("账号内容暂时无法读取，请检查网络或重新登录", 16, MUTED), LinearLayout.LayoutParams(-1, pt(50)))
        }
        val retry = label("重试", 16, bold = true).apply {
            id = favoritesActionId
            gravity = Gravity.CENTER; tvFocus(); setOnClickListener { accountPage(tab, true) }
        }
        val logout = label("重新登录", 16, bold = true).apply { gravity = Gravity.CENTER; tvFocus(); setOnClickListener { resetAccount(tab) } }
        val actions = LinearLayout(this).apply { addView(retry, LinearLayout.LayoutParams(pt(140), pt(52))); addView(logout, LinearLayout.LayoutParams(pt(160), pt(52)).apply { marginStart = pt(16) }) }
        page.addView(actions); contentHost.addView(page)
        if (focusContent) retry.requestFocus()
    }

    private fun resetAccount(tab: Tab) {
        ++favoriteGeneration; favoriteState = null; favoriteBusy = false; updateFavorite()
        ++accountEpoch; qrTask?.let(main::removeCallbacks); qrTask = null
        qrBitmap = null; qrDeadlineElapsedMs = 0
        qrScanned = false; qrNeedsManualRefresh = false; qrAutoRefreshes = 0; qrPollFailures = 0
        accountWorker.execute {
            account.logout()
            main.post {
                if (destroyed) return@post
                updateFavorite()
                if (activeTab == tab) accountPage(tab, true)
            }
        }
    }

    private fun showFavorites(profile: AccountProfile, lists: List<AccountPlaylist>, focusContent: Boolean) {
        val liked = favoritePlaylist(lists)
        if (liked == null) {
            render(Screen("我喜欢", profile.name, listOf(MusicRow.Empty("暂时没有喜欢的歌曲"))), focus = focusContent)
            return
        }
        load("我喜欢", profile.name, "暂时没有喜欢的歌曲") {
            repo.playlist(SodaPlaylist(liked.id, liked.title, liked.count, liked.cover), account.cookieForRequest())
                .mapIndexed { i, song -> MusicRow.Song("liked:${song.id}", song, i + 1) }
        }
    }

    private fun showAccountLogin(tab: Tab, focusContent: Boolean, epoch: Int) {
        clearStage()
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(pt(40), pt(29), pt(34), pt(20))
            addView(label(tab.title, 30, bold = true), LinearLayout.LayoutParams(-1, pt(70)))
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val qr = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setBackgroundColor(Color.WHITE); setPadding(pt(10), pt(10), pt(10), pt(10)) }
        val qrLoading = LoadingView(this).apply { visibility = View.GONE }
        val qrSlot = FrameLayout(this).apply {
            addView(qr, FrameLayout.LayoutParams(-1, -1))
            addView(qrLoading, FrameLayout.LayoutParams(-1, -1))
        }
        row.addView(qrSlot, LinearLayout.LayoutParams(pt(240), pt(240)))
        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pt(34), 0, 0, 0)
            clipToPadding = false
        }
        info.addView(label("使用汽水音乐 App 扫码登录", 22, bold = true), LinearLayout.LayoutParams(-1, pt(48)))
        info.addView(label("请在手机上确认登录", 15, MUTED), LinearLayout.LayoutParams(-1, pt(40)))
        val status = label(qrMessage, 15, ACCENT)
        info.addView(status, LinearLayout.LayoutParams(-1, pt(45)))
        val refresh = label("刷新二维码", 16, bold = true).apply {
            id = favoritesActionId
            gravity = Gravity.CENTER; tvFocus()
        }
        info.addView(refresh, LinearLayout.LayoutParams(pt(150), pt(50)))
        row.addView(info, LinearLayout.LayoutParams(0, -2, 1f)); page.addView(row, LinearLayout.LayoutParams(-1, 0, 1f))
        contentHost.addView(page)
        var refreshing = false
        fun valid() = !destroyed && epoch == accountEpoch && activeTab == tab
        fun update() {
            qr.setImageBitmap(qrBitmap)
            qr.visibility = if (refreshing) View.INVISIBLE else View.VISIBLE
            qrLoading.visibility = if (refreshing) View.VISIBLE else View.GONE
            status.text = qrMessage
        }
        lateinit var poll: () -> Unit
        lateinit var create: (Boolean) -> Unit
        fun schedule(delay: Long) {
            qrTask?.let(main::removeCallbacks)
            val task = Runnable { if (valid()) poll() }; qrTask = task; main.postDelayed(task, delay)
        }
        poll = {
            val sequence = qrSequence
            accountWorker.execute {
                val result = runCatching { account.poll() }
                main.post {
                    if (!valid() || sequence != qrSequence) return@post
                    if (account.hasSession) { accountPage(tab, true); return@post }
                    result.onSuccess { state ->
                        qrPollFailures = 0
                        if (state.status == "scanned") qrScanned = true
                        if (state.status == "waiting" && !qrScanned && SystemClock.elapsedRealtime() - qrReadyElapsedMs >= 30_000) qrAutoRefreshes = 0
                        if (QrExpiry.shouldRefresh(state.status, qrScanned, SystemClock.elapsedRealtime() >= qrDeadlineElapsedMs)) {
                            create(true)
                            return@onSuccess
                        }
                        qrMessage = if (qrScanned && state.status in setOf("waiting", "limited")) "已扫码，请在手机上确认" else state.message
                        update()
                        when (state.status) {
                            "success" -> { qrBitmap = null; qrDeadlineElapsedMs = 0; accountPage(tab, true) }
                            "expired", "verify", "login_error" -> { qrBitmap = null; qrDeadlineElapsedMs = 0; qrNeedsManualRefresh = true; update() }
                            else -> schedule(if (state.status == "limited") 5_000 else 3_000)
                        }
                    }.onFailure {
                        qrPollFailures++
                        if (qrPollFailures < 3) {
                            qrMessage = if (qrScanned) "已扫码，正在重新连接" else "连接暂时中断，正在重试"
                            update(); schedule(qrPollFailures * 3_000L)
                        } else {
                            qrMessage = "登录暂时不可用，请刷新二维码"; qrNeedsManualRefresh = true; update()
                        }
                    }
                }
            }
        }
        create = create@{ automatic ->
            if (!automatic) { qrAutoRefreshes = 0; qrPollFailures = 0 }
            if (automatic && qrAutoRefreshes >= 3) {
                refreshing = false
                qrMessage = "二维码获取失败，请手动刷新"; qrNeedsManualRefresh = true; qrBitmap = null; update()
                return@create
            }
            if (automatic) qrAutoRefreshes++
            val sequence = ++qrSequence
            qrTask?.let(main::removeCallbacks); qrBitmap = null; qrDeadlineElapsedMs = 0; qrScanned = false
            refreshing = true
            qrNeedsManualRefresh = false; qrMessage = "正在获取二维码"; update()
            accountWorker.execute {
                val result = runCatching {
                    val ticket = account.createQr()
                    val matrix = com.google.zxing.MultiFormatWriter().encode(ticket.url, com.google.zxing.BarcodeFormat.QR_CODE, 512, 512)
                    val bitmap = Bitmap.createBitmap(matrix.width, matrix.height, Bitmap.Config.RGB_565).apply {
                        val pixels = IntArray(matrix.width * matrix.height) { n -> if (matrix[n % matrix.width, n / matrix.width]) Color.BLACK else Color.WHITE }
                        setPixels(pixels, 0, matrix.width, 0, 0, matrix.width, matrix.height)
                    }
                    ticket.expiresAtElapsedMs to bitmap
                }
                main.post {
                    if (!valid() || sequence != qrSequence) return@post
                    if (account.hasSession) { accountPage(tab, true); return@post }
                    result.onSuccess { (deadline, bitmap) ->
                        refreshing = false
                        qrBitmap = bitmap; qrDeadlineElapsedMs = deadline; qrReadyElapsedMs = SystemClock.elapsedRealtime(); qrMessage = "等待扫码"; update(); schedule(3_000)
                    }.onFailure {
                        if (automatic && qrAutoRefreshes < 3) {
                            qrMessage = "二维码获取失败，正在重试"; update()
                            val task = Runnable { if (valid() && sequence == qrSequence) create(true) }
                            qrTask = task; main.postDelayed(task, 3_000L * qrAutoRefreshes)
                        } else {
                            refreshing = false
                            qrMessage = "二维码获取失败，请刷新重试"; qrNeedsManualRefresh = true; update()
                        }
                    }
                }
            }
        }
        fun focusRefreshButton() {
            if (refresh.isInTouchMode) refresh.isFocusableInTouchMode = true
            refresh.requestFocus()
        }
        refresh.setOnClickListener {
            focusRefreshButton()
            if (!refreshing) create(false)
        }
        if (focusContent) focusRefreshButton()
        when {
            qrNeedsManualRefresh -> update()
            qrBitmap != null -> { update(); schedule(0) }
            else -> create(false)
        }
    }

    private fun showRanking(focusContent: Boolean) {
        ++generation
        inPlayer = false; inSubpage = false; rankingPage = true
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
        fun selectChart(index: Int) {
            if (index != selectedChart) {
                selectedChart = index
                (tabGrid.adapter as ChartTabsAdapter).select(index)
                loadRankingTracks(index)
            }
        }
        val tabAdapter = ChartTabsAdapter(
            onSelect = { index ->
                cancelPendingChart()
                selectChart(index)
            },
            onFocus = { view, index, focused ->
                cancelPendingChart()
                if (focused && index != selectedChart) {
                    val task = Runnable {
                        if (!destroyed && rankingPage && chartTabs === tabGrid && view.hasFocus()) selectChart(index)
                    }
                    pendingChartLoad = task
                    main.postDelayed(task, 200)
                }
            },
        )
        tabAdapter.setCharts(repo.charts, selectedChart)
        tabGrid.adapter = tabAdapter
        chartTabs = tabGrid
        page.addView(tabGrid, LinearLayout.LayoutParams(-1, pt(58)))
        val list = VerticalGridView(this).apply {
            setNumColumns(1); setWindowAlignment(VerticalGridView.WINDOW_ALIGN_LOW_EDGE)
            setPadding(pt(12), pt(12), pt(12), pt(12))
            setVerticalSpacing(pt(10)); itemAnimator = null; clipChildren = true; clipToPadding = true; setItemViewCacheSize(6)
        }
        val adapter = MusicRowsAdapter(::cardClick, { play(it) }, { loadRankingTracks(selectedChart) })
        attachMusicGrid(list, adapter)
        page.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        contentHost.addView(page)
        loadRankingTracks(selectedChart)
        if (focusContent) tabGrid.requestFocus()
    }

    private fun loadRankingTracks(index: Int) {
        val chart = repo.charts.getOrNull(index) ?: return
        val grid = currentGrid ?: return
        val adapter = grid.adapter as? MusicRowsAdapter ?: return
        val token = ++generation
        chartRows[chart.id]?.let { rows ->
            screen = Screen("排行榜", "", rows)
            adapter.submitList(rows) {
                val position = tabPositions[Tab.CHARTS] ?: 0
                if (rows.isNotEmpty()) grid.setSelectedPosition(position.coerceIn(0, rows.lastIndex))
            }
            return
        }
        adapter.submitList(listOf(MusicRow.Loading()))
        workers.execute {
            val result = runCatching { repo.chart(chart.id) }
            main.post {
                if (destroyed || token != generation || activeTab != Tab.CHARTS || !rankingPage) return@post
                val rows = result.fold(
                    { songs -> songs.mapIndexed { i, song -> MusicRow.Song("${chart.id}:${song.id}", song, i + 1) }.also { if (it.isNotEmpty()) chartRows[chart.id] = it }.ifEmpty { listOf(MusicRow.Empty("榜单暂时没有歌曲")) } },
                    { listOf(MusicRow.Message("error", it.message ?: "榜单暂时不可用，请稍后重试", true)) },
                )
                screen = Screen("排行榜", "", rows)
                adapter.submitList(rows)
            }
        }
    }

    private fun load(title: String, subtitle: String, emptyMessage: String = "暂时没有内容", block: () -> List<MusicRow>) {
        val token = ++generation
        val tabForResult = activeTab.takeIf { !inSubpage }
        val focusResult = stage.hasFocus()
        render(Screen(title, subtitle, listOf(MusicRow.Loading())))
        workers.execute {
            val result = runCatching(block)
            main.post {
                if (destroyed || token != generation) return@post
                val rows = result.getOrElse { listOf(MusicRow.Message("error", it.message ?: "暂时无法加载，请稍后重试", true)) }
                val value = Screen(title, subtitle, rows.ifEmpty { listOf(MusicRow.Empty(emptyMessage)) }) { load(title, subtitle, emptyMessage, block) }
                if (tabForResult != null && result.isSuccess && rows.isNotEmpty() && rows.any { it !is MusicRow.Message }) tabScreens[tabForResult] = value
                val focus = if (tabForResult == Tab.FAVORITES) stage.isFocused else focusResult && stage.hasFocus()
                render(value, focus = focus && !inPlayer)
            }
        }
    }

    private fun render(value: Screen, focus: Boolean = false, position: Int = 0) {
        screen = value
        clearStage()
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pt(40), pt(29), pt(34), pt(20)); clipChildren = true; clipToPadding = true }
        if (activeTab == Tab.FAVORITES && !inSubpage && account.hasSession) {
            val heading = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            heading.addView(label(value.title, 30, bold = true), LinearLayout.LayoutParams(0, pt(42), 1f))
            val logout = label("退出登录", 14, bold = true).apply {
                id = favoritesActionId
                gravity = Gravity.CENTER; tvFocus(nav = true); setOnClickListener { resetAccount(activeTab) }
            }
            heading.addView(logout, LinearLayout.LayoutParams(pt(100), pt(42)))
            page.addView(heading, LinearLayout.LayoutParams(-1, pt(42)))
        } else page.addView(label(value.title, 30, bold = true), LinearLayout.LayoutParams(-1, pt(42)))
        if (value.subtitle.isNotBlank()) page.addView(label(value.subtitle, 14, MUTED), LinearLayout.LayoutParams(-1, pt(46)))
        val grid = VerticalGridView(this).apply {
            setNumColumns(1)
            setWindowAlignment(VerticalGridView.WINDOW_ALIGN_LOW_EDGE)
            setPadding(pt(12), pt(12), pt(12), pt(12))
            setVerticalSpacing(pt(10)); itemAnimator = null; clipChildren = true; clipToPadding = true; setItemViewCacheSize(6)
        }
        val adapter = MusicRowsAdapter(::cardClick, { play(it) }, { value.retry?.invoke() })
        attachMusicGrid(grid, adapter)
        page.addView(grid, LinearLayout.LayoutParams(-1, 0, 1f)); contentHost.addView(page)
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
                    is MusicRow.Empty -> false
                    is MusicRow.Message -> row.retry
                    else -> true
                } }) grid.requestFocus()
            else if (focus) contentHost.findViewById<View>(favoritesActionId)?.requestFocus()
        }
    }

    private fun cardClick(card: MusicCard) = when (card) {
        is MusicCard.Start -> mode(null)
        is MusicCard.Mood -> mode(card.mode)
        is MusicCard.Ranking -> chart(card.chart)
        is MusicCard.Playlist -> playlist(card.playlist)
        is MusicCard.Singer -> artist(card.artist)
        is MusicCard.Album -> album(card.album)
    }

    private fun searchPage(focusResults: Boolean = false) {
        ++generation; inPlayer = false; screen = null; clearStage()
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pt(40), pt(29), pt(34), pt(20)) }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val input = EditText(this).apply {
            id = searchInputId
            hint = "搜索歌曲、歌手、专辑或歌单"; setSingleLine(true); setTextColor(TEXT); setHintTextColor(MUTED)
            setTextPtSize(18f); setPadding(pt(16), 0, pt(16), 0); background = shape(SURFACE)
            inputType = InputType.TYPE_CLASS_TEXT; imeOptions = EditorInfo.IME_ACTION_SEARCH
            setText(searchKeyword)
            setOnFocusChangeListener { _, focused ->
                background = if (focused) shape(Color.rgb(52, 66, 77), ACCENT) else shape(SURFACE)
            }
        }
        bar.addView(input, LinearLayout.LayoutParams(0, pt(52), 1f))
        val button = ImageView(this).apply {
            id = View.generateViewId()
            contentDescription = "搜索"
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(pt(23), pt(15), pt(23), pt(15))
            setImageResource(R.drawable.ic_nav_search)
            imageTintList = ColorStateList.valueOf(TEXT)
            tvFocus(scale = 1f)
        }
        bar.addView(button, LinearLayout.LayoutParams(pt(68), pt(52)).apply { marginStart = pt(12) })
        page.addView(bar, LinearLayout.LayoutParams(-1, pt(56)).apply { bottomMargin = pt(18) })
        val tabGrid = HorizontalGridView(this).apply {
            id = View.generateViewId(); setNumRows(1); setHorizontalSpacing(pt(10)); itemAnimator = null
            clipChildren = false; clipToPadding = false
        }
        page.addView(tabGrid, LinearLayout.LayoutParams(-1, pt(58)))
        val grid = VerticalGridView(this).apply {
            id = View.generateViewId(); setNumColumns(1); itemAnimator = null; setItemViewCacheSize(6)
            setWindowAlignment(VerticalGridView.WINDOW_ALIGN_LOW_EDGE)
            setPadding(pt(12), pt(8), pt(12), pt(8)); clipToPadding = true
        }
        lateinit var submitSearch: () -> Unit
        val adapter = MusicRowsAdapter(::cardClick, { play(it) }, { submitSearch() })
        attachMusicGrid(grid, adapter)
        page.addView(grid, LinearLayout.LayoutParams(-1, 0, 1f)); contentHost.addView(page)
        button.nextFocusDownId = tabGrid.id
        button.nextFocusLeftId = input.id
        input.nextFocusRightId = button.id
        input.nextFocusDownId = tabGrid.id
        grid.nextFocusUpId = tabGrid.id
        lateinit var tabAdapter: ChartTabsAdapter
        fun displayResults(restore: Boolean = false) {
            val result = searchResults ?: return
            val rows = buildList {
                fun section(title: String, values: List<MusicRow>) {
                    if (values.isNotEmpty()) { add(MusicRow.Message("heading:$title", title)); addAll(values) }
                }
                if (searchKind == SearchKind.ALL) section("你可能想搜", result.top.mapIndexed { i, hit ->
                    when (hit) {
                        is SodaSearchHit.Song -> MusicRow.Song("search:top:track:${hit.value.id}", hit.value, i + 1)
                        is SodaSearchHit.Singer -> MusicRow.SearchCard("search:top:artist:${hit.value.id}", MusicCard.Singer(hit.value))
                        is SodaSearchHit.Album -> MusicRow.SearchCard("search:top:album:${hit.value.id}", MusicCard.Album(hit.value))
                        is SodaSearchHit.Playlist -> MusicRow.SearchCard("search:top:playlist:${hit.value.id}", MusicCard.Playlist(hit.value))
                    }
                })
                if (searchKind == SearchKind.ALL || searchKind == SearchKind.ARTIST) section("歌手", result.artists.map { MusicRow.SearchCard("search:artist:${it.id}", MusicCard.Singer(it)) })
                if (searchKind == SearchKind.ALL || searchKind == SearchKind.TRACK) {
                    val topIds = if (searchKind == SearchKind.ALL) result.top.filterIsInstance<SodaSearchHit.Song>().map { it.value.id }.toSet() else emptySet()
                    section("歌曲", result.tracks.filterNot { it.id in topIds }.mapIndexed { i, track -> MusicRow.Song("search:track:${track.id}", track, i + 1) })
                }
                if (searchKind == SearchKind.ALL || searchKind == SearchKind.ALBUM) section("专辑", result.albums.map { MusicRow.SearchCard("search:album:${it.id}", MusicCard.Album(it)) })
                if (searchKind == SearchKind.ALL || searchKind == SearchKind.PLAYLIST) section("歌单", result.playlists.map { MusicRow.SearchCard("search:playlist:${it.id}", MusicCard.Playlist(it)) })
            }.ifEmpty { listOf(MusicRow.Empty("暂无内容")) }
            screen = Screen("搜索结果", searchKeyword, rows)
            adapter.submitList(rows) {
                if (restore && rows.any { it is MusicRow.Song || it is MusicRow.SearchCard }) {
                    grid.setSelectedPosition((tabPositions[Tab.SEARCH] ?: 0).coerceIn(0, rows.lastIndex))
                    grid.requestFocus()
                } else {
                    grid.setSelectedPosition(0)
                    grid.scrollToPosition(0)
                }
            }
        }
        fun selectKind(index: Int) {
            val kind = SearchKind.entries.getOrNull(index) ?: return
            if (kind == searchKind) return
            searchKind = kind; tabAdapter.select(index); displayResults()
        }
        tabAdapter = ChartTabsAdapter(
            onSelect = { index -> pendingSearchTab?.let(main::removeCallbacks); pendingSearchTab = null; selectKind(index) },
            onFocus = { view, index, focused ->
                pendingSearchTab?.let(main::removeCallbacks); pendingSearchTab = null
                if (focused && index != searchKind.ordinal) {
                    val task = Runnable { if (!destroyed && activeTab == Tab.SEARCH && !inSubpage && currentGrid === grid && view.hasFocus()) selectKind(index) }
                    pendingSearchTab = task; main.postDelayed(task, 200)
                }
            },
            focusUpId = input.id,
            focusDownId = grid.id,
        )
        tabAdapter.setCharts(SearchKind.entries.map { Chart(it.name, it.title, "") }, searchKind.ordinal)
        tabGrid.adapter = tabAdapter
        searchTabs = tabGrid
        tabGrid.setSelectedPosition(searchKind.ordinal)
        if (searchResults != null) displayResults(restore = focusResults)
        else {
            adapter.submitList(listOf(MusicRow.Empty("暂无内容")))
            if (focusResults) input.requestFocus()
        }
        submitSearch = submit@{
            val keyword = input.text.toString().trim(); if (keyword.isEmpty()) return@submit
            searchKeyword = keyword; searchResults = null
            searchKind = SearchKind.ALL; tabAdapter.select(searchKind.ordinal); tabGrid.setSelectedPosition(searchKind.ordinal)
            (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(input.windowToken, 0)
            button.requestFocus()
            val token = ++generation
            adapter.submitList(listOf(MusicRow.Loading()))
            workers.execute {
                val result = runCatching { repo.search(keyword) }
                main.post {
                    if (destroyed || token != generation || activeTab != Tab.SEARCH || currentGrid !== grid) return@post
                    result.onSuccess { searchResults = it; displayResults() }
                        .onFailure { adapter.submitList(listOf(MusicRow.Message("error", it.message ?: "搜索暂时不可用，请稍后重试", true))) }
                }
            }
        }
        button.setOnClickListener { submitSearch() }
        input.setOnEditorActionListener { _, action, _ -> if (action == EditorInfo.IME_ACTION_SEARCH) { submitSearch(); true } else false }
    }

    private fun play(song: Track, fromQueue: Boolean = false) {
        if (!inPlayer && !fromQueue) {
            queue = (currentGrid?.adapter as? MusicRowsAdapter)?.currentList?.filterIsInstance<MusicRow.Song>()?.map { it.track }.orEmpty()
            if (queue.none { it.id == song.id }) queue = listOf(song)
        }
        main.removeCallbacks(expireSeek)
        seekPendingMs = null; seekPreviewMs = null
        cancelSeekPreview()
        currentSong = song; note = ""; lyrics = emptyList(); lyricOffsetMs = null; prepared = false; playbackLoading = true; lyricsLoading = true
        refreshFavorite(song)
        val token = ++playbackGeneration
        playbackStartJob?.cancel(); playbackStartJob = null
        closePlayer()
        if (queueOverlay.visibility == View.VISIBLE) refreshQueue()
        footerTitle.text = song.title; footerArtist.text = song.artistName
        nowPlaying.contentDescription = "${song.title}，${song.artistName}"
        Glide.with(footerCover).clear(footerCover); footerCover.setImageDrawable(null)
        if (song.cover.isNotBlank()) Glide.with(footerCover).load(song.cover).centerCrop().into(footerCover)
        playerDetails.setSong(song)
        if (!fromQueue && !inPlayer) showPlayer() else updatePlayer()
        playbackStartJob = playbackScope.launch { startStream(song, token) }
    }

    private suspend fun startStream(song: Track, token: Int) {
        val attempted = mutableSetOf<String>()
        var previousStream: Stream? = null
        var position = 0L
        var playWhenReady = true
        for ((sourceIndex, origin) in repo.streamBases.withIndex()) {
            val stream = try {
                runInterruptible(Dispatchers.IO) { repo.stream(song, origin) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("MusicPlayback", "Playback info source=$sourceIndex failed: ${error.javaClass.simpleName}")
                continue
            }
            if (destroyed || token != playbackGeneration) return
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
                prepared = false
                playbackLoading = true
                updatePlayer()
                val ended = try {
                    tryPlayback(url, sourceIndex, urlIndex, position, playWhenReady) { state ->
                        if (state.phase == PlaybackPhase.PLAYING || state.phase == PlaybackPhase.PAUSED) {
                            position = state.positionMs
                            playWhenReady = state.phase == PlaybackPhase.PLAYING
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
                        if (!destroyed && token == playbackGeneration) {
                            val index = queue.indexOfFirst { it.id == song.id }
                            val next = if (index >= 0) queue[(index + 1) % queue.size] else song
                            play(next, fromQueue = true)
                        }
                    }
                    return
                }
            }
        }
        lyricsLoading = false
        prepared = false
        playbackLoading = false
        note = if (attempted.isEmpty()) "暂时无法获取可播放的音频" else "播放失败，请稍后重试"
        updatePlayer()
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
        playerDetails.setLyrics(lyrics.map { it.text })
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
        playWhenReady: Boolean,
        onState: (PlaybackSnapshot) -> Unit,
    ): Boolean {
        val resolved = withTimeoutOrNull(6_000L) { NetworkRedirectResolver.resolve(url) }
        if (resolved !is NetworkRedirectResult.Resolved) {
            val failure = resolved as? NetworkRedirectResult.Failed
            Log.w("MusicPlayback", "Media source=$sourceIndex candidate=$urlIndex unavailable: ${failure?.reason ?: "timeout"}, status=${failure?.httpStatus}")
            return false
        }
        val created = AndroidPlayer.create(this, videoEnabled = false)
        player = created
        fun update(state: PlaybackSnapshot) {
            prepared = state.phase in setOf(PlaybackPhase.PLAYING, PlaybackPhase.PAUSED, PlaybackPhase.BUFFERING)
            playbackLoading = state.phase in setOf(PlaybackPhase.IDLE, PlaybackPhase.PREPARING, PlaybackPhase.BUFFERING)
            onState(state)
            updatePlayer()
        }
        try {
            val options = PlaybackOptions(startPositionMs = position, playWhenReady = playWhenReady)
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

    private fun updatePlayer() {
        val state = player?.state?.value
        val hasSong = currentSong != null
        if (::footerPlay.isInitialized) {
            footerPrevious.isFocusable = hasSong; footerPlay.isFocusable = hasSong; footerNext.isFocusable = hasSong
            nowPlaying.isFocusable = hasSong
        }
        val playing = state?.phase == PlaybackPhase.PLAYING
        if (queueOverlay.visibility == View.VISIBLE) queueAdapter.setPlaying(playing)
        updateSongListPlayback(playing)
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
        if (inPlayer) {
            val index = lyricOffsetMs?.let { offset -> lyrics.indexOfLast { it.atMs <= actualPos + offset } } ?: -1
            playerDetails.update(note, lyricsLoading, index)
        }
    }

    private fun updateFavorite() {
        if (!::footerFavorite.isInitialized) return
        val hasSong = currentSong != null
        footerFavorite.visibility = if (hasSong) View.VISIBLE else View.GONE
        footerFavorite.isFocusable = hasSong
        footerFavorite.setImageResource(if (favoriteState == true) R.drawable.ic_player_heart_filled else R.drawable.ic_player_heart_outline)
        footerFavorite.imageTintList = ColorStateList.valueOf(
            when {
                favoriteState == true -> Color.rgb(242, 85, 99)
                footerFavorite.isFocused -> TEXT
                else -> MUTED
            },
        )
        footerFavorite.imageAlpha = if (favoriteBusy) 128 else 255
        footerFavorite.contentDescription = when {
            favoriteBusy -> "正在获取喜欢状态"
            !account.hasSession -> "登录后喜欢歌曲"
            favoriteState == true -> "已喜欢，点击取消喜欢"
            favoriteState == false -> "喜欢这首歌"
            else -> "喜欢状态未知"
        }
    }

    private fun favoritePlaylist(lists: List<AccountPlaylist>): AccountPlaylist? =
        lists.firstOrNull { it.type == 1 } ?: lists.singleOrNull { it.title in setOf("我喜欢的音乐", "喜欢的音乐") }

    private fun readFavorite(trackId: String): Boolean? {
        val profile = account.profile()
        val liked = favoritePlaylist(account.playlists(profile)) ?: return null
        val tracks = repo.playlist(SodaPlaylist(liked.id, liked.title, liked.count, liked.cover), account.cookieForRequest())
        if (tracks.any { it.id == trackId }) return true
        return if (liked.count <= tracks.size && tracks.size < 500) false else null
    }

    private fun refreshFavorite(song: Track) {
        val token = ++favoriteGeneration
        favoriteState = null
        favoriteBusy = account.hasSession
        updateFavorite()
        if (!account.hasSession) return
        accountWorker.execute {
            val state = runCatching { readFavorite(song.id) }.getOrNull()
            main.post {
                if (destroyed || token != favoriteGeneration || currentSong?.id != song.id) return@post
                favoriteState = state; favoriteBusy = false; updateFavorite()
            }
        }
    }

    private fun toggleFavorite() {
        val song = currentSong ?: return
        if (!account.hasSession) { Toast.makeText(this, "请先登录汽水音乐", Toast.LENGTH_SHORT).show(); return }
        if (favoriteBusy) return
        val old = favoriteState
        if (old == null) { Toast.makeText(this, "喜欢状态暂时无法获取", Toast.LENGTH_SHORT).show(); refreshFavorite(song); return }
        val token = ++favoriteGeneration
        favoriteBusy = true; updateFavorite()
        accountWorker.execute {
            val result = runCatching { account.setFavorite(song.id, !old); readFavorite(song.id) }
            main.post {
                if (destroyed || token != favoriteGeneration || currentSong?.id != song.id) return@post
                favoriteBusy = false
                val state = result.getOrNull()
                Log.w("SodaFavorite", "write_completed=${result.isSuccess} readback_matches=${state == !old}")
                if (state == !old) {
                    favoriteState = state
                    Toast.makeText(this, if (state == true) "已添加到喜欢" else "已取消喜欢", Toast.LENGTH_SHORT).show()
                } else {
                    favoriteState = state ?: old
                    Toast.makeText(this, "操作未完成，请稍后重试", Toast.LENGTH_SHORT).show()
                }
                updateFavorite()
            }
        }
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
        val progressThumb = ProgressThumb(context)
        thumb = progressThumb
        contentDescription = "播放进度，左右键快退或快进十秒"
        val thumbInset = (progressThumb.intrinsicWidth + 1) / 2
        setPadding(thumbInset, 0, thumbInset, 0)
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
        if (inPlayer || currentSong == null) return
        playerFocusOrigin = currentFocus?.let { WeakReference(it) }
        cancelPendingTab()
        cancelSeekPreview()
        dismissDetailsGuide()
        dismissBackHint()
        inPlayer = true
        updateSidebarFocus()
        updatePlayer()
        nowPlaying.requestFocus()
        contentHost.visibility = View.INVISIBLE
        playerDetails.visibility = View.VISIBLE
    }

    private fun step(delta: Int) {
        val index = queue.indexOfFirst { it.id == currentSong?.id }
        val next = index + delta
        if (index >= 0 && next in queue.indices) play(queue[next], fromQueue = true)
    }

    private fun leavePlayer() {
        inPlayer = false
        playerDetails.visibility = View.GONE
        contentHost.visibility = View.VISIBLE
        updateSidebarFocus()
        val origin = playerFocusOrigin?.get()
        playerFocusOrigin = null
        if (!restoreFocus(origin) && !focusContent()) {
            if (inSubpage) focusStage() else tabs[activeTab]?.requestFocus()
        }
    }

    override fun onDestroy() {
        AppUpdater.dispose(this)
        destroyed = true; ++generation; ++playbackGeneration; prepared = false
        playbackStartJob?.cancel(); closePlayer(); playbackScope.cancel()
        workers.shutdownNow(); accountWorker.shutdownNow(); main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        if (queueOverlay.visibility == View.VISIBLE) queueAdapter.setPlaying(player?.state?.value?.phase == PlaybackPhase.PLAYING)
        updateSongListPlayback()
        AppUpdater.checkAndPrompt(this, lifecycleScope, UPDATE_REPOSITORY, interactive = false)
        if (accountResumePending && !destroyed && activeTab == Tab.FAVORITES && !inPlayer && !inSubpage) {
            accountResumePending = false
            accountPage(activeTab, accountResumeFocus)
        } else accountResumePending = false
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            focusedSidebarTab()?.let(::scheduleSidebarTab)
        } else {
            sidebarVerticalDownTime = null
            sidebarRightDownTime = null
            cancelPendingTab()
        }
    }

    override fun onStop() {
        AppUpdater.cancelCheck(this)
        queueAdapter.setPlaying(false)
        updateSongListPlayback(playing = false)
        if (::contentHost.isInitialized && activeTab == Tab.FAVORITES && !inPlayer && !inSubpage) {
            accountResumeFocus = contentHost.hasFocus()
            accountResumePending = true
            accountEpoch++
            qrTask?.let(main::removeCallbacks); qrTask = null
        }
        cancelSeekPreview()
        dismissBackHint()
        dismissDetailsGuide()
        super.onStop()
    }
}
