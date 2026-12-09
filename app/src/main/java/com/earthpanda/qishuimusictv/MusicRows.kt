package com.earthpanda.qishuimusictv

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.leanback.widget.HorizontalGridView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide

internal val TEXT = Color.rgb(245, 245, 245)
internal val MUTED = Color.rgb(150, 150, 150)
internal val ACCENT = Color.rgb(158, 207, 242)
internal val SURFACE = Color.rgb(27, 29, 32)
internal fun Context.shape(color: Int, stroke: Int? = null) = GradientDrawable().apply {
    setColor(color); cornerRadius = pt(10).toFloat(); if (stroke != null) setStroke(pt(2), stroke)
}
internal fun Context.label(value: String, size: Int, color: Int = TEXT, bold: Boolean = false) = TextView(this).apply {
    text = value; setTextPtSize(size.toFloat()); setTextColor(color); includeFontPadding = false
    if (bold) setTypeface(typeface, Typeface.BOLD)
}
internal fun View.tvFocus(nav: Boolean = false, scale: Float = 1.05f, selected: () -> Boolean = { false }) {
    isFocusable = true
    fun update(focused: Boolean) {
        background = context.shape(when {
            focused -> Color.rgb(52, 66, 77)
            selected() -> Color.rgb(38, 47, 54)
            nav -> Color.TRANSPARENT
            else -> SURFACE
        }, if (focused) ACCENT else null)
        animate().scaleX(if (focused && !nav) scale else 1f).scaleY(if (focused && !nav) scale else 1f).setDuration(120).start()
    }
    setOnFocusChangeListener { _, hasFocus -> update(hasFocus) }
    update(hasFocus())
}

internal fun View.marqueeOnFocus(title: TextView) {
    title.setSingleLine(true)
    title.marqueeRepeatLimit = -1
    fun update(focused: Boolean) {
        title.isSelected = focused
        title.ellipsize = if (focused) TextUtils.TruncateAt.MARQUEE else TextUtils.TruncateAt.END
    }
    val previous = onFocusChangeListener
    setOnFocusChangeListener { view, focused ->
        previous?.onFocusChange(view, focused)
        update(focused)
    }
    addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) = update(view.hasFocus())
        override fun onViewDetachedFromWindow(view: View) = update(false)
    })
    update(hasFocus())
}

internal sealed class MusicCard {
    abstract val key: String
    abstract val title: String
    abstract val subtitle: String
    abstract val image: String
    data class Start(override val title: String = "开始收听") : MusicCard() {
        override val key = "start"; override val subtitle = "播放汽水推荐"; override val image = ""
    }
    data class Mood(val mode: Mode) : MusicCard() {
        override val key = "mood:${mode.id}"; override val title = mode.title
        override val subtitle = "听歌模式"; override val image = mode.image
    }
    data class Ranking(val chart: Chart) : MusicCard() {
        override val key = "chart:${chart.id}"; override val title = chart.title
        override val subtitle = chart.subtitle; override val image = chart.cover
    }
    data class Playlist(val playlist: SodaPlaylist) : MusicCard() {
        override val key = "playlist:${playlist.id}"; override val title = playlist.title
        override val subtitle = listOfNotNull(playlist.count.takeIf { it > 0 }?.let { "$it 首" }, playlist.creator.takeIf(String::isNotBlank)).joinToString(" · ").ifBlank { "汽水歌单" }
        override val image = playlist.cover
    }
    data class Singer(val artist: Artist) : MusicCard() {
        override val key = "artist:${artist.id}"; override val title = artist.name
        override val subtitle = if (artist.count > 0) "${artist.count} 首歌曲" else "查看歌曲"; override val image = artist.image
    }
    data class Album(val album: SodaAlbum) : MusicCard() {
        override val key = "album:${album.id}"; override val title = album.title
        override val subtitle = listOfNotNull(album.artist.takeIf(String::isNotBlank), album.count.takeIf { it > 0 }?.let { "$it 首" }).joinToString(" · ").ifBlank { "专辑" }
        override val image = album.cover
    }
}

internal sealed class MusicRow {
    abstract val key: String
    data class Shelf(override val key: String, val title: String, val cards: List<MusicCard>, val compact: Boolean = false, val topSpacingPt: Int = 0, val singerGrid: Boolean = false) : MusicRow()
    data class Song(override val key: String, val track: Track, val number: Int) : MusicRow()
    data class SearchCard(override val key: String, val card: MusicCard) : MusicRow()
    data class Message(override val key: String, val message: String, val retry: Boolean = false) : MusicRow()
    data class Empty(val message: String) : MusicRow() { override val key = "empty" }
    data class Loading(override val key: String = "loading") : MusicRow()
}

internal class MusicRowsAdapter(
    private val onCard: (MusicCard) -> Unit,
    private val onTrack: (Track) -> Unit,
    private val onRetry: () -> Unit,
) : ListAdapter<MusicRow, RecyclerView.ViewHolder>(object : DiffUtil.ItemCallback<MusicRow>() {
    override fun areItemsTheSame(a: MusicRow, b: MusicRow) = a.key == b.key
    override fun areContentsTheSame(a: MusicRow, b: MusicRow) = a == b
}) {
    private object PlaybackChanged
    private class ShelfHolder(v: View, val title: TextView, val grid: HorizontalGridView) : RecyclerView.ViewHolder(v)
    private var pendingShelfSelection: Pair<String, Int>? = null
    private var currentTrackId: String? = null
    private var playing = false
    private class SongHolder(
        view: View,
        val target: View,
        val index: TextView,
        val cover: ImageView,
        val name: TextView,
        val artist: TextView,
        val bars: PlayingBarsView,
    ) : RecyclerView.ViewHolder(view)
    private class SearchCardHolder(v: View, val target: View, val cover: ImageView, val name: TextView, val subtitle: TextView) : RecyclerView.ViewHolder(v)
    private class MessageHolder(val label: TextView) : RecyclerView.ViewHolder(label)
    private class EmptyHolder(val label: TextView, val parent: ViewGroup) : RecyclerView.ViewHolder(label)
    private class LoadingHolder(v: View) : RecyclerView.ViewHolder(v)

    fun setPlayback(trackId: String?, playing: Boolean) {
        val previousId = currentTrackId
        if (previousId == trackId && this.playing == playing) return
        currentTrackId = trackId
        this.playing = playing
        currentList.forEachIndexed { position, row ->
            if (row is MusicRow.Song && (row.track.id == previousId || row.track.id == trackId)) {
                notifyItemChanged(position, PlaybackChanged)
            }
        }
    }

    fun onViewportChanged(list: RecyclerView) {
        if (!playing || currentTrackId == null) return
        for (index in 0 until list.childCount) {
            val holder = list.getChildViewHolder(list.getChildAt(index))
            if (holder is SongHolder) holder.bars.onViewportChanged()
        }
    }

    fun prepareShelfSelection(vertical: RecyclerView, position: Int, column: Int) {
        val row = currentList.getOrNull(position) as? MusicRow.Shelf ?: return
        pendingShelfSelection = row.key to column
        val holder = vertical.findViewHolderForAdapterPosition(position) as? ShelfHolder ?: return
        selectShelfColumn(holder, row, column)
        pendingShelfSelection = null
    }

    private fun selectShelfColumn(holder: ShelfHolder, row: MusicRow.Shelf, column: Int) {
        val grid = holder.grid
        val cards = grid.adapter as MusicCardsAdapter
        if (cards.currentList != row.cards) {
            grid.adapter = MusicCardsAdapter(onCard, row.compact, if (row.singerGrid) 6 else 4, row.singerGrid).apply {
                submitList(row.cards)
            }
        } else {
            cards.submitList(row.cards)
        }
        grid.setSelectedPosition(column.coerceIn(0, row.cards.lastIndex))
    }
    override fun getItemViewType(position: Int) = when (val item = getItem(position)) {
        is MusicRow.Shelf -> if (item.singerGrid) 5 else if (item.compact) 3 else 0
        is MusicRow.Song -> 1
        is MusicRow.SearchCard -> 6
        is MusicRow.Message -> 2
        is MusicRow.Empty -> 7
        is MusicRow.Loading -> 4
    }
    override fun onCreateViewHolder(parent: ViewGroup, type: Int): RecyclerView.ViewHolder {
        val c = parent.context
        if (type == 0 || type == 3 || type == 5) {
            val compact = type == 3
            val singerGrid = type == 5
            val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false }
            val title = c.label("", 18, bold = true)
            val grid = HorizontalGridView(c).apply {
                setNumRows(1); itemAnimator = null; clipChildren = false; clipToPadding = false
                setPadding(c.pt(8), 0, c.pt(8), 0)
                setWindowAlignment(HorizontalGridView.WINDOW_ALIGN_BOTH_EDGE)
                setHorizontalSpacing(c.pt(12)); setItemViewCacheSize(6); adapter = MusicCardsAdapter(onCard, compact, if (singerGrid) 6 else 4, singerGrid)
            }
            box.addView(title, LinearLayout.LayoutParams(-1, c.pt(if (compact) 0 else 34)))
            box.addView(grid, LinearLayout.LayoutParams(-1, c.pt(if (compact) 48 else if (singerGrid) 192 else 218)))
            box.layoutParams = RecyclerView.LayoutParams(-1, c.pt(if (compact) 51 else 258))
            return ShelfHolder(box, title, grid)
        }
        if (type == 1 || type == 6) {
            val line = LinearLayout(c).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(c.pt(12), c.pt(5), c.pt(14), c.pt(5)); tvFocus(scale = 1.01f)
            }
            val wrapper = FrameLayout(c).apply {
                clipChildren = false; clipToPadding = false
                setPadding(c.pt(10), c.pt(4), c.pt(10), c.pt(4))
                layoutParams = RecyclerView.LayoutParams(-1, c.pt(72))
                addView(line, FrameLayout.LayoutParams(-1, -1))
            }
            val index = c.label("", 15, MUTED).apply { gravity = Gravity.CENTER }
            val cover = ImageView(c).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = c.shape(Color.DKGRAY); clipToOutline = true }
            val info = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(c.pt(14), 0, 0, 0) }
            val name = c.label("", 16, bold = true).apply { maxLines = 1 }
            line.marqueeOnFocus(name)
            val artist = c.label("", 13, MUTED).apply { maxLines = 1 }
            info.addView(name); info.addView(artist, LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.pt(4) })
            if (type == 1) line.addView(index, LinearLayout.LayoutParams(c.pt(35), -1))
            line.addView(cover, LinearLayout.LayoutParams(c.pt(48), c.pt(48)))
            line.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
            if (type == 1) {
                val bars = PlayingBarsView(c)
                line.addView(bars, LinearLayout.LayoutParams(c.pt(18), c.pt(16)).apply {
                    marginStart = c.pt(12)
                })
                return SongHolder(wrapper, line, index, cover, name, artist, bars)
            }
            return SearchCardHolder(wrapper, line, cover, name, artist)
        }
        if (type == 4) return LoadingHolder(LoadingView(c).apply {
            layoutParams = RecyclerView.LayoutParams(-1, (parent.height - parent.paddingTop - parent.paddingBottom).coerceAtLeast(c.pt(160)))
        })
        if (type == 7) return EmptyHolder(c.label("", 16, MUTED).apply {
            gravity = Gravity.CENTER
            layoutParams = RecyclerView.LayoutParams(-1, (parent.height - parent.paddingTop - parent.paddingBottom).coerceAtLeast(c.pt(160)))
        }, parent)
        return MessageHolder(c.label("", 16, MUTED).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(c.pt(12), 0, 0, 0); layoutParams = RecyclerView.LayoutParams(-1, c.pt(60))
        })
    }
    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = getItem(position)) {
            is MusicRow.Shelf -> (holder as ShelfHolder).apply {
                title.text = row.title
                val heading = if (row.title.isNotBlank()) title.context.pt(46) else 0
                title.layoutParams = (title.layoutParams as LinearLayout.LayoutParams).apply { height = heading }
                itemView.setPadding(0, title.context.pt(row.topSpacingPt + 6), 0, title.context.pt(6))
                itemView.layoutParams = (itemView.layoutParams as RecyclerView.LayoutParams).apply {
                    height = title.context.pt((if (row.compact) 63 else if (row.singerGrid) 210 else 236) + row.topSpacingPt) + heading
                }
                val pending = pendingShelfSelection?.takeIf { it.first == row.key && row.cards.isNotEmpty() }
                if (pending != null) {
                    selectShelfColumn(this, row, pending.second)
                    pendingShelfSelection = null
                } else {
                    (grid.adapter as MusicCardsAdapter).submitList(row.cards)
                }
            }
            is MusicRow.Song -> (holder as SongHolder).apply {
                index.text = row.number.toString().padStart(2, '0'); name.text = row.track.title
                artist.text = row.track.artistName + if (row.track.vip) "  ·  VIP" else ""
                Glide.with(cover).clear(cover); cover.setImageDrawable(null)
                if (row.track.cover.isNotBlank()) Glide.with(cover).load(row.track.cover).centerCrop().into(cover)
                target.setOnClickListener { onTrack(row.track) }
                bindPlayback(this, row.track.id)
            }
            is MusicRow.SearchCard -> (holder as SearchCardHolder).apply {
                name.text = row.card.title; subtitle.text = row.card.subtitle
                cover.background = if (row.card is MusicCard.Singer) GradientDrawable().apply {
                    shape = GradientDrawable.OVAL; setColor(Color.DKGRAY)
                } else cover.context.shape(Color.DKGRAY)
                Glide.with(cover).clear(cover); cover.setImageDrawable(null)
                if (row.card.image.isNotBlank()) Glide.with(cover).load(row.card.image).centerCrop().into(cover)
                target.setOnClickListener { onCard(row.card) }
            }
            is MusicRow.Message -> (holder as MessageHolder).apply {
                label.text = if (row.retry) "${row.message}   ·   点击重试" else row.message
                label.isFocusable = row.retry; label.setOnClickListener(if (row.retry) View.OnClickListener { onRetry() } else null)
            }
            is MusicRow.Empty -> (holder as EmptyHolder).apply {
                label.text = row.message
                label.post {
                    if (label.parent === parent) {
                        val height = (parent.height - parent.paddingTop - parent.paddingBottom).coerceAtLeast(label.context.pt(160))
                        if (label.layoutParams.height != height) label.layoutParams = label.layoutParams.apply { this.height = height }
                    }
                }
            }
            is MusicRow.Loading -> Unit
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (holder is SongHolder && payloads.isNotEmpty() && payloads.all { it === PlaybackChanged }) {
            bindPlayback(holder, (getItem(position) as MusicRow.Song).track.id)
        } else {
            onBindViewHolder(holder, position)
        }
    }

    private fun bindPlayback(holder: SongHolder, trackId: String) {
        val current = currentTrackId == trackId
        holder.name.setTextColor(if (current) ACCENT else TEXT)
        holder.bars.setPlaybackState(current, playing)
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        if (holder is SongHolder) {
            holder.bars.setPlaybackState(false, false)
            Glide.with(holder.cover).clear(holder.cover)
        }
        if (holder is SearchCardHolder) Glide.with(holder.cover).clear(holder.cover)
        super.onViewRecycled(holder)
    }
}

internal class MusicCardsAdapter(private val click: (MusicCard) -> Unit, private val compact: Boolean, private val columns: Int, private val singerGrid: Boolean) : ListAdapter<MusicCard, MusicCardsAdapter.Holder>(object : DiffUtil.ItemCallback<MusicCard>() {
    override fun areItemsTheSame(a: MusicCard, b: MusicCard) = a.key == b.key
    override fun areContentsTheSame(a: MusicCard, b: MusicCard) = a == b
}) {
    class Holder(val card: LinearLayout, val image: ImageView, val title: TextView, val subtitle: TextView) : RecyclerView.ViewHolder(card)
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val c = parent.context
        val fallbackWidth = c.resources.displayMetrics.widthPixels - c.pt(182 + 74)
        val available = if (parent.measuredWidth > 0) parent.measuredWidth else fallbackWidth
        val cardWidth = ((available - parent.paddingLeft - parent.paddingRight - c.pt(12 * (columns - 1))) / columns).coerceAtLeast(c.pt(105))
        val card = LinearLayout(c).apply {
            orientation = if (compact) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            gravity = if (compact) Gravity.CENTER_VERTICAL else Gravity.CENTER_HORIZONTAL
            setPadding(c.pt(12), c.pt(if (compact) 4 else 10), c.pt(12), c.pt(if (compact) 4 else 10)); tvFocus()
            layoutParams = RecyclerView.LayoutParams(cardWidth, c.pt(if (compact) 43 else if (singerGrid) 182 else 208))
        }
        val icon = ImageView(c).apply {
            scaleType = if (compact) ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.CENTER_CROP
            background = if (compact) null else c.shape(Color.rgb(44, 44, 44))
            clipToOutline = !compact
        }
        val title = c.label("", 16, bold = true).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            if (singerGrid) gravity = Gravity.CENTER
        }
        card.marqueeOnFocus(title)
        val sub = c.label("", 12, MUTED).apply { maxLines = 1; if (!compact) gravity = Gravity.CENTER_HORIZONTAL }
        card.addView(icon, LinearLayout.LayoutParams(c.pt(if (compact) 28 else 126), c.pt(if (compact) 28 else 126)))
        card.addView(title, LinearLayout.LayoutParams(-1, -2).apply { if (compact) marginStart = c.pt(10) else topMargin = c.pt(9) })
        if (!compact && !singerGrid) card.addView(sub, LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.pt(4) })
        return Holder(card, icon, title, sub)
    }
    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = getItem(position)
        holder.title.text = item.title; holder.subtitle.text = item.subtitle
        Glide.with(holder.image).clear(holder.image); holder.image.setImageDrawable(null)
        if (compact && item is MusicCard.Mood) {
            val key = item.mode.iconKey.takeIf { it.matches(Regex("scene_mode_[a-z0-9_]+")) }.orEmpty()
            val resource = holder.image.context.resources.getIdentifier(key, "drawable", holder.image.context.packageName)
            holder.image.setImageResource(if (resource != 0) resource else R.drawable.ic_scene_default)
        } else if (item.image.isNotBlank()) Glide.with(holder.image).load(item.image).centerCrop().into(holder.image)
        holder.card.setOnClickListener { click(item) }
    }
    override fun onViewRecycled(holder: Holder) { Glide.with(holder.image).clear(holder.image); super.onViewRecycled(holder) }
}

/** Horizontal tabs keep the focused item visible as more charts are added. */
internal class ChartTabsAdapter(
    private val onSelect: (Int) -> Unit,
    private val onFocus: (View, Int, Boolean) -> Unit,
    private val focusUpId: Int = View.NO_ID,
    private val focusDownId: Int = View.NO_ID,
) : RecyclerView.Adapter<ChartTabsAdapter.Holder>() {
    private var charts: List<Chart> = emptyList()
    private var selected = 0
    class Holder(val tab: TextView) : RecyclerView.ViewHolder(tab)

    fun setCharts(items: List<Chart>, selectedIndex: Int) {
        charts = items
        selected = selectedIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0))
        notifyDataSetChanged()
    }

    fun select(index: Int) {
        if (index !in charts.indices || index == selected) return
        val previous = selected
        selected = index
        notifyItemChanged(previous)
        notifyItemChanged(index)
    }

    override fun getItemCount() = charts.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val c = parent.context
        val tab = c.label("", 16, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(c.pt(22), 0, c.pt(22), 0)
            layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, c.pt(44))
        }
        return Holder(tab)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.tab.text = charts[position].title
        holder.tab.nextFocusUpId = focusUpId
        holder.tab.nextFocusDownId = focusDownId
        holder.tab.tvFocus(nav = true) { holder.bindingAdapterPosition == selected }
        val focusStyle = holder.tab.onFocusChangeListener
        holder.tab.setOnFocusChangeListener { view, focused ->
            focusStyle?.onFocusChange(view, focused)
            val index = holder.bindingAdapterPosition
            holder.tab.setTextColor(if (focused || index == selected) ACCENT else MUTED)
            if (index != RecyclerView.NO_POSITION) onFocus(view, index, focused)
        }
        holder.tab.setTextColor(if (holder.tab.hasFocus() || position == selected) ACCENT else MUTED)
        holder.tab.setOnClickListener {
            val index = holder.bindingAdapterPosition
            if (index != RecyclerView.NO_POSITION) onSelect(index)
        }
    }
}
