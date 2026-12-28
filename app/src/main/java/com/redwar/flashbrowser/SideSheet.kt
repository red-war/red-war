package com.redwar.flashbrowser

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import androidx.core.animation.doOnEnd
import androidx.core.view.children
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import kotlin.math.abs

/**
 * Has a sheet that comes in from one side of the screen, in front of the game. Every touch beside it belongs to the game, including swipes
 * from the edge, unless the sheet [isModal] and open.
 */
abstract class SideSheet(context: Context, attrs: AttributeSet) : FrameLayout(context, attrs) {
    val views = SheetViews(context)

    /** Darkens the game behind the sheet. */
    protected abstract val scrim: View
    protected abstract val sheet: View

    /** How wide the sheet can be, in dp. That leaves more than half of the screen to the game. */
    protected open val maxWidth get() = (width / resources.displayMetrics.density * 0.42f).toInt().coerceIn(280, 340)

    /** Whether the game has to wait until the sheet is closed, which any touch beside it does. Otherwise, both can be used at once. */
    protected open val isModal get() = true

    var isOpen = false
        private set
    var onVisibility: (Boolean) -> Unit = {}

    /** The player wants the sheets to be at the other side, which is the left one if this is true. */
    var onSide: (Boolean) -> Unit = {}

    /** The side that the sheet is at. */
    protected var isLeft = false
        private set

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var startX = 0f
    private var startY = 0f
    private var isSwiping = false
    private var isVertical = false
    private var progress = 0f
    private var motion: ValueAnimator? = null

    override fun onFinishInflate() {
        super.onFinishInflate()
        clipToPadding = false
        scrim.setOnClickListener { close() }
        scrim.isVisible = false
        sheet.isVisible = false
    }

    /** The background goes on to the edge of the screen, while everything else keeps out of the round corners. */
    fun setSafeArea(start: Int, top: Int, end: Int, bottom: Int) {
        setPadding(start, top, end, bottom)
        if (isOpen) placeSheet()
    }

    private fun placeSheet() {
        val inset = if (isLeft) paddingLeft else paddingRight
        val available = (width - paddingLeft - paddingRight - views.dp(20)).coerceAtLeast(0)
        sheet.updateLayoutParams<LayoutParams> {
            gravity = if (isLeft) Gravity.LEFT else Gravity.RIGHT
            width = minOf(views.dp(maxWidth), available) + inset
            leftMargin = if (isLeft) -inset else 0
            rightMargin = if (isLeft) 0 else -inset
            topMargin = -paddingTop
            bottomMargin = -paddingBottom
        }
        sheet.setPadding(if (isLeft) inset else 0, paddingTop, if (isLeft) 0 else inset, paddingBottom)
        scrim.updateLayoutParams<LayoutParams> { setMargins(-paddingLeft, -paddingTop, -paddingRight, -paddingBottom) }
    }

    /** With [isInPlace], there has been another sheet here until now. */
    protected fun slideIn(fromLeft: Boolean, isInPlace: Boolean = false) {
        if (isOpen) return
        isLeft = fromLeft
        isOpen = true
        scrim.isVisible = isModal
        sheet.isVisible = true
        placeSheet()
        onVisibility(true)
        if (!isInPlace) return slideTo(1f)
        cancelMotion()
        move(1f)
    }

    /** Has what's in the sheet move in a little, which shows whether it's one level further down than what was there before, or back up. */
    protected fun turn(isForward: Boolean) {
        for (child in (sheet as ViewGroup).children) child.run {
            animate().cancel()
            alpha = 0f
            translationX = views.dp(if (isForward) 32 else -32).toFloat()
            animate().alpha(1f).translationX(0f).setDuration(170).interpolator = DecelerateInterpolator()
        }
    }

    /** Has the sheet at the other side. */
    protected fun changeSide() {
        isLeft = !isLeft
        cancelMotion()
        if (isOpen) placeSheet()
        move(progress)
        onVisibility(isOpen)
        onSide(isLeft)
    }

    /** How much of the screen the sheet takes at its left and right side, in pixels. */
    val covered get() = if (!isOpen || isModal) 0 to 0 else if (isLeft) sheet.layoutParams.width to 0 else 0 to sheet.layoutParams.width

    open fun close(animate: Boolean = true) {
        if (!isOpen) return
        if (animate) return slideTo(0f)
        cancelMotion()
        move(0f)
        isOpen = false
        scrim.isVisible = false
        sheet.isVisible = false
        onVisibility(false)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (!isOpen) return
        placeSheet()
        // The rest of the screen depends on how wide it is
        post { onVisibility(isOpen) }
    }

    private fun move(fraction: Float) {
        progress = fraction.coerceIn(0f, 1f)
        sheet.translationX = (if (isLeft) -1 else 1) * sheet.layoutParams.width * (1f - progress)
        scrim.alpha = progress
    }

    private fun cancelMotion() {
        motion?.removeAllListeners()
        motion?.cancel()
        motion = null
    }

    private fun slideTo(end: Float) {
        cancelMotion()
        move(progress)
        motion = ValueAnimator.ofFloat(progress, end).apply {
            duration = (200 * abs(progress - end)).toLong()
            interpolator = DecelerateInterpolator()
            addUpdateListener { move(it.animatedValue as Float) }
            doOnEnd { if (end == 0f) close(animate = false) }
            start()
        }
    }

    /** What's in the sheet can also be moved sideways. */
    private fun canScroll(view: View, x: Float, y: Float): Boolean {
        if (view !is ViewGroup) return false
        return (0 until view.childCount).map(view::getChildAt).filter { it.isVisible }.any { child ->
            val childX = x + view.scrollX - child.x
            val childY = y + view.scrollY - child.y
            val isInside = childX >= 0 && childX < child.width && childY >= 0 && childY < child.height
            isInside && (child.canScrollHorizontally(1) || child.canScrollHorizontally(-1) || canScroll(child, childX, childY))
        }
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        if (!isOpen || !isModal) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.x
                startY = event.y
                isSwiping = false
                isVertical = canScroll(this, event.x, event.y)
            }
            MotionEvent.ACTION_MOVE -> {
                val x = (event.x - startX) * if (isLeft) -1 else 1
                val y = abs(event.y - startY)
                if (y > slop && y > abs(x)) isVertical = true
                if (!isVertical && x > slop && x > y * 1.4f) {
                    cancelMotion()
                    isSwiping = true
                }
            }
        }
        return isSwiping
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isOpen || !isModal) return false
        if (isSwiping) when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> move(1f + (event.x - startX) * (if (isLeft) 1 else -1) / sheet.width.coerceAtLeast(1))
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isSwiping = false
                slideTo(if (progress < 0.72f && event.actionMasked == MotionEvent.ACTION_UP) 0f else 1f)
            }
        }
        return true
    }
}
