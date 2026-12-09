package com.earthpanda.qishuimusictv

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import kotlin.math.cos

internal class PlaybackQueueAdapter(private val play: (Track) -> Unit) : RecyclerView.Adapter<PlaybackQueueAdapter.SongHolder>() {
    private object PlaybackChanged
    private var tracks: List<Track> = emptyList()
    private var playing = false
    var currentPosition = RecyclerView.NO_POSITION
        private set

    fun update(queue: List<Track>, currentId: String?) {
        val previousPosition = currentPosition
        currentPosition = queue.indexOfFirst { it.id == currentId }
        if (tracks !== queue) {
            tracks = queue
            notifyDataSetChanged()
        } else if (currentPosition != previousPosition) {
            notifyPlaybackChanged(previousPosition)
            notifyPlaybackChanged(currentPosition)
        }
    }

    fun setPlaying(value: Boolean) {
        if (value == playing) return
        playing = value
        notifyPlaybackChanged(currentPosition)
    }

    private fun notifyPlaybackChanged(position: Int) {
        if (position in tracks.indices) notifyItemChanged(position, PlaybackChanged)
    }

    fun onViewportChanged(list: RecyclerView) {
        if (!playing || currentPosition == RecyclerView.NO_POSITION) return
        (list.findViewHolderForAdapterPosition(currentPosition) as? SongHolder)?.bars?.onViewportChanged()
    }

    class SongHolder(
        val row: LinearLayout,
        val cover: ImageView,
        val title: TextView,
        val artist: TextView,
        val time: TextView,
        val bars: PlayingBarsView,
    ) : RecyclerView.ViewHolder(row)

    override fun getItemCount() = tracks.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SongHolder {
        val c = parent.context
        val row = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(c.pt(8), c.pt(5), c.pt(8), c.pt(5))
            layoutParams = RecyclerView.LayoutParams(-1, c.pt(62))
        }
        val cover = ImageView(c).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = c.shape(Color.DKGRAY); clipToOutline = true }
        val labels = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(c.pt(10), 0, 0, 0) }
        val title = c.label("", 14, bold = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        val artist = c.label("", 12, MUTED).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        labels.addView(title, LinearLayout.LayoutParams(-1, -2))
        labels.addView(artist, LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.pt(4) })
        val time = c.label("", 12, MUTED).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        val bars = PlayingBarsView(c)
        row.addView(cover, LinearLayout.LayoutParams(c.pt(44), c.pt(44)))
        row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(bars, LinearLayout.LayoutParams(c.pt(18), c.pt(16)).apply { marginStart = c.pt(8) })
        row.addView(time, LinearLayout.LayoutParams(c.pt(42), -1))
        val holder = SongHolder(row, cover, title, artist, time, bars)
        row.tvFocus(nav = true) { holder.bindingAdapterPosition == currentPosition }
        row.isFocusableInTouchMode = true
        row.marqueeOnFocus(title)
        return holder
    }

    override fun onBindViewHolder(holder: SongHolder, position: Int) {
        val track = tracks[position]
        holder.title.text = track.title
        holder.artist.text = track.artistName
        val seconds = track.durationMs / 1000
        holder.time.text = if (seconds > 0) "%02d:%02d".format(seconds / 60, seconds % 60) else "--:--"
        Glide.with(holder.cover).clear(holder.cover)
        holder.cover.setImageDrawable(null)
        if (track.cover.isNotBlank()) Glide.with(holder.cover).load(track.cover).centerCrop().into(holder.cover)
        holder.row.setOnClickListener { play(track) }
        bindPlayback(holder, position)
    }

    override fun onBindViewHolder(holder: SongHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty() && payloads.all { it === PlaybackChanged }) {
            bindPlayback(holder, position)
        } else {
            onBindViewHolder(holder, position)
        }
    }

    private fun bindPlayback(holder: SongHolder, position: Int) {
        val current = position == currentPosition
        holder.title.setTextColor(if (current) ACCENT else TEXT)
        val row = holder.row
        row.background = when {
            row.isFocused -> row.context.shape(Color.rgb(52, 66, 77), ACCENT)
            current -> row.context.shape(Color.rgb(38, 47, 54))
            else -> null
        }
        holder.bars.setPlaybackState(current, playing)
    }

    override fun onViewRecycled(holder: SongHolder) {
        holder.bars.setPlaybackState(false, false)
        Glide.with(holder.cover).clear(holder.cover)
        super.onViewRecycled(holder)
    }
}

internal class PlayingBarsView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ACCENT }
    private val visibleBounds = Rect()
    private var playing = false
    private var visible = false
    private var frameScheduled = false
    private val nextFrame = Runnable {
        frameScheduled = false
        if (canAnimate()) invalidate()
    }

    init {
        visibility = INVISIBLE
    }

    fun setPlaybackState(current: Boolean, playing: Boolean) {
        this.playing = current && playing
        visibility = if (current) VISIBLE else INVISIBLE
        contentDescription = if (!current) null else if (playing) "正在播放" else "当前歌曲"
        if (!this.playing) stopFrames()
        invalidate()
    }

    fun onViewportChanged() {
        if (!frameScheduled && canAnimate()) invalidate()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        visible = isVisible
        if (isVisible) invalidate() else stopFrames()
    }

    override fun onDetachedFromWindow() {
        visible = false
        stopFrames()
        super.onDetachedFromWindow()
    }

    private fun canAnimate() = playing && visible && isAttachedToWindow && getLocalVisibleRect(visibleBounds)

    private fun stopFrames() {
        removeCallbacks(nextFrame)
        frameScheduled = false
    }

    override fun onDraw(canvas: Canvas) {
        val animate = canAnimate()
        val now = if (animate) SystemClock.uptimeMillis() else 0L
        val slot = width / 4f
        val barWidth = slot * 0.62f
        val radius = barWidth / 2f
        for (index in periods.indices) {
            val heightFraction = if (animate) {
                val phase = ((now + offsets[index]) % periods[index]) / periods[index].toDouble()
                (0.24 + 0.76 * (1.0 - cos(2 * Math.PI * phase)) / 2.0).toFloat()
            } else {
                restingHeights[index]
            }
            val left = index * slot + (slot - barWidth) / 2f
            canvas.drawRoundRect(left, height * (1f - heightFraction), left + barWidth, height.toFloat(), radius, radius, paint)
        }
        if (animate && !frameScheduled) {
            frameScheduled = true
            postDelayed(nextFrame, 40L)
        }
    }

    private companion object {
        val periods = intArrayOf(740, 580, 890, 670)
        val offsets = intArrayOf(0, 240, 510, 140)
        val restingHeights = floatArrayOf(0.38f, 0.76f, 0.55f, 0.33f)
    }
}
