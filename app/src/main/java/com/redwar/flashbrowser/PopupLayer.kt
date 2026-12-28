package com.redwar.flashbrowser

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.core.view.isVisible
import com.redwar.flashbrowser.SheetViews.Companion.addBelow
import com.redwar.flashbrowser.SheetViews.Companion.addWide
import com.redwar.flashbrowser.SheetViews.Companion.shortenTo

/** Something in front of the panel of an [AutomationView], for what doesn't need to be there all the time. */
abstract class SheetPopup(protected val host: AutomationView) {
    protected val views get() = host.views
    abstract val title: String

    /** Fills the row at the top. */
    open fun showHead(row: LinearLayout) {
        row.addWide(views.text(title, 14, isBold = true).shortenTo(1))
        row.addView(views.iconButton(R.drawable.drawer_close, "关闭", size = 16) { close() })
    }

    /** Fills the popup. This is called again whenever something has changed. */
    abstract fun show(list: LinearLayout)

    /** Fills the bar at the bottom. */
    open fun showActions(bar: LinearLayout) {}
    open fun onClosed() {}
    fun close() = host.popups.close(this)
}

/** A few things to choose from. */
class MenuPopup(host: AutomationView, override val title: String, private val items: List<Pair<String, () -> Unit>>) : SheetPopup(host) {
    override fun show(list: LinearLayout) {
        for ((text, action) in items) {
            // Some of them explain themselves after the word
            val (word, about) = if (WIDE_SPACE in text) text.substringBefore(WIDE_SPACE) to text.substringAfter(WIDE_SPACE) else text to ""
            list.addBelow(views.column().apply {
                background = views.ripple()
                minimumHeight = views.dp(38)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(views.dp(8), views.dp(5), views.dp(8), views.dp(5))
                addBelow(views.text(word, 13))
                if (about.isNotEmpty()) addBelow(views.text(about, 11, R.color.drawer_muted))
                contentDescription = word
                setOnClickListener {
                    close()
                    action()
                }
            })
        }
    }

    private companion object {
        const val WIDE_SPACE = "　"
    }
}

/**
 * Shows popups in front of the panel, one above the other. Those about something small point at it like a speech bubble. A touch beside the
 * topmost one closes it. The game isn't covered by any of that, so it can still be used in the meantime.
 */
class PopupLayer(context: Context, attrs: AttributeSet) : FrameLayout(context, attrs) {
    private val views = SheetViews(context)
    private val margin = views.dp(7)

    private inner class Entry(val popup: SheetPopup, anchor: View?) {
        /** The part of this layer that it points at. */
        val place = anchor?.let {
            val (own, other) = List(2) { IntArray(2) }
            getLocationInWindow(own)
            anchor.getLocationInWindow(other)
            Rect(0, 0, anchor.width, anchor.height).apply { offset(other[0] - own[0], other[1] - own[1]) }
        }
        val shade = View(context).apply {
            setBackgroundColor(0x8C050B14.toInt())
            setOnClickListener { close(popup) }
        }
        val head = views.row().apply { setPadding(views.dp(12), views.dp(2), views.dp(2), 0) }
        val list = views.column()
        val scroll = ScrollView(context).apply {
            clipToPadding = false
            setPadding(views.dp(11), 0, views.dp(11), views.dp(11))
            addView(list)
        }
        val bar = views.row().apply { setPadding(views.dp(9), views.dp(6), views.dp(9), views.dp(8)) }
        val card = views.column().apply {
            background = views.shape(CARD_COLOR, 12, views.color(R.color.drawer_line))
            elevation = views.dp(8).toFloat()
            isClickable = true
            addView(head, LinearLayout.LayoutParams(-1, -2))
            // Takes what it needs, or else what's left
            addView(scroll, LinearLayout.LayoutParams(-1, -2, 1f))
            addView(bar, LinearLayout.LayoutParams(-1, -2))
        }

        fun fill() {
            head.removeAllViews()
            list.removeAllViews()
            bar.removeAllViews()
            popup.showHead(head)
            popup.show(list)
            // It can also be that there's nothing left to show
            if (this !in entries) return
            popup.showActions(bar)
            bar.isVisible = bar.childCount > 0
        }
    }

    private val entries = ArrayDeque<Entry>()
    private val arrow = Path()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = CARD_COLOR }

    val top get() = entries.lastOrNull()?.popup

    fun open(popup: SheetPopup, anchor: View? = null) {
        val entry = Entry(popup, anchor)
        entries += entry
        isVisible = true
        addView(entry.shade, LayoutParams(-1, -1))
        addView(entry.card, LayoutParams(-1, -2, Gravity.CENTER_VERTICAL).apply { setMargins(margin, margin, margin, margin) })
        entry.fill()
        entry.card.alpha = 0f
        entry.card.animate().alpha(1f).duration = 110
    }

    /** Closes a popup along with everything in front of it. */
    fun close(popup: SheetPopup) {
        val index = entries.indexOfFirst { it.popup === popup }
        if (index < 0) return
        val closed = List(entries.size - index) { entries.removeLast() }
        for (entry in closed) {
            removeView(entry.shade)
            removeView(entry.card)
        }
        isVisible = entries.isNotEmpty()
        closed.forEach { it.popup.onClosed() }
    }

    fun closeAll() = entries.firstOrNull()?.let { close(it.popup) } ?: Unit

    /** Returns whether there was something to close. */
    fun back() = top?.let { close(it) } != null

    /** Shows everything again after something has changed. */
    fun refresh() = entries.toList().forEach { if (it in entries) it.fill() }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        for (entry in entries) {
            val place = entry.place ?: continue
            val card = entry.card
            val gap = views.dp(8)
            val y = when {
                // It can also be above this layer
                place.bottom + gap + card.height <= height - margin -> (place.bottom + gap).coerceAtLeast(margin)
                place.top - gap - card.height >= margin -> place.top - gap - card.height
                // There isn't enough room on either side
                else -> (height - margin - card.height).coerceAtLeast(margin)
            }
            card.offsetTopAndBottom(y - card.top)
        }
    }

    override fun drawChild(canvas: Canvas, child: View, drawingTime: Long): Boolean {
        val place = entries.find { it.card === child }?.place
        if (place != null) {
            val x = place.exactCenterX().coerceIn(margin * 3f, width - margin * 3f)
            val size = views.dp(8).toFloat()
            val edge = if (child.top >= place.bottom) child.top + 1f else if (child.bottom <= place.top) child.bottom - 1f else null
            if (edge != null) {
                arrow.rewind()
                arrow.moveTo(x - size, edge)
                arrow.lineTo(x, if (child.top >= place.bottom) edge - size else edge + size)
                arrow.lineTo(x + size, edge)
                arrow.close()
                canvas.drawPath(arrow, paint)
            }
        }
        return super.drawChild(canvas, child, drawingTime)
    }

    private companion object {
        const val CARD_COLOR = 0xFF1B2838.toInt()
    }
}
