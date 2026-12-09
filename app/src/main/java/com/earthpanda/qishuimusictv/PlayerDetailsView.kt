package com.earthpanda.qishuimusictv

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import com.bumptech.glide.Glide

internal class PlayerDetailsView(context: Context) : LinearLayout(context) {
    private val cover = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = context.shape(SURFACE)
        clipToOutline = true
    }
    private val coverTitle = context.label("", 22, bold = true).apply { gravity = Gravity.CENTER; maxLines = 2 }
    private val artist = context.label("", 15, MUTED).apply { gravity = Gravity.CENTER; maxLines = 1 }
    private val title = context.label("", 21, TEXT, true).apply { maxLines = 1 }
    private val status = context.label("", 14, MUTED)
    private val lyrics = LyricsView(context)
    private val loading = LoadingView(context, 32)

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        setPadding(context.pt(45), context.pt(30), context.pt(45), context.pt(30))

        val left = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(cover, LayoutParams(context.pt(250), context.pt(250)))
            addView(coverTitle, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.pt(20) })
            addView(artist, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.pt(8) })
        }
        addView(left, LayoutParams(0, WRAP_CONTENT, .9f))

        val lyricArea = FrameLayout(context).apply {
            addView(lyrics, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(loading, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        val right = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(context.pt(35), 0, 0, 0)
            addView(title, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(status, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = context.pt(8)
                bottomMargin = context.pt(18)
            })
            addView(lyricArea, LayoutParams(MATCH_PARENT, context.pt(474)))
        }
        addView(right, LayoutParams(0, WRAP_CONTENT, 1.1f))
    }

    fun setSong(song: Track) {
        title.text = song.title
        coverTitle.text = song.title
        artist.text = song.artistName
        status.text = song.artistName
        Glide.with(cover).clear(cover)
        cover.setImageDrawable(null)
        if (song.cover.isNotBlank()) Glide.with(cover).load(song.cover).centerCrop().into(cover)
        lyrics.setLines(emptyList())
    }

    fun setLyrics(lines: List<String>) = lyrics.setLines(lines)

    fun update(note: String, lyricsLoading: Boolean, activeLine: Int) {
        val message = if (note.isBlank()) artist.text else "${artist.text} · $note"
        if (status.text != message) status.text = message
        loading.visibility = if (lyricsLoading) View.VISIBLE else View.GONE
        lyrics.visibility = if (lyricsLoading) View.INVISIBLE else View.VISIBLE
        lyrics.showLine(activeLine)
    }
}
