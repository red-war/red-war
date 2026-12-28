package com.redwar.flashbrowser

import android.animation.ObjectAnimator
import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import androidx.core.view.doOnDetach
import com.redwar.core.Action
import com.redwar.core.Kind
import com.redwar.core.Step
import com.redwar.flashbrowser.SheetViews.Companion.addBelow
import com.redwar.flashbrowser.SheetViews.Companion.addWide
import com.redwar.flashbrowser.SheetViews.Companion.shortenTo
import java.util.IdentityHashMap

/**
 * Shows the steps of a flow as cards, where those within others are set off by a line at the side. A tap opens a step, and a double tap
 * copies it. After a long press, it can be dragged to any other place, which can also be into another step or out of it.
 */
class StepList(private val host: AutomationView, private val editor: FlowEditor) {
    private val views = host.views
    private val context = host.context
    private val gap = views.dp(5)

    /** Something in the list that a step can be dropped next to: another step, or what's at the end of those within something. */
    private class Row(val view: View, val block: MutableList<Step>, val index: Int, val step: Step?)

    private val rows = mutableListOf<Row>()
    private val cards = IdentityHashMap<Step, View>()

    /** The step that a flow is at. */
    private var current: Step? = null
    private var drag: Drag? = null

    fun addTo(list: LinearLayout) {
        rows.clear()
        cards.clear()
        add(list, editor.flow.steps, "点这里添加第一步，或者点下面的“录制”")
        // The editor keeps its place and undo history, not the whole view tree of every flow opened so far.
        rows.first().view.doOnDetach { first ->
            if (rows.firstOrNull()?.view === first) {
                drag?.detach()
                rows.clear()
                cards.clear()
            }
        }
        editor.fresh?.let { step -> cards[step]?.let { card -> card.post { flash(card) } } }
        editor.fresh = null
        cards[editor.troubled]?.let { card -> card.post { reveal(card) } }
    }

    private fun add(list: LinearLayout, block: MutableList<Step>, invitation: String) {
        block.forEachIndexed { index, step ->
            val card = cardFor(step)
            cards[step] = card
            rows += Row(card, block, index, step)
            list.addBelow(card, gap)
            if (step === editor.troubled) list.addBelow(views.text(editor.trouble, 11, R.color.drawer_danger).apply { setPadding(views.dp(8), views.dp(3), 0, 0) })
            for ((key, inner) in step.blocks) {
                if (key == "否则" && inner.isNotEmpty()) list.addBelow(views.row(views.tag(key, R.color.drawer_violet)).apply { setPadding(views.dp(8), 0, 0, 0) }, gap)
                val column = views.column()
                add(column, inner, if (key == "否则") "否则…" else "点这里添加，或者把步骤拖进来")
                val bar = View(context).apply { setBackgroundColor(views.faint(R.color.drawer_violet, 0x66)) }
                list.addBelow(LinearLayout(context).apply {
                    addView(bar, LinearLayout.LayoutParams(views.dp(2), -1).apply { setMargins(views.dp(5), gap, views.dp(7), views.dp(2)) })
                    addView(column, LinearLayout.LayoutParams(0, -2, 1f))
                })
            }
        }
        val end = views.text(if (block.isEmpty()) invitation else "添加", 11, R.color.drawer_muted).apply {
            setCompoundDrawables(views.icon(R.drawable.sheet_add, R.color.drawer_muted, 13), null, null, null)
            compoundDrawablePadding = views.dp(4)
            background = views.ripple(line = if (block.isEmpty()) views.color(R.color.drawer_line) else 0)
            minHeight = views.dp(if (block.isEmpty()) 32 else 26)
            setPadding(views.dp(8), 0, views.dp(8), 0)
            setOnClickListener { host.popup(ActionPopup(host, editor, block, block.size), it) }
        }
        rows += Row(end, block, block.size, null)
        list.addBelow(end, views.dp(3))
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun cardFor(step: Step) = views.column().apply {
        val title = step.text(Step.TITLE)
        val main = step.title.removePrefix(step.action.word).trim()
        val isCode = title == null && step.selectors().isNotEmpty() && step.action.kind != Kind.TEXT
        val head = views.row(views.tag(step.action.word, colorOf(step.action)))
        head.addWide(views.text(title ?: main, if (isCode) 12 else 13, isCode = isCode).shortenTo(1), views.dp(7))
        addView(head, LinearLayout.LayoutParams(-1, -2))
        val details = buildList {
            if (title != null) step.describe()?.let(::add)
            for (field in step.action.fields) {
                val value = step.values[field.key] ?: continue
                if (field.kind == Kind.STEPS || field.key == Step.TITLE) continue
                add("${field.key} " + if (value is Map<*, *>) value.entries.joinToString { "${it.key}=${it.value}" } else value)
            }
        }
        if (details.isNotEmpty()) addBelow(views.text(details.joinToString("　"), 10, R.color.drawer_muted, isCode = true).shortenTo(1), views.dp(3))
        setPadding(views.dp(8), views.dp(6), views.dp(6), views.dp(6))
        color(this, step)
        contentDescription = step.title
        setOnTouchListener(Touch(this, step))
        // For those who can't touch it that way
        setOnClickListener { editor.edit(step) }
    }

    private fun color(card: View, step: Step) {
        val line = when {
            step === current -> R.color.drawer_teal
            step === editor.troubled -> R.color.drawer_danger
            else -> 0
        }
        card.background = views.ripple(views.color(R.color.drawer_raised), 8, if (line == 0) 0 else views.color(line))
    }

    /** Shows where the flow is, or that it has ended. */
    fun follow(step: Step?) {
        val previous = current
        if (step === previous) return
        current = step
        listOfNotNull(previous, step).forEach { changed -> cards[changed]?.let { color(it, changed) } }
        cards[step]?.let(::reveal)
    }

    /** Scrolls until it can be seen, with some room around it. */
    private fun reveal(card: View) {
        val room = views.dp(56)
        card.requestRectangleOnScreen(Rect(0, -room, card.width, card.height + room))
    }

    private fun flash(card: View) {
        reveal(card)
        val light = views.shape(views.color(R.color.drawer_teal))
        card.foreground = light
        ObjectAnimator.ofInt(light, "alpha", 120, 0).setDuration(900).start()
    }

    private inner class Touch(private val card: View, private val step: Step) : GestureDetector.SimpleOnGestureListener(), View.OnTouchListener {
        private val detector = GestureDetector(context, this)

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouch(view: View, event: MotionEvent): Boolean {
            val drag = drag
            if (drag != null) {
                when (event.actionMasked) {
                    MotionEvent.ACTION_MOVE -> drag.move(event.rawY)
                    MotionEvent.ACTION_UP -> drag.end(isDropped = true)
                    MotionEvent.ACTION_CANCEL -> drag.end(isDropped = false)
                }
                return true
            }
            detector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> card.isPressed = true
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> card.isPressed = false
            }
            return true
        }

        override fun onDown(event: MotionEvent) = true

        override fun onSingleTapConfirmed(event: MotionEvent): Boolean {
            if (cards[step] === card) editor.edit(step)
            return true
        }

        override fun onDoubleTap(event: MotionEvent): Boolean {
            if (cards[step] === card) editor.duplicate(step)
            return true
        }

        override fun onLongPress(event: MotionEvent) {
            if (cards[step] !== card) return
            card.isPressed = false
            card.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            card.parent.requestDisallowInterceptTouchEvent(true)
            drag = Drag(card, step, event.rawY)
        }
    }

    /** A place to drop a step at, and where on the screen to show that. */
    private class Target(val block: MutableList<Step>, val index: Int, val y: Float, val left: Int, val right: Int)

    /** A step on its way to another place. All of the coordinates are those of the screen. */
    private inner class Drag(private val card: View, private val step: Step, private var y: Float) {
        private val place = IntArray(2)
        private fun topOf(view: View) = place.also(view::getLocationOnScreen)[1]

        private val left = place.also(card::getLocationOnScreen)[0]
        private val grip = y - place[1]
        private val picture = Bitmap.createBitmap(card.width, card.height, Bitmap.Config.ARGB_8888).let {
            val canvas = Canvas(it)
            card.draw(canvas)
            views.shape(0, 8, views.color(R.color.drawer_teal)).apply { setBounds(0, 0, card.width, card.height) }.draw(canvas)
            BitmapDrawable(context.resources, it).apply { alpha = 0xF0 }
        }
        private val line = views.shape(views.color(R.color.drawer_teal), 2)
        private var target: Target? = null
        private var isOverBin = false
        private var speed = 0

        /** The list moves on by itself as long as the step is at one of its ends. */
        private val pull = object : Runnable {
            override fun run() {
                if (speed == 0) return
                host.scroll.scrollBy(0, speed)
                show()
                card.postOnAnimation(this)
            }
        }

        init {
            card.alpha = 0.35f
            host.showBin(true)
            host.body.overlay.add(picture)
            host.body.overlay.add(line)
            show()
        }

        fun move(y: Float) {
            this.y = y
            val top = topOf(host.scroll)
            val bottom = top + host.scroll.height
            val edge = views.dp(44)
            val wasStill = speed == 0
            speed = when {
                y < top + edge -> -((top + edge - y) / 4).toInt()
                y > bottom - edge && y < bottom + edge / 2 -> ((y - bottom + edge) / 4).toInt()
                else -> 0
            }
            if (wasStill && speed != 0) card.postOnAnimation(pull)
            show()
        }

        private fun show() {
            val isInBin = y > topOf(host.bin)
            if (isInBin != isOverBin) {
                isOverBin = isInBin
                host.showBin(true, isReached = isInBin)
                // It mustn't hide what the bin says
                picture.alpha = if (isInBin) 0x40 else 0xF0
            }
            target = if (isOverBin) null else findTarget()
            place.also(host.body::getLocationOnScreen)
            val (originX, originY) = place
            val top = (y - grip - originY).toInt()
            picture.setBounds(left - originX, top, left - originX + card.width, top + card.height)
            val target = target
            if (target == null) line.setBounds(0, 0, 0, 0) else {
                val middle = (target.y - originY).toInt()
                line.setBounds(target.left - originX, middle - views.dp(1), target.right - originX, middle + views.dp(2))
            }
            host.body.invalidate()
        }

        /** The list is made of rows, and each half of them stands for the place next to it. */
        private fun findTarget(): Target? {
            val row = rows.minByOrNull { row ->
                val top = topOf(row.view)
                maxOf(top - y, y - top - row.view.height, 0f)
            } ?: return null
            val top = topOf(row.view)
            val left = place[0]
            val isBefore = row.step == null || y < top + row.view.height / 2f
            val inner = row.step?.blocks?.values?.firstOrNull()
            val (block, index) = if (isBefore) row.block to row.index else if (inner != null) inner to 0 else row.block to row.index + 1
            if (!editor.flow.canMove(step, block, index)) return null
            val middle = if (isBefore) top - gap / 2f else top + row.view.height + gap / 2f
            return Target(block, index, middle, left + if (!isBefore && inner != null) views.dp(14) else 0, left + row.view.width)
        }

        fun detach() {
            drag = null
            speed = 0
            card.removeCallbacks(pull)
            host.body.overlay.remove(picture)
            host.body.overlay.remove(line)
            card.alpha = 1f
        }

        fun end(isDropped: Boolean) {
            detach()
            val target = target
            when {
                isDropped && isOverBin -> editor.delete(step)
                isDropped && target != null -> editor.move(step, target.block, target.index)
                else -> host.showBin(false)
            }
        }
    }

    companion object {
        /** Actions of the same kind have the same color. */
        fun colorOf(action: Action) = when (action) {
            Action.CLICK, Action.OPEN, Action.SHOW -> R.color.drawer_blue
            Action.TAKE -> R.color.drawer_gold
            Action.IF, Action.REPEAT, Action.WHILE, Action.EACH, Action.LEAVE, Action.STOP -> R.color.drawer_violet
            Action.WAIT, Action.VANISH, Action.PAUSE -> R.color.drawer_muted
            else -> R.color.drawer_teal
        }
    }
}
