package com.redwar.flashbrowser

import android.app.Activity
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.ParcelFileDescriptor.AutoCloseOutputStream
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.MotionEvent.PointerCoords
import android.view.MotionEvent.PointerProperties
import com.redwar.core.FlowLibrary
import com.redwar.core.FlowProgram
import com.redwar.core.FlowRecorder
import com.redwar.core.FlowRunner
import com.redwar.core.Question
import com.redwar.flashbrowser.databinding.ActivityMainBinding
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lets a computer look at the stage of the running game, for example with
 * `adb shell content read --uri content://com.redwar.flashbrowser.ask/find/%23bHero/_type`. Only test versions of the app have this.
 */
class AskProvider : ContentProvider(), Application.ActivityLifecycleCallbacks {
    private var activity: MainActivity? = null

    /** The activity has no need to hand it out otherwise. */
    private val binding: ActivityMainBinding?
        get() {
            val field = MainActivity::class.java.getDeclaredField("binding").apply { isAccessible = true }
            return activity?.let { field.get(it) as ActivityMainBinding }
        }
    private val player get() = binding?.game?.player

    override fun onCreate(): Boolean {
        (context!!.applicationContext as Application).registerActivityLifecycleCallbacks(this)
        return true
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val parts = uri.pathSegments
        val answer = when (parts[0]) {
            "at" -> player?.ask(Question.At(parts[1].toFloat(), parts[2].toFloat()))
            "find" -> player?.find(parts[1], *parts.drop(2).toTypedArray())
            "outline" -> player?.ask(Question.Outline(parts[2], parts[1].toInt()))
            "click" -> player?.ask(Question.Click(parts[1]))
            "record" -> CompletableFuture.completedFuture(recordAll(parts[1].toInt()))
            "touch" -> CompletableFuture.completedFuture(touch(parts[1].toLong(), parts.drop(2)))
            "flows" -> CompletableFuture.completedFuture(controlFlows(parts[1], parts.getOrNull(2), parts.getOrNull(3)))
            else -> throw IllegalArgumentException("$uri")
        }
        val text = answer?.get(TIMEOUT, TimeUnit.SECONDS) ?: "the game isn't running"
        return openPipeHelper(uri, "text/plain", null, text) { output, _, _, _, _ ->
            AutoCloseOutputStream(output).use { it.write(text.toByteArray()) }
        }
    }

    /** What a recording would have for a tap on each of the points of a grid. There's a line for everything that has another result. */
    private fun recordAll(step: Int): String {
        val view = binding?.game ?: return "there's no activity"
        val player = view.player ?: return "the game isn't running"
        val lines = LinkedHashMap<String, JSONObject>()
        for (y in step / 2 until view.height step step) for (x in view.sides + step / 2 until view.width - view.sides step step) {
            val answers = listOf(Question.Record(x.toFloat(), y.toFloat()), Question.At(x.toFloat(), y.toFloat())).map(player::ask)
            val (choices, element) = answers.map { it.get(TIMEOUT, TimeUnit.SECONDS) }
            val tap = FlowRecorder.read(choices, element)
            val line = lines.getOrPut(tap.choices.firstOrNull()?.selector ?: "none") {
                JSONObject().put("name", tap.name).put("x", x).put("y", y).put("rect", choices?.let { JSONObject(it).optJSONArray("rect") })
                    .put("choices", JSONArray(tap.choices.map { "${it.selector} | ${it.count}${it.rule}" }))
            }
            line.put("points", line.optInt("points") + 1)
        }
        return lines.values.joinToString("\n")
    }

    /** Moves one or two fingers over the screen for as many milliseconds. Each path is like `100,200-300,200`. */
    private fun touch(time: Long, paths: List<String>): String {
        val window = (activity ?: return "there's no activity").window.decorView
        val fingers = paths.map { path -> path.split('-').map { point -> point.split(',').map(String::toFloat) } }
        val start = SystemClock.uptimeMillis()
        fun send(action: Int, count: Int, progress: Float) = window.post {
            val properties = Array(count) { i -> PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER } }
            val coords = Array(count) { i ->
                val (from, to) = fingers[i]
                PointerCoords().apply {
                    x = from[0] + (to[0] - from[0]) * progress
                    y = from[1] + (to[1] - from[1]) * progress
                    pressure = 1f
                    size = 1f
                }
            }
            val touchscreen = InputDevice.SOURCE_TOUCHSCREEN
            val now = SystemClock.uptimeMillis()
            val event = MotionEvent.obtain(start, now, action, count, properties, coords, 0, 0, 1f, 1f, 0, 0, touchscreen, 0)
            window.dispatchTouchEvent(event)
            event.recycle()
        }
        val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
        send(MotionEvent.ACTION_DOWN, 1, 0f)
        if (fingers.size > 1) {
            Thread.sleep(40)
            send(MotionEvent.ACTION_POINTER_DOWN or second, 2, 0f)
        }
        Thread.sleep(60)
        val begin = SystemClock.uptimeMillis()
        while (true) {
            val progress = ((SystemClock.uptimeMillis() - begin) / time.toFloat()).coerceAtMost(1f)
            send(MotionEvent.ACTION_MOVE, fingers.size, progress)
            if (progress == 1f) break
            Thread.sleep(8)
        }
        Thread.sleep(60)
        if (fingers.size > 1) send(MotionEvent.ACTION_POINTER_UP or second, 2, 1f)
        send(MotionEvent.ACTION_UP, 1, 1f)
        return "done"
    }

    /**
     * Checks all flows, or runs the default preset or a single flow of the library, with arguments such as `a=1;b=2`. That's always only
     * a trial.
     */
    private fun controlFlows(command: String, path: String?, args: String?): String {
        val view = binding?.automation ?: return "there's no activity"
        val library = view.library
        val selectorError = (player ?: return "the game isn't running")::selectorError
        fun compile(path: String) = FlowProgram.compile(path, library::load, selectorError)
        when (command) {
            "check" -> return library.paths.joinToString("\n") { path ->
                try {
                    "$path: ${compile(path).steps.size} steps"
                } catch (e: FlowProgram.Error) {
                    "$path: ${e.message}"
                }
            }
            "trial" -> {
                val values = args.orEmpty().split(';').filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
                val tasks = if (path == null) library.loadPreset(FlowLibrary.DEFAULT).tasks(::compile)
                    else listOf(FlowRunner.Task(compile(path), values))
                view.post { view.run(tasks, isTrial = true) }
            }
            "stop" -> view.post { view.interrupt() }
        }
        return "${if (view.isRunning) "running" else "at rest"}\n${view.report}"
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        if (activity is MainActivity) this.activity = activity
    }

    override fun onActivityDestroyed(activity: Activity) {
        if (activity === this.activity) this.activity = null
    }

    override fun onActivityStarted(activity: Activity) {}
    override fun onActivityResumed(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivityStopped(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}

    override fun getType(uri: Uri) = "text/plain"
    override fun query(uri: Uri, columns: Array<String>?, where: String?, args: Array<String>?, order: String?) = null
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun update(uri: Uri, values: ContentValues?, where: String?, args: Array<String>?) = 0
    override fun delete(uri: Uri, where: String?, args: Array<String>?) = 0

    private companion object {
        /** In seconds. A script can take a while. */
        const val TIMEOUT = 20L
    }
}
