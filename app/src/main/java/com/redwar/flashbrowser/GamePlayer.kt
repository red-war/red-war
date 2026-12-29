package com.redwar.flashbrowser

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import android.graphics.fonts.Font
import android.graphics.fonts.SystemFonts
import android.net.Uri
import android.net.http.HttpResponseCache
import android.os.Build
import android.os.Process
import android.view.Surface
import android.webkit.CookieManager
import androidx.annotation.Keep
import androidx.core.content.edit
import com.redwar.core.Downloads
import com.redwar.core.Game
import com.redwar.core.GameFiles
import com.redwar.core.MouseAction
import com.redwar.core.Question
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.thread
import kotlin.concurrent.write

/**
 * Runs the game with Ruffle as a native library, which is several times faster than in a web page. Its source is in the
 * project's folder `native`.
 *
 * The game has a thread of its own. The library calls [Host] and the private methods here from that and other threads.
 */
class GamePlayer(private val view: GameView, movie: Movie, userAgent: String, private val host: Host) : Game() {
    /** What a page tells about its Flash content. */
    class Movie(
        val url: String,
        val variables: String,
        /** The name of the content's element. */
        val name: String,
        val page: String,
        val width: Int,
        val height: Int,
    )

    interface Host {
        /** Runs JavaScript, and waits for its result in JSON. */
        fun callPage(function: String, args: String): String?
        fun onCallbackAvailable(name: String)
        fun navigate(url: String, target: String, body: String?)
        fun setKeyboardVisible(visible: Boolean)

        /** What's typed from now on goes somewhere else, so the keyboard must not add to what it was composing. */
        fun restartTyping()

        /** The type is a constant of [android.view.PointerIcon]. */
        fun setCursor(type: Int)
        fun onConnectionChange(connected: Boolean)

        /** The game's thread has ended, either because the app wanted that or with an error. */
        fun onEnded(error: String?)
    }

    class Stats(values: LongArray) {
        val pictures = values[0]
        val drawingTime = values[1]
        val frames = values[2]
        val frameTime = values[3]
        val frameRate = values[4]
        val reactionTime = values[5]
        val busyTime = values[6]
        val latency = values[7]
    }

    override val width get() = view.width
    override val height get() = view.height
    override val hasMouse get() = view.hasMouse

    private val clipboard = view.context.getSystemService(ClipboardManager::class.java)
    private val downloads: Downloads

    /** Keeps the game from going away during a call to it. */
    private val lock = ReentrantReadWriteLock()
    private var handle = 0L

    /** Open once the game's thread has ended. */
    private val ended = CountDownLatch(1)

    init {
        val context = view.context
        val page = Uri.parse(movie.page)
        val files = GameFiles(
            File(context.cacheDir, "files"),
            File(context.cacheDir, "game"),
            page.host.orEmpty(),
            SavedMemory(context.getSharedPreferences("game_files", Context.MODE_PRIVATE)),
        )
        downloads = Downloads(files, userAgent, page.run { "$scheme://$authority/" }, Receiver())
        val fonts = findFonts()
        val folder = File(context.filesDir, "game").apply { mkdirs() }
        // By default, only 5 connections are kept for further requests. This has no effect after the first request.
        System.setProperty("http.maxConnections", "${Downloads.MOST}")
        if (HttpResponseCache.getInstalled() == null) {
            HttpResponseCache.install(File(context.cacheDir, "http"), MAX_CACHE)
        }
        thread(isDaemon = true, name = "tidying", priority = Thread.MIN_PRIORITY) {
            Thread.sleep(TIDYING_DELAY)
            files.tidyUp(System.currentTimeMillis())
        }
        val texts = arrayOf(
            movie.url, movie.variables, movie.name, movie.page, folder.path, sort(fonts, 400), sort(fonts, 700),
            File(context.cacheDir, "unpacked").path,
        )
        handle = create(texts, movie.width, movie.height)
    }

    /** Does nothing if the game has ended. */
    private inline fun <T> withHandle(action: (Long) -> T): T? = lock.read { if (handle == 0L) null else action(handle) }

    fun setSurface(surface: Surface?) = withHandle { setSurface(it, surface) }
    fun onResized() = withHandle { onResized(it) }

    /** Leaves some room at each side of the surface, in pixels, where there's nothing but the background of the game. */
    fun setSides(width: Int) = withHandle { setSides(it, width) }

    /** How much larger than usual to show the game. */
    fun setScale(scale: Double) = withHandle { setScale(it, scale) }

    /** Reserves some room below the game, in its own pixels. */
    fun setFooter(width: Float, height: Float) = withHandle { setFooter(it, width, height) }
    fun setInBackground(inBackground: Boolean) = withHandle { setInBackground(it, inBackground) }

    /** The system is about to run out of memory. The game stops for a moment to give back what it can do without. */
    fun onLowMemory() = withHandle { onLowMemory(it) }

    /** Whether to have [DetailLog] know how well the game runs. */
    fun setDetailed(detailed: Boolean) = withHandle { setDetailed(it, detailed) }

    /** Whether to also show what moves on its way from one of the game's frames to the next. */
    fun setSmooth(smooth: Boolean) = withHandle { setSmooth(it, smooth) }

    /**
     * Lets two fingers zoom scenes, with a selector for each kind of them that finds something that's only there along with it. The menus
     * that come up in them don't get any smaller.
     */
    fun setZoomable(scenes: List<String>, menus: String) = withHandle { setZoomable(it, scenes.joinToString("\n"), menus) }

    /** Whether a flow runs. All scenes have their usual size then, and the game goes on as usual even in the background. */
    fun setWorking(working: Boolean) = withHandle {
        setZoomPaused(it, working)
        setWorking(it, working)
    }

    override fun onMouse(action: MouseAction, x: Float, y: Float) {
        if (action != MouseAction.MOVE) DetailLog.note("mouse $action at ${x.toInt()}, ${y.toInt()}")
        withHandle { onMouse(it, action.ordinal, x, y) }
    }

    /** There are two fingers now, with the one first that the game takes for the mouse. The other one only counts where it can zoom. */
    fun onPinch(x1: Float, y1: Float, x2: Float, y2: Float) = withHandle { onPinch(it, x1, y1, x2, y2) }

    /** One of them has gone up. From now on, the game takes the other one for the mouse. */
    fun onPinchEnd(x1: Float, y1: Float, x2: Float, y2: Float, isFirstUp: Boolean) =
        withHandle { onPinchEnd(it, x1, y1, x2, y2, isFirstUp) }
    fun onText(text: String) = withHandle { onText(it, text) }

    /** Text that the keyboard could still replace, for example with Chinese characters. */
    fun onComposing(text: String) = withHandle { onComposing(it, text) }

    /** The keyboard leaves that text as it is. */
    fun onComposingEnd() = withHandle { onComposingEnd(it) }
    fun onKey(code: Int) = withHandle { onKey(it, code) }

    /** Calls a function of the game with arguments from a JSON array. */
    fun call(name: String, args: String) = withHandle { call(it, name, args) }
    fun getStats() = withHandle { getStats(it) }?.let(::Stats)

    override fun send(id: Long, question: Question) = null != withHandle { handle ->
        when (question) {
            is Question.At -> inspect(handle, id, question.x, question.y)
            is Question.Record -> record(handle, id, question.x, question.y)
            is Question.Find -> find(handle, id, question.selector, question.keys)
            is Question.Outline -> outline(handle, id, question.selector, question.depth)
            is Question.Click -> click(handle, id, question.selector)
            is Question.Press -> press(handle, id, question.selector)
            is Question.Tap -> tap(handle, id, question.x, question.y, question.width, question.height)
            is Question.Fill -> fill(handle, id, question.selector, question.text)
            is Question.Hurry -> hurry(handle, id, question.texts.joinToString("\n"))
        }
    }

    override fun cancelClicks(through: Long) {
        withHandle { cancelClicks(it, through) }
    }

    external override fun selectorError(selector: String): String?

    /** The game saves its data and ends in the background. */
    fun close() {
        lock.write {
            if (handle != 0L) destroy(handle)
            handle = 0
        }
        downloads.close()
    }

    /** Waits for the game to end after [close], but not for long. It could be busy. */
    fun awaitEnd() = ended.await(MAX_END_TIME, TimeUnit.MILLISECONDS)

    @Keep
    private fun note(event: String) = ErrorReport.note(event)

    @Keep
    private fun onDetails(text: String) {
        DetailLog.note(text)
        if (!DetailLog.isRecording) setDetailed(false)
    }

    @Keep
    private fun callPage(function: String, args: String) = host.callPage(function, args)

    @Keep
    private fun onCallbackAvailable(name: String) = host.onCallbackAvailable(name)

    @Keep
    private fun navigate(url: String, target: String, body: String?) = host.navigate(url, target, body)

    @Keep
    private fun setKeyboardVisible(visible: Boolean) = host.setKeyboardVisible(visible)

    @Keep
    private fun restartTyping() = host.restartTyping()

    @Keep
    private fun setCursor(type: Int) = host.setCursor(type)

    @Keep
    private fun onConnectionChange(connected: Boolean) = host.onConnectionChange(connected)

    @Keep
    private fun onEnded(error: String?) {
        ended.countDown()
        endQuestions()
        host.onEnded(error)
    }

    @Keep
    private fun getClipboard() = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()

    @Keep
    private fun setClipboard(text: String) = clipboard.setPrimaryClip(ClipData.newPlainText(null, text))

    @Keep
    private fun fetch(id: Long, url: String, method: String, headers: Array<String>, body: ByteArray?, type: String?) {
        DetailLog.note("download $id: ${url.substringBefore('?')}")
        downloads.start(Downloads.Request(id, url, method, headers.asList(), body, type))
    }

    private inner class Receiver : Downloads.Receiver {
        override fun cookiesFor(url: String): String? = CookieManager.getInstance().getCookie(url)

        override fun note(event: String) = ErrorReport.note(event)

        override fun onResponse(id: Long, status: Int, url: String, type: String?, length: Long, isRedirected: Boolean) {
            DetailLog.note("download $id: status $status, $length bytes")
            withHandle { onResponse(it, id, status, url, type, length, isRedirected) }
        }

        override fun onData(id: Long, data: ByteArray, length: Int) = withHandle { onData(it, id, data, length) } == true

        override fun onFetchEnd(id: Long, error: String?) {
            DetailLog.note("download $id: ${error ?: "done"}")
            withHandle { onFetchEnd(it, id, error) }
        }
    }

    /** What [GameFiles] has to remember. */
    private class SavedMemory(private val prefs: SharedPreferences) : GameFiles.Memory {
        override val version get() = prefs.getString("version", null).orEmpty()
        override val since get() = prefs.getLong("since", 0)
        override fun save(version: String, since: Long) = prefs.edit { putString("version", version).putLong("since", since) }
    }

    private external fun create(texts: Array<String>, width: Int, height: Int): Long

    private external fun destroy(handle: Long)
    private external fun setSurface(handle: Long, surface: Surface?)
    private external fun onResized(handle: Long)
    private external fun setSides(handle: Long, width: Int)
    private external fun setScale(handle: Long, scale: Double)
    private external fun setFooter(handle: Long, width: Float, height: Float)
    private external fun setInBackground(handle: Long, inBackground: Boolean)
    private external fun setWorking(handle: Long, working: Boolean)
    private external fun onLowMemory(handle: Long)
    private external fun setDetailed(handle: Long, detailed: Boolean)
    private external fun setSmooth(handle: Long, smooth: Boolean)
    private external fun setZoomable(handle: Long, scenes: String, menus: String)
    private external fun setZoomPaused(handle: Long, paused: Boolean)
    private external fun onMouse(handle: Long, action: Int, x: Float, y: Float)
    private external fun onPinch(handle: Long, x1: Float, y1: Float, x2: Float, y2: Float)
    private external fun onPinchEnd(handle: Long, x1: Float, y1: Float, x2: Float, y2: Float, isFirstUp: Boolean)
    private external fun onText(handle: Long, text: String)
    private external fun onComposing(handle: Long, text: String)
    private external fun onComposingEnd(handle: Long)
    private external fun onKey(handle: Long, code: Int)
    private external fun call(handle: Long, name: String, args: String)
    private external fun getStats(handle: Long): LongArray
    private external fun inspect(handle: Long, id: Long, x: Float, y: Float)
    private external fun fill(handle: Long, id: Long, selector: String, text: String)
    private external fun hurry(handle: Long, id: Long, texts: String)
    private external fun find(handle: Long, id: Long, selector: String, keys: String)
    private external fun outline(handle: Long, id: Long, selector: String, depth: Int)
    private external fun click(handle: Long, id: Long, selector: String)
    private external fun record(handle: Long, id: Long, x: Float, y: Float)
    private external fun press(handle: Long, id: Long, selector: String)
    private external fun tap(handle: Long, id: Long, x: Int, y: Int, width: Int, height: Int)
    private external fun cancelClicks(handle: Long, through: Long)

    private external fun onResponse(
        handle: Long, id: Long, status: Int, url: String, contentType: String?, length: Long, redirected: Boolean,
    )

    private external fun onData(handle: Long, id: Long, data: ByteArray, length: Int): Boolean
    private external fun onFetchEnd(handle: Long, id: Long, error: String?)

    companion object {
        /** Only for what isn't a file of the game, such as the pictures of friends. */
        private const val MAX_CACHE = 20L shl 20
        private const val TIDYING_DELAY = 120_000L
        private const val MAX_END_TIME = 1_000L

        /** The library is only there for processors with 64 bits. */
        val isSupported by lazy {
            Process.is64Bit() && try {
                System.loadLibrary("player")
                true
            } catch (e: UnsatisfiedLinkError) {
                ErrorReport.note("no native player: $e")
                false
            }
        }

        /** Those that the system has without serifs for Chinese. Some phones say that even about fonts that only have Latin letters. */
        private fun findFonts(): List<Font> {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return emptyList()
            return SystemFonts.getAvailableFonts().filter { font ->
                val locales = font.localeList
                val name = font.file?.name
                name != null && "Serif" !in name &&
                    (0 until locales.size()).any { locales[it].toLanguageTag().startsWith("zh-Hans") }
            }
        }

        /** Lists where they are, with those first that are closest to this weight. The library takes the first one that has what it needs. */
        private fun sort(fonts: List<Font>, weight: Int): String {
            val usual = listOf("2 /system/fonts/NotoSansCJK-Regular.ttc", "0 /system/fonts/DroidSansFallback.ttf")
            if (fonts.isEmpty()) return usual.joinToString("\n")
            val places = fonts.sortedBy { kotlin.math.abs(it.style.weight - weight) }.map { "${it.ttcIndex} ${it.file}" }
            return (places + usual).distinct().joinToString("\n")
        }
    }
}
