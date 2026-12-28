package com.redwar.flashbrowser

import android.app.ActivityManager
import android.os.SystemClock
import android.widget.TextView
import androidx.core.view.isVisible
import kotlin.math.roundToLong

/** How well the game runs. All times are in milliseconds. */
class Figures(
    /** When this was, by any clock. */
    val time: Double,
    /** How many pictures the screen has shown. There can be several of each of the game's frames. */
    val pictures: Long,
    /** How long it took to draw all of those, unless that's part of the next one. */
    val drawingTime: Double?,
    val frames: Long,
    /** How long all of those have taken. */
    val frameTime: Double,
    /** How many of them the game wants to have per second. */
    val frameRate: Double,
    /** How long the last touch took to have an effect. */
    val reactionTime: Long?,
    val memory: Long,
    /** How long the server takes to answer. */
    val latency: Long?,
    /** Since when the game has been busy. */
    val busyTime: Long = 0,
)

/**
 * Shows how well the game runs on top of it, and updates that once per second.
 *
 * Calls [measure] for that, which answers right away or once the game isn't busy any more.
 */
class PerformanceMonitor(private val view: TextView, private val measure: (onMeasured: (Figures?) -> Unit) -> Unit) {
    private val context = view.context
    private val system = context.getSystemService(ActivityManager::class.java)

    /** The figures that the next ones are compared with. */
    private var last: Figures? = null
    private var answeredAt = 0L

    var isRunning = false
        set(value) {
            if (field == value) return
            field = value
            view.isVisible = false
            view.removeCallbacks(update)
            last = null
            answeredAt = SystemClock.elapsedRealtime()
            if (value) view.post(update)
        }

    /** For the error report. */
    val summary get() = if (view.isVisible) view.text.replace(Regex("\\s+"), " ") else "unknown"

    private val update = object : Runnable {
        override fun run() {
            measure { figures ->
                answeredAt = SystemClock.elapsedRealtime()
                if (isRunning && figures != null) onMeasured(figures)
            }
            val silence = SystemClock.elapsedRealtime() - answeredAt
            if (silence > MAX_SILENCE) showBusy(silence, last?.latency)
            view.postDelayed(this, INTERVAL)
        }
    }

    private fun onMeasured(figures: Figures) {
        if (figures.busyTime > MAX_SILENCE) return showBusy(figures.busyTime, figures.latency)
        val last = last
        // Several answers come in at once after a page was busy.
        if (last != null && figures.time - last.time in 0.0..INTERVAL / 2.0) return
        this.last = figures
        // The time starts over with a new page.
        if (last == null || figures.time < last.time) return
        val seconds = (figures.time - last.time) / 1_000
        val pictures = figures.pictures - last.pictures
        val frames = figures.frames - last.frames
        val drawingTime = figures.drawingTime?.minus(last.drawingTime ?: 0.0)
        val text = context.getString(
            R.string.performance,
            pictures / seconds,
            frames / seconds,
            figures.frameRate,
            describe(((figures.frameTime - last.frameTime) / frames.coerceAtLeast(1)).roundToLong()),
            describe(drawingTime?.div(pictures.coerceAtLeast(1))?.roundToLong()),
            describe(figures.reactionTime),
            figures.memory shr 20,
            freeMemory(),
            describe(figures.latency),
        )
        show(text)
    }

    private fun showBusy(milliseconds: Long, latency: Long?) =
        show(context.getString(R.string.performance_busy, milliseconds / 1_000, freeMemory(), describe(latency)))

    private fun show(text: String) {
        view.text = text
        view.isVisible = true
    }

    private fun describe(milliseconds: Long?) =
        if (milliseconds == null) "--" else context.getString(R.string.milliseconds, milliseconds)

    /** What is left for all apps, in gigabytes. */
    private fun freeMemory() =
        ActivityManager.MemoryInfo().also(system::getMemoryInfo).availMem / (1 shl 30).toDouble()

    private companion object {
        const val INTERVAL = 1_000L

        /** How long the game can take to answer before it counts as busy. */
        const val MAX_SILENCE = 2_500L
    }
}
