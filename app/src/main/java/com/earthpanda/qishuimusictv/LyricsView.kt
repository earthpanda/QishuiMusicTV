package com.earthpanda.qishuimusictv

import android.content.Context
import android.graphics.Typeface
import android.view.Gravity
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.LinearSmoothScroller
import androidx.recyclerview.widget.RecyclerView

/** Read-only lyrics: the active timestamp controls selection and scrolling. */
internal class LyricsView(context: Context) : RecyclerView(context) {
    private val lines = LinesAdapter()
    private val lyricRowHeight = context.pt(60)
    private var active = -1

    init {
        layoutManager = LinearLayoutManager(context)
        adapter = lines
        itemAnimator = null
        isFocusable = false
        clipToPadding = false
        setPadding(0, 0, 0, context.pt(207))
        overScrollMode = OVER_SCROLL_NEVER
    }

    fun setLines(value: List<String>) {
        if (lines.items == value) return
        active = -1
        lines.items = value
        lines.active = -1
        lines.notifyDataSetChanged()
        (layoutManager as LinearLayoutManager).scrollToPositionWithOffset(0, 0)
    }

    fun showLine(index: Int) {
        val next = index.takeIf { it in lines.items.indices } ?: -1
        if (active == next) return
        val previous = active
        active = next
        lines.active = next
        if (previous in lines.items.indices) lines.notifyItemChanged(previous)
        if (next >= 0) {
            lines.notifyItemChanged(next)
            val scroller = object : LinearSmoothScroller(context) {
                override fun calculateDtToFit(viewStart: Int, viewEnd: Int, boxStart: Int, boxEnd: Int, snapPreference: Int): Int =
                    (height - viewStart - viewEnd) / 2
            }
            scroller.targetPosition = next
            layoutManager?.startSmoothScroll(scroller)
        }
    }

    private inner class LinesAdapter : Adapter<LineHolder>() {
        var items: List<String> = emptyList()
        var active = -1

        override fun getItemCount(): Int = if (items.isEmpty()) 1 else items.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): LineHolder = LineHolder(
            context.label("", 18, MUTED).apply {
                gravity = Gravity.CENTER_VERTICAL
                maxLines = 2
                layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, lyricRowHeight)
            },
        )
        override fun onBindViewHolder(holder: LineHolder, position: Int) {
            holder.text.text = items.getOrNull(position) ?: "暂无歌词"
            holder.text.setTextColor(if (position == active) ACCENT else MUTED)
            holder.text.setTypeface(null, if (position == active) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    private class LineHolder(val text: TextView) : ViewHolder(text)
}
