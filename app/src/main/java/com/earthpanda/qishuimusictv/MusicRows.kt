package com.earthpanda.qishuimusictv

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.leanback.widget.HorizontalGridView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide

internal val TEXT = Color.rgb(247, 245, 240)
internal val MUTED = Color.rgb(165, 161, 154)
internal val ACCENT = Color.rgb(232, 199, 146)
internal val SURFACE = Color.rgb(28, 27, 25)
internal fun Context.dp(n: Int) = (n * resources.displayMetrics.density + .5f).toInt()
internal fun Context.shape(color: Int, stroke: Int? = null) = GradientDrawable().apply {
    setColor(color); cornerRadius = dp(10).toFloat(); if (stroke != null) setStroke(dp(2), stroke)
}
internal fun Context.label(value: String, size: Int, color: Int = TEXT, bold: Boolean = false) = TextView(this).apply {
    text = value; textSize = size.toFloat(); setTextColor(color); includeFontPadding = false
    if (bold) setTypeface(typeface, Typeface.BOLD)
}
internal fun View.tvFocus(nav: Boolean = false, selected: () -> Boolean = { false }) {
    isFocusable = true
    fun update(focused: Boolean) {
        background = context.shape(when {
            focused -> Color.rgb(68, 57, 43)
            selected() -> Color.rgb(43, 38, 32)
            nav -> Color.TRANSPARENT
            else -> SURFACE
        }, if (focused) ACCENT else null)
        animate().scaleX(if (focused && !nav) 1.025f else 1f).scaleY(if (focused && !nav) 1.025f else 1f).setDuration(100).start()
    }
    setOnFocusChangeListener { _, hasFocus -> update(hasFocus) }
    update(false)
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
        override val subtitle = if (playlist.count > 0) "${playlist.count} 首" else "汽水歌单"
        override val image = playlist.cover
    }
    data class Singer(val artist: Artist) : MusicCard() {
        override val key = "artist:${artist.id}"; override val title = artist.name
        override val subtitle = "查看歌曲"; override val image = artist.image
    }
}

internal sealed class MusicRow {
    abstract val key: String
    data class Shelf(override val key: String, val title: String, val cards: List<MusicCard>, val compact: Boolean = false) : MusicRow()
    data class Song(override val key: String, val track: Track, val number: Int) : MusicRow()
    data class Message(override val key: String, val message: String, val retry: Boolean = false) : MusicRow()
}

internal class MusicRowsAdapter(
    private val onCard: (MusicCard) -> Unit,
    private val onTrack: (Track) -> Unit,
    private val onRetry: () -> Unit,
) : ListAdapter<MusicRow, RecyclerView.ViewHolder>(object : DiffUtil.ItemCallback<MusicRow>() {
    override fun areItemsTheSame(a: MusicRow, b: MusicRow) = a.key == b.key
    override fun areContentsTheSame(a: MusicRow, b: MusicRow) = a == b
}) {
    private class ShelfHolder(v: View, val title: TextView, val grid: HorizontalGridView) : RecyclerView.ViewHolder(v)
    private class SongHolder(v: View, val index: TextView, val cover: ImageView, val name: TextView, val artist: TextView) : RecyclerView.ViewHolder(v)
    private class MessageHolder(val label: TextView) : RecyclerView.ViewHolder(label)
    override fun getItemViewType(position: Int) = when (val item = getItem(position)) { is MusicRow.Shelf -> if (item.compact) 3 else 0; is MusicRow.Song -> 1; is MusicRow.Message -> 2 }
    override fun onCreateViewHolder(parent: ViewGroup, type: Int): RecyclerView.ViewHolder {
        val c = parent.context
        if (type == 0 || type == 3) {
            val compact = type == 3
            val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false }
            val title = c.label("", 18, bold = true)
            val grid = HorizontalGridView(c).apply {
                setNumRows(1); itemAnimator = null; clipChildren = false; clipToPadding = false
                setHorizontalSpacing(c.dp(12)); setItemViewCacheSize(5); adapter = MusicCardsAdapter(onCard, compact)
            }
            box.addView(title, LinearLayout.LayoutParams(-1, c.dp(if (compact) 0 else 34)))
            box.addView(grid, LinearLayout.LayoutParams(-1, c.dp(if (compact) 48 else 218)))
            box.layoutParams = RecyclerView.LayoutParams(-1, c.dp(if (compact) 51 else 258))
            return ShelfHolder(box, title, grid)
        }
        if (type == 1) {
            val line = LinearLayout(c).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(c.dp(12), c.dp(5), c.dp(14), c.dp(5)); layoutParams = RecyclerView.LayoutParams(-1, c.dp(64)); tvFocus()
            }
            val index = c.label("", 15, MUTED).apply { gravity = Gravity.CENTER }
            val cover = ImageView(c).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = c.shape(Color.DKGRAY); clipToOutline = true }
            val info = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(c.dp(14), 0, 0, 0) }
            val name = c.label("", 16, bold = true).apply { maxLines = 1 }
            val artist = c.label("", 13, MUTED).apply { maxLines = 1 }
            info.addView(name); info.addView(artist, LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.dp(4) })
            line.addView(index, LinearLayout.LayoutParams(c.dp(35), -1))
            line.addView(cover, LinearLayout.LayoutParams(c.dp(48), c.dp(48)))
            line.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
            return SongHolder(line, index, cover, name, artist)
        }
        return MessageHolder(c.label("", 16, MUTED).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(c.dp(12), 0, 0, 0); layoutParams = RecyclerView.LayoutParams(-1, c.dp(60))
        })
    }
    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = getItem(position)) {
            is MusicRow.Shelf -> (holder as ShelfHolder).apply {
                title.text = row.title
                if (row.compact) {
                    val heading = if (row.title.isNotBlank()) title.context.dp(34) else 0
                    title.layoutParams = (title.layoutParams as LinearLayout.LayoutParams).apply { height = heading }
                    itemView.layoutParams = (itemView.layoutParams as RecyclerView.LayoutParams).apply { height = title.context.dp(51) + heading }
                }
                (grid.adapter as MusicCardsAdapter).submitList(row.cards)
            }
            is MusicRow.Song -> (holder as SongHolder).apply {
                index.text = row.number.toString().padStart(2, '0'); name.text = row.track.title
                artist.text = row.track.artistName + if (row.track.vip) "  ·  VIP" else ""
                Glide.with(cover).clear(cover); cover.setImageDrawable(null)
                if (row.track.cover.isNotBlank()) Glide.with(cover).load(row.track.cover).centerCrop().into(cover)
                itemView.setOnClickListener { onTrack(row.track) }
            }
            is MusicRow.Message -> (holder as MessageHolder).apply {
                label.text = if (row.retry) "${row.message}   ·   点击重试" else row.message
                label.isFocusable = row.retry; label.setOnClickListener(if (row.retry) View.OnClickListener { onRetry() } else null)
            }
        }
    }
    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        if (holder is SongHolder) Glide.with(holder.cover).clear(holder.cover)
        super.onViewRecycled(holder)
    }
}

internal class MusicCardsAdapter(private val click: (MusicCard) -> Unit, private val compact: Boolean) : ListAdapter<MusicCard, MusicCardsAdapter.Holder>(object : DiffUtil.ItemCallback<MusicCard>() {
    override fun areItemsTheSame(a: MusicCard, b: MusicCard) = a.key == b.key
    override fun areContentsTheSame(a: MusicCard, b: MusicCard) = a == b
}) {
    class Holder(val card: LinearLayout, val image: ImageView, val title: TextView, val subtitle: TextView) : RecyclerView.ViewHolder(card)
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val c = parent.context
        val fallbackWidth = c.resources.displayMetrics.widthPixels - c.dp(182 + 74)
        val available = if (parent.measuredWidth > 0) parent.measuredWidth else fallbackWidth
        val cardWidth = ((available - c.dp(36)) / 4).coerceAtLeast(c.dp(105))
        val card = LinearLayout(c).apply {
            orientation = if (compact) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            gravity = if (compact) Gravity.CENTER_VERTICAL else Gravity.CENTER_HORIZONTAL
            setPadding(c.dp(12), c.dp(if (compact) 4 else 10), c.dp(12), c.dp(if (compact) 4 else 10)); tvFocus()
            layoutParams = RecyclerView.LayoutParams(cardWidth, c.dp(if (compact) 43 else 208))
        }
        val icon = ImageView(c).apply {
            scaleType = if (compact) ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.CENTER_CROP
            background = if (compact) null else c.shape(Color.rgb(48, 43, 37))
            clipToOutline = !compact
        }
        val title = c.label("", 16, bold = true).apply { maxLines = 1 }
        val sub = c.label("", 12, MUTED).apply { maxLines = 1 }
        card.addView(icon, LinearLayout.LayoutParams(c.dp(if (compact) 28 else 126), c.dp(if (compact) 28 else 126)))
        card.addView(title, LinearLayout.LayoutParams(-1, -2).apply { if (compact) marginStart = c.dp(10) else topMargin = c.dp(9) })
        if (!compact) card.addView(sub, LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.dp(4) })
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
