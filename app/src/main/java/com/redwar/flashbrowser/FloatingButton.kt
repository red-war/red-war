package com.redwar.flashbrowser

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PointF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.ImageButton
import kotlin.math.hypot

/** A button that floats over its siblings and can be dragged to where it isn't in the way. It stays out of the padding. */
@SuppressLint("AppCompatCustomView")
class FloatingButton(context: Context, attrs: AttributeSet) : ImageButton(context, attrs) {
    /** From 0 to 1 in both directions of the parent, so that the button stays in view when that changes size. */
    var position = PointF(1f, 0.5f)
        set(value) {
            field = value
            place()
        }

    /** The user has moved the button to a new [position]. */
    var onMoved: (PointF) -> Unit = {}

    /** The button's place on the screen has changed, for whatever reason. */
    var onPlaced: () -> Unit = {}

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val touchStart = PointF()
    private val grip = PointF()
    private var dragging = false

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        (parent as View).addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> place() }
    }

    private fun place() {
        val parent = parent as? View ?: return
        x = parent.paddingLeft + position.x * (parent.width - parent.paddingLeft - parent.paddingRight - width)
        y = position.y * (parent.height - height)
        onPlaced()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchStart.set(event.rawX, event.rawY)
                grip.set(event.rawX - x, event.rawY - y)
                dragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (hypot(event.rawX - touchStart.x, event.rawY - touchStart.y) > touchSlop) dragging = true
                if (dragging) {
                    val parent = parent as View
                    isPressed = false
                    val room = parent.width - parent.paddingLeft - parent.paddingRight - width
                    position = PointF(
                        ((event.rawX - grip.x - parent.paddingLeft) / room).coerceIn(0f, 1f),
                        ((event.rawY - grip.y) / (parent.height - height)).coerceIn(0f, 1f),
                    )
                    return true
                }
            }
            MotionEvent.ACTION_UP -> if (dragging) {
                onMoved(position)
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
