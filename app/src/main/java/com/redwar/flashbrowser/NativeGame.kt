package com.redwar.flashbrowser

import android.app.ActivityManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PointerIcon
import android.view.View
import android.view.ViewGroup.LayoutParams
import android.view.ViewGroup.MarginLayoutParams
import android.webkit.WebView
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updateMargins
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.redwar.core.GameLink
import com.redwar.core.GamePage
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONObject

/**
 * Has a [GamePlayer] run the game that a page contains, in front of that page.
 *
 * The page stays open, because the game calls its functions and it calls those of the game. When it shows something of its
 * own, such as the list of servers, it takes the place of the game for that time.
 */
class NativeGame(private var web: WebView, private val view: GameView, private val listener: Listener) {
    interface Listener {
        /** The game asks for another page. */
        fun onNavigate(url: String, inNewWindow: Boolean, body: String?)

        /** The player wants to buy something on this page. It's made for computers, and needs at least this much room in its own pixels. */
        fun onPay(url: String, width: Int, height: Int)

        /** The same, but this page is made for phones. */
        fun onPayOnPhone(url: String)

        /** The page has the game now, and says this about the player. */
        fun onStart(info: GameLink.Info)
        fun onConnectionChange(connected: Boolean)

        /** The game has taken the place of its page, or the other way round. */
        fun onVisibilityChange(visible: Boolean)

        /** The game doesn't go on because of an error. */
        fun onCrash()
    }

    private val handler = Handler(Looper.getMainLooper())
    private var injection: ScriptHandler? = null

    /** Runs in the page, if this is enabled. */
    private var script: String? = null

    /** Whether the WebView runs the script for each page and passes on its messages. Otherwise, this does it itself. */
    private val isModern = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) &&
        WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)

    private var poll: Runnable? = null

    /** Old WebViews can't push messages. Keep at most one request outstanding, even if the page is busy. */
    private fun pollPage(page: WebView, script: String) = object : Runnable {
        override fun run() {
            if (poll !== this) return
            // The page could be another one than the one that it seems to be.
            page.evaluateJavascript("location.origin === '$ORIGIN' && (window.takeGameMessages ? takeGameMessages() : 0)") {
                if (poll !== this) return@evaluateJavascript
                when (it) {
                    null, "null", "false" -> {}
                    "0" -> page.evaluateJavascript(script, null)
                    else -> JSONArray(it).run { repeat(length()) { i -> onMessage(JSONObject(getString(i))) } }
                }
                if (poll === this) handler.postDelayed(this, POLL_INTERVAL)
            }
        }
    }

    private var memoryWatcher: Thread? = null

    @Volatile
    private var player: GamePlayer? = null
    private var startTime = 0L
    private var isCovered = false

    /** The functions of the game that its page can call. */
    private val callbacks = linkedSetOf<String>()

    private var scale = 1.0
    private var footer = 0f to 0f
    private var sides = 0
    private var isLetterboxed = false
    private var smooth = true
    private var isWorking = false

    /** The player that the page's game runs in, if it has started. */
    val current get() = player

    val isEnabled get() = script != null

    /** Whether the game has a connection to its server. */
    var isConnected = false
        private set

    /** How long ago the game has started, in milliseconds. */
    val age get() = SystemClock.elapsedRealtime() - startTime

    /** Whether the game goes on without its page for now. */
    var isPageLost = false
        private set

    init {
        listen()
    }

    private fun listen() {
        if (!isModern) return
        // Like the one in FlashSupport, this must never be removed again.
        WebViewCompat.addWebMessageListener(web, "nativeGame", setOf(ORIGIN)) { page, message, _, isMainFrame, _ ->
            if (isMainFrame && page === web && isEnabled) onMessage(JSONObject(message.data.orEmpty()))
        }
    }

    /**
     * Has to be called when the process of the page has ended. If the same page loads in this view, it takes the place of the
     * lost one.
     */
    fun onPageLost(replacement: WebView) {
        web = replacement
        injection = null
        isPageLost = true
        isCovered = false
        listen()
        updateView()
    }

    /** Has to be called when another page takes the place of the one with the game. */
    fun onPageStarted() {
        if (!isPageLost) close()
        if (!isModern) updatePoll()
    }

    private fun updatePoll() {
        poll?.let { handler.removeCallbacks(it) }
        poll = script?.let { pollPage(web, it).also { task -> handler.post(task) } }
    }

    /** Applies to pages loaded afterwards. */
    fun setEnabled(enabled: Boolean) {
        injection?.remove()
        injection = null
        script = if (enabled) GamePage.script else null
        if (!isModern) updatePoll()
        if (!enabled) return close()
        if (isModern) injection = WebViewCompat.addDocumentStartJavaScript(web, GamePage.script, setOf(ORIGIN))
    }

    private fun onMessage(content: JSONObject) {
        if (!isEnabled) return
        when (content.getString("type")) {
            "movie" -> {
                listener.onStart(GameLink.infoFrom(content.getString("variables")))
                if (isPageLost) onPageRestored() else start(content)
            }
            "call" -> player?.call(content.getString("name"), content.getString("args"))
            "covered" -> {
                isCovered = content.getBoolean("covered")
                updateView()
            }
            // Flows must never buy anything
            "pay" -> if (!isWorking) {
                if (content.has("phoneUrl")) listener.onPayOnPhone(content.getString("phoneUrl"))
                else listener.onPay(content.getString("url"), content.getInt("width"), content.getInt("height"))
            }
        }
    }

    private fun onPageRestored() {
        ErrorReport.note("the page is back")
        isPageLost = false
        callbacks.forEach(::offer)
    }

    /** Lets the page call this function of the game. */
    private fun offer(callback: String) =
        evaluate("window.onGameCallback && onGameCallback(${JSONObject.quote(callback)})")

    private fun start(content: JSONObject) {
        close()
        startTime = SystemClock.elapsedRealtime()
        val movie = GamePlayer.Movie(
            content.getString("url"),
            content.getString("variables"),
            content.getString("name"),
            content.getString("page"),
            content.getInt("width"),
            content.getInt("height"),
        )
        val host = Host()
        player = GamePlayer(view, movie, web.settings.userAgentString, host).also {
            host.player = it
            it.setSides(if (isLetterboxed) 0 else sides)
            it.setScale(scale)
            it.setFooter(footer.first, footer.second)
            it.setSmooth(smooth)
            if (DetailLog.isRecording) it.setDetailed(true)
            it.setZoomable(GamePage.ZOOMABLE, GamePage.MENU)
            it.setWorking(isWorking)
            view.player = it
            memoryWatcher = watchMemory(it)
        }
        updateView()
    }

    private fun watchMemory(game: GamePlayer) = thread(isDaemon = true, name = "memory", priority = Thread.MIN_PRIORITY) {
        val context = web.context.applicationContext
        val manager = context.getSystemService(ActivityManager::class.java)
        var round = 0
        var savedAt = -MEMORY_ROUNDS
        do {
            try {
                Thread.sleep(MAPPINGS_INTERVAL)
            } catch (_: InterruptedException) {
                return@thread
            }
            if (player !== game) return@thread
            ErrorReport.checkMappings()
            // Android doesn't tell apps on the screen about this any more, it just ends them at some point
            val memory = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
            if (memory.availMem < maxOf(memory.threshold * 2, SCARCE_MEMORY) && round - savedAt >= MEMORY_ROUNDS) {
                savedAt = round
                ErrorReport.note("only ${memory.availMem shr 20} MB available, saving memory")
                game.onLowMemory()
            }
            // The first time is soon after the start
            if (round++ % MEMORY_ROUNDS == MEMORY_ROUNDS / 5) ErrorReport.noteMemory(context)
        } while (player === game)
    }

    /** The game saves its data. */
    fun close() {
        memoryWatcher?.interrupt()
        memoryWatcher = null
        view.player = null
        player?.close()
        player = null
        callbacks.clear()
        isPageLost = false
        isCovered = false
        isConnected = false
        updateView()
    }

    /** Returns once the game has saved its data. */
    fun closeAndWait() {
        val player = player
        close()
        player?.awaitEnd()
    }

    private fun updateView() {
        view.isVisible = player != null && !isCovered
        listener.onVisibilityChange(view.isVisible)
    }

    /** Shows the game larger than usual, with 1 as the usual size. */
    fun setScale(scale: Float) {
        this.scale = scale.toDouble()
        player?.setScale(this.scale)
    }

    /**
     * Reserves some room at the bottom that the game doesn't know about, given in its own pixels. The game isn't shown larger
     * than what that is wide enough for.
     */
    fun setFooter(width: Float, height: Float) {
        footer = width to height
        player?.setFooter(width, height)
    }

    /** Whether to show as many pictures per second as the screen can, rather than just the game's own frames. */
    fun setSmooth(smooth: Boolean) {
        this.smooth = smooth
        player?.setSmooth(smooth)
    }

    /** Whether a flow runs, see [GamePlayer.setWorking]. */
    fun setWorking(working: Boolean) {
        if (isWorking == working) return
        isWorking = working
        player?.setWorking(working)
    }

    /** Whether to leave black bars at the sides, instead of having the game make use of that room. */
    fun setLetterboxed(letterboxed: Boolean) {
        isLetterboxed = letterboxed
        updateSize()
    }

    /**
     * Shows the background of the game in the padding of the view's parent too, which has this width at both sides. The game
     * itself stays out of there.
     */
    fun setSides(width: Int) {
        if (sides == width) return
        sides = width
        updateSize()
    }

    private fun updateSize() {
        val margin = if (isLetterboxed) 0 else sides
        player?.setSides(margin)
        view.sides = margin
        val parent = view.parent as View
        parent.post {
            view.updateLayoutParams<MarginLayoutParams> {
                val room = parent.width - 2 * sides
                width = if (isLetterboxed) minOf(room, parent.height * WIDTH / HEIGHT) else LayoutParams.MATCH_PARENT
                updateMargins(left = -margin, right = -margin)
            }
        }
    }

    /** A request from a game that has ended must not go to the page of the next one. */
    private fun evaluate(script: String, source: GamePlayer? = player, onResult: (String?) -> Unit = {}) = handler.post {
        if (source == null || source !== player || !isEnabled || isPageLost) onResult(null)
        else web.evaluateJavascript(script) { onResult(if (source === player) it else null) }
    }

    /** What the game calls, from its own thread. */
    private inner class Host : GamePlayer.Host {
        lateinit var player: GamePlayer

        /** Whether this still is the page's game. */
        private val isCurrent get() = this@NativeGame.player === player

        /** Flash Player treats the function as code, too, so it isn't always just a name. */
        override fun callPage(function: String, args: String): String? {
            val result = CompletableFuture<String?>()
            val script = "(() => { try { return ($function)(...$args) } catch (e) { console.warn(e); return null } })()"
            evaluate(script, player) { result.complete(it) }
            return try {
                result.get(PAGE_TIMEOUT, TimeUnit.SECONDS)
            } catch (_: TimeoutException) {
                ErrorReport.note("the page takes too long to answer")
                null
            }
        }

        override fun onCallbackAvailable(name: String) = onView {
            callbacks += name
            offer(name)
        }

        override fun navigate(url: String, target: String, body: String?) {
            if (url.startsWith("javascript:")) {
                evaluate(Uri.decode(url.removePrefix("javascript:")), player)
            } else {
                val inNewWindow = target !in setOf("_self", "_top", "_parent")
                onView { listener.onNavigate(url, inNewWindow, body) }
            }
        }

        override fun setKeyboardVisible(visible: Boolean) = onView { view.isTyping = visible }

        override fun restartTyping() = onView { view.restartTyping() }

        override fun setCursor(type: Int) = onView { view.pointerIcon = PointerIcon.getSystemIcon(view.context, type) }

        override fun onConnectionChange(connected: Boolean) = onView {
            isConnected = connected
            listener.onConnectionChange(connected)
        }

        override fun onEnded(error: String?) {
            if (error == null) return
            ErrorReport.note("the game has crashed: $error")
            onView {
                close()
                listener.onCrash()
            }
        }

        private fun onView(action: () -> Unit) {
            handler.post { if (isCurrent) action() }
        }
    }

    companion object {
        private const val ORIGIN = GameLink.ORIGIN

        /** The game's original size. */
        private const val WIDTH = 950
        private const val HEIGHT = 730

        /** How long the game waits for its page, in seconds. */
        private const val PAGE_TIMEOUT = 10L
        private const val MAPPINGS_INTERVAL = 10_000L

        /** With less than this available, the system can end apps at any time. */
        private const val SCARCE_MEMORY = 500L shl 20

        /** After how many of these to note what the memory is for. That's five minutes. */
        private const val MEMORY_ROUNDS = 30
        private const val POLL_INTERVAL = 200L
    }
}
