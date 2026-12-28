package com.redwar.flashbrowser

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PointF
import android.os.Build
import android.text.InputType
import android.util.AttributeSet
import android.util.SparseArray
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewConfiguration
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import androidx.core.graphics.component1
import androidx.core.graphics.component2
import com.redwar.core.FlowRecorder
import com.redwar.core.MouseAction

/** Shows what a [GamePlayer] draws, and passes on touches and text to it. */
class GameView(context: Context, attrs: AttributeSet) : SurfaceView(context, attrs), SurfaceHolder.Callback {
    private val keyboard = context.getSystemService(InputMethodManager::class.java)

    var player: GamePlayer? = null
        set(value) {
            if (field === value) return
            swipes.cancel()
            field?.setSurface(null)
            field = value
            isTyping = false
            if (hasSurface) value?.setSurface(holder.surface)
        }

    /** Whether a [VirtualMouse] is in use, which stays where it is when a touch ends. */
    var hasMouse = false
        set(value) {
            field = value
            if (!value) player?.onMouse(MouseAction.LEAVE)
        }

    /**
     * The width of the part at each side that only shows the background of the game. Touches that begin there are ignored, since
     * they are mostly from holding the phone.
     */
    var sides = 0

    /** The game wants the mouse pointer to look different, for example like a hand over something to click on. */
    var onPointerIconChange: () -> Unit = {}

    /** Whether the player types something into the game, with a keyboard on the screen. */
    var isTyping = false
        set(value) {
            if (field == value) return
            field = value
            if (value) {
                requestFocus()
                keyboard.restartInput(this)
                keyboard.showSoftInput(this, 0)
            } else {
                player?.onComposingEnd()
                keyboard.hideSoftInputFromWindow(windowToken, 0)
            }
        }

    /** How many pictures per second to ask the screen for, or 0 to leave that to the phone. */
    var refreshRate = 0f
        set(value) {
            if (field == value) return
            field = value
            applyRefreshRate()
        }

    private var hasSurface = false
    private var hadKeyboard = false

    /** The finger that takes the place of the mouse. Others don't get in its way. */
    private var finger = MotionEvent.INVALID_POINTER_ID

    /** Another one that zooms the scene together with that. */
    private var secondFinger = MotionEvent.INVALID_POINTER_ID

    /** Where all of them are. */
    private val places = SparseArray<PointF>()

    /** Real touches and the virtual mouse both arrive here, already in surface pixels. */
    var recorder: FlowRecorder? = null
    private var pendingTap: (() -> Unit)? = null

    /** Whether the game thinks that the button of the mouse is down. While something is picked, that's only so once the finger has moved. */
    private var isPressed = false
    private val tapSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var touchX = 0f

    /** Lists and pages in the windows of the game can be moved like in other apps. */
    private val swipes = Swipes(this)

    /** Where the last touch was. If that has opened the keyboard, it's where the text goes. */
    private var touchY = 0f

    init {
        holder.addCallback(this)
        isFocusable = true
        isFocusableInTouchMode = true
    }

    /** Has the keyboard forget what it was composing. */
    fun restartTyping() {
        if (isTyping) keyboard.restartInput(this)
    }

    /**
     * Moves up as far as it takes to see what is typed, while a keyboard covers this many pixels at the bottom. The game
     * keeps its size.
     */
    fun onKeyboardChange(height: Int) {
        val limit = this.height - height - TEXT_HEIGHT * resources.displayMetrics.density
        // It can also be there for something else in the app
        translationY = if (height == 0 || !isTyping) 0f else (limit - touchY).coerceIn(-height.toFloat(), 0f)
        // The player can close it without the game knowing.
        if (height == 0 && hadKeyboard) isTyping = false
        hadKeyboard = height > 0
    }

    override fun surfaceCreated(holder: SurfaceHolder) {}

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        ErrorReport.note("game shown at $width x $height")
        if (hasSurface) {
            player?.onResized()
        } else {
            hasSurface = true
            applyRefreshRate()
            player?.setSurface(holder.surface)
        }
    }

    private fun applyRefreshRate() {
        if (hasSurface && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            holder.surface.setFrameRate(refreshRate, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        hasSurface = false
        player?.setSurface(null)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val player = player ?: return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            finger = MotionEvent.INVALID_POINTER_ID
            secondFinger = MotionEvent.INVALID_POINTER_ID
        }
        places.clear()
        for (i in 0 until event.pointerCount) places.put(event.getPointerId(i), PointF(event.getX(i), event.getY(i)))
        if (secondFinger == MotionEvent.INVALID_POINTER_ID) touch(player, event) else zoom(player, event)
        // What has gone up is still a part of its event
        if (event.actionMasked == MotionEvent.ACTION_POINTER_UP) places.remove(event.getPointerId(event.actionIndex))
        return true
    }

    private fun touch(player: GamePlayer, event: MotionEvent) {
        val action = event.actionMasked
        val isNew = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN
        if (isNew && finger == MotionEvent.INVALID_POINTER_ID && isOnGame(event.getX(event.actionIndex))) {
            pendingTap = null
            finger = event.getPointerId(event.actionIndex)
            touchX = event.getX(event.actionIndex)
            touchY = event.getY(event.actionIndex)
            // That can also end the last touch
            if (swipes.down(event, touchX, touchY)) return
            pendingTap = recorder?.down(player, touchX, touchY)
            if (recorder?.pickOnly != true) press()
            return
        }
        val index = event.findPointerIndex(finger)
        if (index < 0) return
        val x = event.getX(index)
        val y = event.getY(index)
        val distance = kotlin.math.hypot(x - touchX, y - touchY)
        if (event.pointerCount > 1 || distance > tapSlop) pendingTap = null
        when (action) {
            MotionEvent.ACTION_POINTER_DOWN -> beginZoom(event.getPointerId(event.actionIndex))
            MotionEvent.ACTION_MOVE -> {
                if (swipes.move(event, x, y)) return
                // Something that's picked must not be clicked on, but the way there can be to move the base
                if (!isPressed && distance > tapSlop * 2) press()
                if (isPressed) player.onMouse(MouseAction.MOVE, x, y)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> if (index == event.actionIndex) {
                finger = MotionEvent.INVALID_POINTER_ID
                if (!swipes.up(event, x, y)) endPress(x, y)
                pendingTap?.invoke()
                pendingTap = null
            }
            MotionEvent.ACTION_CANCEL -> {
                finger = MotionEvent.INVALID_POINTER_ID
                pendingTap = null
                swipes.cancel()
                cancelPress()
            }
        }
    }

    /** Two fingers zoom the scene. In windows, only the first one counts. */
    private fun beginZoom(second: Int) {
        val first = finger
        val (x, y) = places[second]
        if (isOnGame(x)) swipes.whenOnScene(x, y) {
            // They can have gone up by now
            if (finger == first && secondFinger == MotionEvent.INVALID_POINTER_ID && places[first] != null && places[second] != null) {
                swipes.cancel()
                if (!isPressed) press()
                secondFinger = second
                val (x1, y1) = places[first]
                val (x2, y2) = places[second]
                player?.onPinch(x1, y1, x2, y2)
            }
        }
    }

    private fun zoom(player: GamePlayer, event: MotionEvent) {
        val (x1, y1) = places[finger] ?: return
        val (x2, y2) = places[secondFinger] ?: return
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> player.onPinch(x1, y1, x2, y2)
            MotionEvent.ACTION_POINTER_UP -> {
                val lifted = event.getPointerId(event.actionIndex)
                if (lifted != finger && lifted != secondFinger) return
                player.onPinchEnd(x1, y1, x2, y2, lifted == finger)
                // The scene goes on following the other one
                if (lifted == finger) finger = secondFinger
                secondFinger = MotionEvent.INVALID_POINTER_ID
            }
            MotionEvent.ACTION_CANCEL -> {
                finger = MotionEvent.INVALID_POINTER_ID
                secondFinger = MotionEvent.INVALID_POINTER_ID
                cancelPress()
            }
        }
    }

    private fun press() {
        isPressed = true
        player?.onMouse(MouseAction.DOWN, touchX, touchY)
    }

    /** The finger has gone up here. */
    fun endPress(x: Float, y: Float) {
        if (!isPressed) return
        isPressed = false
        player?.onMouse(MouseAction.UP, x, y)
        if (!hasMouse) player?.onMouse(MouseAction.LEAVE)
    }

    /** Lets go outside of everything, so that nothing is clicked. */
    fun cancelPress() {
        if (!isPressed) return
        isPressed = false
        player?.onMouse(MouseAction.UP, OUTSIDE, OUTSIDE)
        player?.onMouse(MouseAction.LEAVE)
    }

    private fun isOnGame(x: Float) = x >= sides && x < width - sides

    /** Clicks somewhere on its own, given in pixels of the surface. */
    fun click(x: Float, y: Float) {
        val player = player ?: return
        player.onMouse(MouseAction.MOVE, x, y)
        player.onMouse(MouseAction.DOWN, x, y)
        postDelayed({
            player.onMouse(MouseAction.UP, x, y)
            if (!hasMouse) player.onMouse(MouseAction.LEAVE)
        }, CLICK_TIME)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        val player = player ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> player.onMouse(MouseAction.MOVE, event.x, event.y)
            MotionEvent.ACTION_SCROLL -> player.onMouse(MouseAction.WHEEL, y = event.getAxisValue(MotionEvent.AXIS_VSCROLL))
            else -> return super.onGenericMotionEvent(event)
        }
        return true
    }

    override fun setPointerIcon(pointerIcon: PointerIcon?) {
        super.setPointerIcon(pointerIcon)
        onPointerIconChange()
    }

    override fun onCheckIsTextEditor() = isTyping

    override fun onCreateInputConnection(info: EditorInfo): InputConnection? {
        if (!isTyping) return null
        info.inputType = InputType.TYPE_CLASS_TEXT
        info.imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        return Input()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!isTyping || event.isSystem) return super.onKeyDown(keyCode, event)
        if (event.unicodeChar >= ' '.code) player?.onText(event.unicodeChar.toChar().toString()) else player?.onKey(keyCode)
        return true
    }

    /** The game has the text itself, so this only passes on what changes. */
    private inner class Input : BaseInputConnection(this, false) {
        override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean {
            player?.onComposing(text.toString())
            return true
        }

        override fun finishComposingText(): Boolean {
            player?.onComposingEnd()
            return true
        }

        override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
            player?.onText(text.toString())
            return true
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            repeat(beforeLength) { player?.onKey(KeyEvent.KEYCODE_DEL) }
            repeat(afterLength) { player?.onKey(KeyEvent.KEYCODE_FORWARD_DEL) }
            return true
        }

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            if (event.action == KeyEvent.ACTION_DOWN) onKeyDown(event.keyCode, event)
            return true
        }

        override fun performEditorAction(actionCode: Int): Boolean {
            player?.onKey(KeyEvent.KEYCODE_ENTER)
            isTyping = false
            return true
        }
    }

    private companion object {
        const val OUTSIDE = -10_000f

        /** Long enough for the game to notice that the button is down, even if it only checks once per frame. */
        const val CLICK_TIME = 60L

        /** How much room there has to be between the keyboard and the last touch, in dp. */
        const val TEXT_HEIGHT = 40
    }
}
