package com.redwar.flashbrowser

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PointF
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.method.ScrollingMovementMethod
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.text.inSpans
import androidx.core.view.isVisible
import com.redwar.flashbrowser.SheetViews.Companion.addBelow
import com.redwar.flashbrowser.SheetViews.Companion.addWide
import com.redwar.flashbrowser.SheetViews.Companion.shortenTo
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Tells what a flow does while it runs, and how that went. It's a small window in front of the game that lets it shine through, and that can
 * be dragged to where it isn't in the way.
 */
@SuppressLint("ViewConstructor")
class LogWindow(context: Context, private val views: SheetViews) : LinearLayout(context) {
    /** From 0 to 1 in both directions, so that it stays in view when something changes size. */
    var position = PointF(0f, 1f)
        set(value) {
            field = value
            place()
        }

    /** The player has dragged it to a new [position]. */
    var onMoved: (PointF) -> Unit = {}
    var onStop: () -> Unit = {}

    private val state = views.text("", 13, isBold = true).shortenTo(1)
    private val step = views.text("", 11, R.color.drawer_muted).shortenTo(1)
    private val log = views.text("", 11).apply {
        // It shows the end of the text then
        gravity = Gravity.BOTTOM
        maxLines = if (views.isLow) 6 else 9
        movementMethod = ScrollingMovementMethod()
        setPadding(0, views.dp(2), views.dp(10), 0)
        setText("", TextView.BufferType.EDITABLE)
    }

    /** How many lines there are in it. */
    private var lines = 0
    private var isRunning = false
    private val button = views.link("停止") { if (isRunning) onStop() else isVisible = false }

    private enum class Touch { PRESSED, DRAGGING, SCROLLING }

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val start = PointF()
    private val grip = PointF()
    private var touch = Touch.PRESSED

    /** Whether the finger has gone down on a text that's longer than what can be seen of it. */
    private var isOnLog = false

    init {
        orientation = VERTICAL
        background = views.shape(BACKGROUND, 10, LINE)
        // It has to be in front of the panel, but a shadow would be seen through it
        elevation = views.dp(16).toFloat()
        outlineProvider = null
        setPadding(views.dp(10), views.dp(2), 0, views.dp(7))
        addBelow(views.row().apply {
            addWide(state)
            addView(button)
        })
        addBelow(step)
        addBelow(log)
        isVisible = false
    }

    fun begin() {
        log.editableText.clear()
        lines = 0
        step.text = null
        isRunning = true
        button.text = "停止"
        button.setTextColor(views.color(R.color.drawer_danger))
        state.setTextColor(views.color(R.color.drawer_teal))
        isVisible = true
        step.isVisible = true
        log.isVisible = false
    }

    fun showState(text: String) {
        state.text = text
    }

    fun showStep(text: String) {
        step.text = text
    }

    fun add(text: String, tint: Int = R.color.drawer_text, isHeading: Boolean = false) {
        val line = SpannableStringBuilder(if (lines == 0) "" else "\n")
        line.inSpans(ForegroundColorSpan(views.color(tint)), StyleSpan(if (isHeading) Typeface.BOLD else Typeface.NORMAL)) {
            append(if (isHeading) text else "　$text")
        }
        // Flows can run for hours. With a new text for each line, that would take longer and longer
        log.append(line)
        if (++lines > MAX_LINES) {
            // Taking them out one by one would take long as well
            val all = log.editableText
            var end = 0
            repeat(MAX_LINES / 2) { end = all.indexOf('\n', end) + 1 }
            all.delete(0, end)
            lines -= MAX_LINES / 2
        }
        log.isVisible = true
    }

    fun end(result: String) {
        isRunning = false
        state.text = result
        state.setTextColor(views.color(R.color.drawer_gold))
        step.isVisible = false
        button.text = "关闭"
        button.setTextColor(views.color(R.color.drawer_blue))
    }

    /** Everything in it, for tests. */
    val report get() = "${state.text}\n${log.text}"

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        (parent as View).addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> place() }
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        place()
    }

    /** How far it can go in both directions. */
    private fun findRoom(): PointF {
        val parent = parent as? View ?: return PointF()
        val margins = layoutParams as MarginLayoutParams
        return PointF(
            (parent.width - parent.paddingLeft - parent.paddingRight - margins.leftMargin - margins.rightMargin - width).coerceAtLeast(0).toFloat(),
            (parent.height - parent.paddingTop - parent.paddingBottom - margins.topMargin - margins.bottomMargin - height).coerceAtLeast(0).toFloat(),
        )
    }

    private fun place() {
        val room = findRoom()
        translationX = position.x * room.x
        translationY = position.y * room.y
    }

    private fun follow(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                start.set(event.rawX, event.rawY)
                grip.set(event.rawX - translationX, event.rawY - translationY)
                isOnLog = log.isVisible && event.y >= log.top && (log.canScrollVertically(1) || log.canScrollVertically(-1))
                touch = Touch.PRESSED
            }
            MotionEvent.ACTION_MOVE -> {
                val x = abs(event.rawX - start.x)
                val y = abs(event.rawY - start.y)
                if (touch == Touch.PRESSED && hypot(x, y) > slop) touch = if (isOnLog && y > x) Touch.SCROLLING else Touch.DRAGGING
                if (touch == Touch.DRAGGING) {
                    val room = findRoom()
                    fun fraction(place: Float, room: Float) = if (room > 0) (place / room).coerceIn(0f, 1f) else 0f
                    position = PointF(fraction(event.rawX - grip.x, room.x), fraction(event.rawY - grip.y, room.y))
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (touch == Touch.DRAGGING) onMoved(position)
        }
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        follow(event)
        return touch == Touch.DRAGGING
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        follow(event)
        return true
    }

    private companion object {
        /** Nobody reads more than that. */
        const val MAX_LINES = 600
        const val BACKGROUND = 0xC20E1623.toInt()
        const val LINE = 0x59FFFFFF
    }
}
