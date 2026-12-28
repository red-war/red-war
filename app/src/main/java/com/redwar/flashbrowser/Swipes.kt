package com.redwar.flashbrowser

import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.widget.OverScroller
import com.redwar.core.MouseAction
import com.redwar.core.Selectors
import java.util.concurrent.CompletableFuture
import kotlin.math.abs
import kotlin.math.hypot
import org.json.JSONArray
import org.json.JSONException

/**
 * Lets the player handle the windows of the game the way they are used to from their phone. A list with a scroll bar follows the finger,
 * and a swipe to the side turns the page. The game itself only has the bar and small buttons for that, so these are what's moved and
 * clicked on.
 *
 * Holding the finger down for a moment before it moves leaves everything to the game, for example to drag something out of a list.
 */
class Swipes(private val view: GameView) {
    private enum class State { IDLE, PRESSED, ASKING, SCROLLING, TURNING, LEFT_ALONE }

    /** Where something is, in pixels of the surface. */
    private class Place(val name: String, val label: String, rect: JSONArray) {
        val left = rect.getInt(0)
        val top = rect.getInt(1)
        val width = rect.getInt(2)
        val height = rect.getInt(3)
        val centerX = left + width / 2f
        val centerY = top + height / 2f
        fun has(x: Float, y: Float) = x >= left && x < left + width && y >= top && y < top + height
    }

    /** A scroll bar, and how far its thumb goes along with a list that follows the finger. */
    private class Bar(val thumb: Place, track: Place) {
        val room = (track.height - thumb.height).coerceAtLeast(0).toFloat()
        val start = (thumb.top - track.top).toFloat().coerceIn(0f, room)
        // The thumb is to the bar what the visible part of the list is to all of it
        val ratio = thumb.height.toFloat() / track.height.coerceAtLeast(1)
        var offset = start
    }

    private val slop = ViewConfiguration.get(view.context).scaledTouchSlop
    private val fastest = ViewConfiguration.get(view.context).scaledMaximumFlingVelocity.toFloat()
    private val slowest = ViewConfiguration.get(view.context).scaledMinimumFlingVelocity
    private val shortest = SWIPE_LENGTH * view.resources.displayMetrics.density

    private var state = State.IDLE
    private var startX = 0f
    private var startY = 0f

    /** Where the finger is, and where it was when the list began to follow it. */
    private var x = 0f
    private var y = 0f
    private var originY = 0f
    private var speed: VelocityTracker? = null

    /** What was in front of the base when the touch began. Most of the time, that's nothing, so there's no need to look any further. */
    private var windows: CompletableFuture<String?>? = null

    /** Counts the touches, so that a late answer isn't used for the next one. */
    private var touch = 0

    /** The finger has gone up before the game could answer. */
    private var isOver = false
    private var bar: Bar? = null
    private var button: Place? = null

    /** Has a list go on for a moment after a quick swipe. */
    private val motion = OverScroller(view.context)
    private val step = object : Runnable {
        override fun run() {
            val bar = bar ?: return
            if (!motion.computeScrollOffset()) return letGo()
            moveTo(motion.currY * bar.ratio)
            view.postOnAnimation(this)
        }
    }

    /** Returns whether there was still a list to stop. Then the touch isn't about what happens to be under the finger. */
    fun down(event: MotionEvent, x: Float, y: Float): Boolean {
        val isMoving = state == State.SCROLLING
        cancel()
        state = State.PRESSED
        startX = x
        startY = y
        this.x = x
        this.y = y
        speed = VelocityTracker.obtain().apply { addMovement(event) }
        windows = view.player?.find(WINDOWS)
        return isMoving
    }

    /** Returns whether this is about a list or a page, so that the game must not get it. */
    fun move(event: MotionEvent, x: Float, y: Float): Boolean {
        this.x = x
        this.y = y
        speed?.addMovement(event)
        when (state) {
            State.PRESSED -> if (hypot(x - startX, y - startY) > slop) {
                if (event.eventTime - event.downTime > HOLD_TIME) state = State.LEFT_ALONE else ask()
            }
            State.SCROLLING -> follow()
            else -> {}
        }
        return state == State.SCROLLING || state == State.TURNING
    }

    /** Returns whether this class takes care of what comes next. Otherwise, the finger has gone up from something in the game. */
    fun up(event: MotionEvent, x: Float, y: Float): Boolean {
        this.x = x
        this.y = y
        speed?.addMovement(event)
        when (state) {
            State.ASKING -> isOver = true
            State.SCROLLING -> release()
            State.TURNING -> turn()
            else -> {
                state = State.IDLE
                return false
            }
        }
        return true
    }

    /** Does this if neither the finger nor this place is on a window, once that's known. */
    fun whenOnScene(x: Float, y: Float, action: () -> Unit) {
        val id = touch
        whenRead(windows) { found ->
            val isBusy = state == State.SCROLLING || state == State.TURNING
            if (id == touch && !isBusy && found.none { it.has(startX, startY) || it.has(x, y) }) action()
        }
    }

    /** Ends whatever goes on, including a list that still moves. */
    fun cancel() {
        touch++
        if (state == State.SCROLLING) letGo()
        if (state == State.ASKING && isOver) view.endPress(x, y)
        state = State.IDLE
        isOver = false
        button = null
        speed?.recycle()
        speed = null
    }

    private fun ask() {
        state = State.ASKING
        originY = y
        val id = touch
        val isVertical = abs(y - startY) > abs(x - startX)
        val isNext = x < startX
        whenRead(windows) { found ->
            val player = view.player
            when {
                id != touch -> {}
                player == null || found.none { it.has(startX, startY) } -> leaveAlone()
                isVertical -> {
                    val questions = listOf(THUMBS, TRACKS, LISTS).map { player.find(it) }
                    CompletableFuture.allOf(*questions.toTypedArray()).whenComplete { _, _ ->
                        val (thumbs, tracks, lists) = questions.map { read(it.getNow(null)) }
                        view.post { if (id == touch) scroll(thumbs, tracks, lists) }
                    }
                }
                else -> whenRead(player.find(Selectors.pageButtons(isNext))) { buttons ->
                    if (id == touch) aimAt(buttons.filter { Selectors.turnsPage(it.name, it.label, isNext) })
                }
            }
        }
    }

    private fun whenRead(answer: CompletableFuture<String?>?, action: (List<Place>) -> Unit) {
        if (answer == null) return action(emptyList())
        answer.whenComplete { text, _ ->
            val places = read(text)
            view.post { action(places) }
        }
    }

    private fun read(answer: String?): List<Place> = try {
        val found = JSONArray(answer ?: "[]")
        List(found.length()) { index -> found.getJSONObject(index).let { Place(it.optString("name"), it.optString("label"), it.getJSONArray("rect")) } }
    } catch (_: JSONException) {
        emptyList()
    }

    private fun leaveAlone() {
        state = State.LEFT_ALONE
        if (isOver) view.endPress(x, y)
    }

    private fun scroll(thumbs: List<Place>, tracks: List<Place>, lists: List<Place>) {
        // A bar is at the right side of its list. The game takes care of touches on the bar itself.
        val bars = thumbs.mapNotNull { thumb ->
            fun List<Place>.closest() = filter { it.has(thumb.centerX, thumb.centerY) }.minByOrNull { it.height }
            // Next to a long text, only the thumb can be seen. The rest is there all the same, and as high as the text.
            (tracks.closest() ?: lists.closest())?.let { Bar(thumb, it) to it }
        }
        val (bar, _) = bars.filter { (bar, track) ->
            startX < bar.thumb.left && startY >= track.top - slop && startY < track.top + track.height + slop &&
                lists.any { it.has(startX, startY) && it.has(bar.thumb.centerX, bar.thumb.centerY) }
        }.minByOrNull { (bar, _) -> bar.thumb.left - startX } ?: return leaveAlone()
        state = State.SCROLLING
        this.bar = bar
        view.cancelPress()
        view.player?.onMouse(MouseAction.MOVE, bar.thumb.centerX, bar.thumb.centerY)
        view.player?.onMouse(MouseAction.DOWN, bar.thumb.centerX, bar.thumb.centerY)
        follow()
        if (isOver) release()
    }

    private fun follow() {
        val bar = bar ?: return
        moveTo(bar.start - (y - originY) * bar.ratio)
    }

    private fun moveTo(offset: Float) {
        val bar = bar ?: return
        bar.offset = offset.coerceIn(0f, bar.room)
        view.player?.onMouse(MouseAction.MOVE, bar.thumb.centerX, bar.thumb.centerY + bar.offset - bar.start)
    }

    private fun release() {
        val bar = bar ?: return
        val velocity = speed?.run {
            computeCurrentVelocity(1_000, fastest)
            yVelocity
        } ?: 0f
        if (abs(velocity) < slowest || bar.ratio <= 0) return letGo()
        motion.fling(0, (bar.offset / bar.ratio).toInt(), 0, -velocity.toInt(), 0, 0, 0, (bar.room / bar.ratio).toInt())
        view.postOnAnimation(step)
    }

    private fun letGo() {
        view.removeCallbacks(step)
        motion.forceFinished(true)
        val bar = bar ?: return
        this.bar = null
        state = State.IDLE
        view.player?.onMouse(MouseAction.UP, bar.thumb.centerX, bar.thumb.centerY + bar.offset - bar.start)
        if (!view.hasMouse) view.player?.onMouse(MouseAction.LEAVE)
    }

    private fun aimAt(buttons: List<Place>) {
        button = buttons.minByOrNull { hypot(it.centerX - startX, it.centerY - startY) } ?: return leaveAlone()
        state = State.TURNING
        view.cancelPress()
        if (isOver) turn()
    }

    private fun turn() {
        val button = button
        val isLong = abs(x - startX) > shortest
        cancel()
        if (button != null && isLong) view.click(button.centerX, button.centerY)
    }

    private companion object {
        /** After this many milliseconds without moving, a touch is about whatever is under the finger. */
        const val HOLD_TIME = 350

        /** How far to swipe at least to turn a page, in dp. */
        const val SWIPE_LENGTH = 32

        private val LAYERS = listOf("#global_layerWindows", "#global_layerMessages", "#global_layerTop")
        val WINDOWS = LAYERS.joinToString { "$it > *" }

        /** Every list in the game has the same kind of bar. What's covered by another window can't be clicked on. */
        private const val THUMB = "#mcScroller:clickable"
        const val THUMBS = ".ScrollSet_CLIP > $THUMB"
        const val TRACKS = ".ScrollSet_CLIP:has(> $THUMB) > #mcBG"
        const val LISTS = "*:has(> .ScrollSet_CLIP:has(> $THUMB))"
    }
}
