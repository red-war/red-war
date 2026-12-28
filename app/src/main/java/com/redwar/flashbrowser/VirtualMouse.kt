package com.redwar.flashbrowser

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PointF
import android.graphics.PorterDuff
import android.os.SystemClock
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.hypot

/**
 * A mouse pointer over a page, which fingers move from anywhere on the screen like on a touchpad. It can hit things that
 * are too small for a finger, and point at something without clicking on it.
 *
 * A tap clicks, and moving after a long press drags. Two fingers drag or zoom what is below them, regardless of the pointer.
 */
class VirtualMouse(context: Context, attrs: AttributeSet) : View(context, attrs) {
    private enum class Gesture { UNDECIDED, POINT, DRAG, SCROLL, ENDED }

    /** What the mouse is for. */
    lateinit var page: View

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val density = resources.displayMetrics.density
    private val hand = PointerIcon.getSystemIcon(context, PointerIcon.TYPE_HAND)
    private val icon = context.getDrawable(R.drawable.ic_pointer)!!.mutate().apply {
        setBounds(0, 0, intrinsicWidth, intrinsicHeight)
        // Only colours what is white.
        setTintMode(PorterDuff.Mode.MULTIPLY)
    }

    private val pointer = PointF()

    /** Where the mouse is, within a view that has the same parent. */
    fun positionIn(view: View) = PointF(pointer.x + x - view.x, pointer.y + y - view.y)

    private var gesture = Gesture.ENDED

    /** Where the first finger was last, and when. */
    private val finger = PointF()
    private var fingerTime = 0L

    /** Where the second one was when it came down. */
    private val secondFinger = PointF()

    /** The touchscreen that the finger is on. */
    private var touchscreen = 0

    private var pressTime = 0L
    private var clicking = false

    private val startClick = Runnable {
        clicking = true
        send(MotionEvent.ACTION_DOWN, pointer.x, pointer.y)
        invalidate()
        postDelayed(endClick, CLICK_TIME)
    }

    private val hold = Runnable {
        gesture = Gesture.DRAG
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        send(MotionEvent.ACTION_DOWN, pointer.x, pointer.y)
        invalidate()
    }

    private val endClick = Runnable { release() }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        if (oldWidth == 0 || oldHeight == 0) pointer.set(width / 2f, height / 2f)
        else pointer.set(pointer.x * width / oldWidth, pointer.y * height / oldHeight)
    }

    override fun onDraw(canvas: Canvas) {
        icon.setTint(
            when {
                clicking || gesture == Gesture.DRAG -> PRESSED_COLOR
                page.pointerIcon == hand -> CLICKABLE_COLOR
                else -> Color.WHITE
            },
        )
        canvas.translate(pointer.x - TIP * density, pointer.y - TIP * density)
        icon.draw(canvas)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                release()
                begin(event)
                postDelayed(hold, ViewConfiguration.getLongPressTimeout().toLong())
            }
            MotionEvent.ACTION_POINTER_DOWN -> if (gesture == Gesture.UNDECIDED || gesture == Gesture.POINT) {
                removeCallbacks(hold)
                begin(event)
            }
            MotionEvent.ACTION_MOVE -> move(event)
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(hold)
                end(event)
            }
        }
        return true
    }

    private fun begin(event: MotionEvent) {
        gesture = Gesture.UNDECIDED
        finger.set(event.x, event.y)
        if (event.pointerCount > 1) secondFinger.set(event.getX(1), event.getY(1))
        touchscreen = event.deviceId
    }

    private fun release() {
        if (!clicking) return
        clicking = false
        removeCallbacks(endClick)
        send(MotionEvent.ACTION_UP, pointer.x, pointer.y)
        invalidate()
    }

    private fun move(event: MotionEvent) {
        if (gesture == Gesture.UNDECIDED) {
            val hasMoved = hypot(event.x - finger.x, event.y - finger.y) > touchSlop
            val hasSecondMoved = event.pointerCount > 1 && hypot(event.getX(1) - secondFinger.x, event.getY(1) - secondFinger.y) > touchSlop
            if (!hasMoved && !hasSecondMoved) return
            removeCallbacks(hold)
            if (event.pointerCount == 1) {
                gesture = Gesture.POINT
            } else {
                gesture = Gesture.SCROLL
                send(MotionEvent.ACTION_DOWN, finger.x, finger.y)
                if (page is GameView) send(SECOND_DOWN, finger.x, finger.y, secondFinger)
            }
            finger.set(event.x, event.y)
            fingerTime = event.eventTime
        }
        when (gesture) {
            Gesture.POINT, Gesture.DRAG -> movePointer(event)
            Gesture.SCROLL -> send(MotionEvent.ACTION_MOVE, event.x, event.y, secondIn(event))
            else -> {}
        }
    }

    /** The pointer goes further the faster the finger is, which allows for both precision and long ways. */
    private fun movePointer(event: MotionEvent) {
        val dx = event.x - finger.x
        val dy = event.y - finger.y
        val speed = hypot(dx, dy) / density / (event.eventTime - fingerTime).coerceAtLeast(1)
        val gain = (MIN_GAIN + speed).coerceAtMost(MAX_GAIN)
        pointer.set(
            (pointer.x + dx * gain).coerceIn(0f, width - 1f),
            (pointer.y + dy * gain).coerceIn(0f, height - 1f),
        )
        finger.set(event.x, event.y)
        fingerTime = event.eventTime
        send(if (gesture == Gesture.DRAG) MotionEvent.ACTION_MOVE else MotionEvent.ACTION_HOVER_MOVE, pointer.x, pointer.y)
        invalidate()
    }

    private fun end(event: MotionEvent) {
        when (gesture) {
            // The page gets this touch once Android is done with the real one.
            Gesture.UNDECIDED -> if (event.actionMasked == MotionEvent.ACTION_UP) post(startClick)
            Gesture.DRAG -> send(MotionEvent.ACTION_UP, pointer.x, pointer.y)
            Gesture.SCROLL -> {
                secondIn(event)?.let { send(SECOND_UP, event.x, event.y, it) }
                send(MotionEvent.ACTION_UP, event.x, event.y)
                send(MotionEvent.ACTION_HOVER_MOVE, pointer.x, pointer.y)
            }
            else -> {}
        }
        gesture = Gesture.ENDED
        invalidate()
    }

    /** Only the game itself can be zoomed with two fingers. */
    private fun secondIn(event: MotionEvent) = if (page is GameView && event.pointerCount > 1) PointF(event.getX(1), event.getY(1)) else null

    /** Presses the page like a finger, because Android doesn't let apps create complete events for mouse buttons. */
    private fun send(action: Int, x: Float, y: Float, second: PointF? = null) {
        val hovering = action == MotionEvent.ACTION_HOVER_MOVE
        val now = SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN) pressTime = now
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_UP) {
            ErrorReport.note("mouse ${MotionEvent.actionToString(action)} at ${x.toInt()}, ${y.toInt()}")
        }
        val place = IntArray(2).also(page::getLocationOnScreen)
        val origin = IntArray(2).also(::getLocationOnScreen)
        val fingers = listOfNotNull(PointF(x, y), second)
        val properties = Array(fingers.size) { i ->
            MotionEvent.PointerProperties().apply {
                // It's invalid by default. Android ends apps that calculate the speed of such a touch, as WebViews do on some phones.
                id = i
                toolType = if (hovering) MotionEvent.TOOL_TYPE_MOUSE else MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(fingers.size) { i ->
            MotionEvent.PointerCoords().apply {
                this.x = origin[0] + fingers[i].x
                this.y = origin[1] + fingers[i].y
                pressure = 1f
                size = 1f
            }
        }
        val source = if (hovering) InputDevice.SOURCE_MOUSE else InputDevice.SOURCE_TOUCHSCREEN
        val event = MotionEvent.obtain(
            pressTime, now, action, fingers.size, properties, coords, 0, 0, 1f, 1f, touchscreen, 0, source, 0,
        )
        // Real events have their place on the screen as well as that within the view.
        event.offsetLocation(-place[0].toFloat(), -place[1].toFloat())
        try {
            if (hovering) page.dispatchGenericMotionEvent(event) else page.dispatchTouchEvent(event)
        } catch (e: RuntimeException) {
            // It's better to lose a click than the whole game.
            ErrorReport.note("mouse event failed: ${e.stackTraceToString()}")
        }
        event.recycle()
    }

    private companion object {
        /** The second finger joins the first one, or leaves it. */
        const val SECOND_DOWN = MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        const val SECOND_UP = MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)

        /** Where the tip of the arrow is in its icon, in dp from both sides. */
        const val TIP = 2

        /** How far the pointer moves relative to a slow finger, and to a fast one. */
        const val MIN_GAIN = 0.7f
        const val MAX_GAIN = 2.5f

        /** Long enough for content to notice that the button is down, even if it only checks once per frame. */
        const val CLICK_TIME = 60L

        const val CLICKABLE_COLOR = 0xFFFFEB3B.toInt()
        const val PRESSED_COLOR = 0xFFFF9800.toInt()
    }
}
