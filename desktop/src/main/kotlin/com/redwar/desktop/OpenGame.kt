package com.redwar.desktop

import com.redwar.core.Account
import com.redwar.core.Clicker
import com.redwar.core.Downloads
import com.redwar.core.FlowLibrary
import com.redwar.core.FlowProgram
import com.redwar.core.FlowRecorder
import com.redwar.core.FlowRunner
import com.redwar.core.Game
import com.redwar.core.GameLink
import com.redwar.core.GamePage
import com.redwar.core.MouseAction
import com.redwar.core.Question
import org.json.JSONObject
import java.awt.Color
import java.io.File
import java.io.IOException
import javax.swing.SwingUtilities
import javax.swing.Timer
import kotlin.concurrent.thread
import kotlin.math.hypot

/** A game in a window of its own, along with the flows that run in it. Everything here belongs to the thread of the user interface, unless it says otherwise. */
class OpenGame(private val program: Program, val account: Account) : Game() {
    enum class State(val word: String, val color: Color) {
        OPENING("正在打开", Look.GOLD),
        LOADING("正在加载", Look.GOLD),
        CONNECTED("已连接", Look.TEAL),
        DISCONNECTED("连接已断开", Look.DANGER),
        EXPIRED("登录已过期", Look.DANGER),
        UNREACHABLE("打不开页面", Look.DANGER),
        CRASHED("游戏出错了", Look.DANGER),
        CLOSED("已关闭", Look.MUTED),
    }

    /** Called when something about it has changed that the player can see. */
    var onChange: () -> Unit = {}

    /** Called when the player begins to use this window. */
    var onFocus: () -> Unit = {}

    /** Called when the player clicks on what the page has for logging in again. That only loads the page again by itself, which is of no use. */
    var onLoginWanted: () -> Unit = {}

    /** Called when it turns out that the login doesn't work any more. */
    var onExpired: () -> Unit = {}

    /** Called once the window is gone, for whatever reason. */
    var onClosed: () -> Unit = {}

    var state = State.OPENING
        private set(value) {
            field = value
            onChange()
        }
    val log = program.logOf(account)

    /** Whether it's the one that the player has used last. It's shown as smoothly as the screen can, also while they use another program. */
    var isWatched = false
        set(value) {
            if (field == value) return
            field = value
            if (::process.isInitialized) tell("watched") { put("on", value) }
        }

    /** Figures about how well it runs, once they are known: how many pictures it shows and how many frames the game has per second. */
    class Stats(val pictures: Double, val frames: Double, val memory: Long, val latency: Long?)
    var stats: Stats? = null
        private set

    /** What there had been until then, and when that was. */
    private var lastCounts = listOf(0L, 0L)
    private var lastStats = 0L

    @Volatile
    override var width = 0
        private set

    @Volatile
    override var height = 0
        private set

    /** While a flow runs, the real mouse has nothing to do with the game. */
    override val hasMouse get() = false

    /** What the page was opened with. */
    private var link = account.link!!
    private lateinit var process: WindowProcess

    /** Has to be called once before anything else. If it isn't active, what the player writes still goes to the window that they were in before. */
    fun open(isActive: Boolean) {
        process = WindowProcess(task().put("active", isActive), "game ${account.id}", ::onMessage) {
            endDownloads()
            later { onEnd(it) }
        }
    }

    private fun later(action: () -> Unit) = SwingUtilities.invokeLater(action)

    private fun task() = JSONObject().put("type", "play").put("title", windowTitle()).put("url", link)
        .put("folder", program.webFolder(account.id).path).put("storage", program.storageFolder(account).path).put("data", program.dataFolder.path)
        .put("script", GamePage.script).put("scenes", GamePage.ZOOMABLE).put("menus", GamePage.MENU)
        .put("place", program.settings.placeOf(account.id)).put("settings", settings())
        .put("graphics", program.settings.graphics).put("watched", isWatched).put("diagnostics", Program.HAS_DEBUG_MODE)

    private fun windowTitle(doing: String? = null) =
        listOfNotNull(doing, account.name.ifEmpty { null }, account.login.name, account.serverName).joinToString(" · ")

    /** What it does at the moment is at the beginning of its title, so that it can also be seen in the taskbar. */
    private fun setTitle(doing: String?) = tell("title") { put("text", windowTitle(doing)) }

    private fun settings() = program.settings.run {
        val (width, height) = if (hidesFriends) 0f to 0f else GamePage.FRIENDS_SIZE
        JSONObject().put("type", "settings").put("sound", sound).put("smooth", isSmooth).put("scale", iconSize / 100.0).put("footer", listOf(width, height))
            .put("tray", usesTray)
    }

    /** Tells the window something. It could be gone by now. */
    private fun tell(type: String, content: JSONObject.() -> Unit = {}) {
        process.send(JSONObject().put("type", type).apply(content))
    }

    fun applySettings() {
        val values = settings()
        process.send(values)
        details?.note("settings: $values")
    }

    /** Recording belongs to this window, even when another account is chosen or this game is reloaded. */
    @Volatile private var details: DetailLog? = null
    @Volatile private var graphics = ""
    val isLogging get() = details != null

    fun startDetails() {
        if (!Program.HAS_DEBUG_MODE || isLogging) return
        val links = (program.accounts.logins.mapNotNull { it.link } + link).distinct()
        lateinit var session: DetailLog
        session = DetailLog(program.folder, links) { problem ->
            later { if (details === session) stopDetails(problem) }
        }
        details = session
        session.note("红警大战桌面版 ${Program.VERSION} · 详细日志 · ${account.serverName} · pid=${process.pid}")
        session.note("${System.getProperty("os.name")} ${System.getProperty("os.version")} ${System.getProperty("os.arch")}, " +
            "Java ${System.getProperty("java.version")}, ${Runtime.getRuntime().availableProcessors()} logical processors")
        session.note("window: $width x $height, state: $state, settings: ${settings()}")
        if (graphics.isNotEmpty()) session.note(graphics)
        if (!process.send(JSONObject().put("type", "details").put("on", true))) {
            details = null
            session.close()
            throw IOException("游戏窗口已关闭")
        }
        log.add("正在记录详细日志：${session.file.name}", Look.GOLD)
        onChange()
    }

    fun stopDetails(reason: String = "已停止记录"): File? {
        val session = details ?: return null
        details = null
        tell("details") { put("on", false) }
        session.note(reason)
        session.close()
        log.add("$reason：${session.file.path}", Look.GOLD)
        onChange()
        return session.file
    }

    fun showWindow() = tell("show")
    fun moveWindow(place: List<Int>) = tell("place") { put("place", place) }

    /** Frames things in the game for a moment, given by their left and upper edge, width and height. */
    fun mark(places: List<List<Int>>) = tell("mark") { put("places", places) }

    /** Loads the page and the game again, with the current login. */
    fun reload() {
        stop()
        state = State.OPENING
        link = account.link ?: link
        tell("open") { put("url", link) }
        log.add("刷新游戏", Look.MUTED)
    }

    fun close() {
        stop()
        tell("close")
    }

    fun kill() {
        isKilled = true
        process.kill()
    }

    private var isKilled = false

    override fun onMouse(action: MouseAction, x: Float, y: Float) {
        if (action != MouseAction.WHEEL) tell("mouse") { put("action", action.name.lowercase()).put("x", x).put("y", y) }
    }

    override fun send(id: Long, question: Question): Boolean {
        val message = JSONObject().put("type", "ask").put("id", id)
        when (question) {
            is Question.At -> message.put("what", "at").put("x", question.x).put("y", question.y)
            is Question.Record -> message.put("what", "record").put("x", question.x).put("y", question.y)
            is Question.Find -> message.put("what", "find").put("selector", question.selector).put("keys", question.keys)
            is Question.Outline -> message.put("what", "outline").put("selector", question.selector).put("depth", question.depth)
            is Question.Click -> message.put("what", "click").put("selector", question.selector)
            is Question.Press -> message.put("what", "press").put("selector", question.selector)
            is Question.Tap -> message.put("what", "tap").put("x", question.x).put("y", question.y)
                .put("width", question.width).put("height", question.height)
            is Question.Fill -> message.put("what", "fill").put("selector", question.selector).put("text", question.text)
            is Question.Hurry -> message.put("what", "hurry").put("texts", question.texts)
        }
        return process.send(message)
    }

    override fun cancelClicks(through: Long) {
        tell("cancel") { put("id", through) }
    }

    override fun selectorError(selector: String) = program.selectorError(selector)

    /** Called on the thread that hears from the process. Whatever flows and downloads wait for doesn't have to wait for the user interface. */
    private fun onMessage(message: JSONObject) {
        when (message.getString("type")) {
            "answer" -> onAnswer(message.getLong("id"), message.optString("answer").takeUnless { message.isNull("answer") })
            "fetch" -> fetch(message)
            "ended" -> {
                endDownloads()
                later { onEvent(message) }
            }
            "details" -> details?.sample(message)
            "note" -> {
                val text = message.getString("text")
                if (text.startsWith("graphics: ")) graphics = text
                if (text.startsWith("graphics") || text.startsWith("connection ") || text.startsWith("connected to ")) details?.note(text)
                program.note("${account.title}: $text")
            }
            "place" -> {
                val place = message.getJSONArray("place").run { List(4) { getInt(it) } }
                if (width != place[2] || height != place[3]) details?.note("window: ${place[2]} x ${place[3]}")
                width = place[2]
                height = place[3]
                later { this.place = place }
            }
            else -> later { onEvent(message) }
        }
    }

    /** Where the window was last. */
    private var place: List<Int>? = null

    /** Only the thread that reads the messages changes these. A game's first request can come before its "start". */
    private var downloadGame = -1L
    private var downloads: Downloads? = null

    private fun endDownloads() {
        downloads?.close()
        downloads = null
    }

    private fun fetch(message: JSONObject) {
        val id = message.getLong("id")
        val game = id ushr 32 // download_id in native/windows/src/app.rs
        if (game < downloadGame) return
        if (game > downloadGame) {
            endDownloads()
            downloadGame = game
            downloads = Downloads(program.files, USER_AGENT, "${GameLink.ORIGIN}/", Receiver())
        }
        val current = downloads ?: return // A late request from the game that has ended
        val body = message.optJSONArray("body")?.let { body -> ByteArray(body.length()) { body.getInt(it).toByte() } }
        val type = message.optString("contentType").takeUnless { message.isNull("contentType") }
        val cookies = message.optString("cookies").takeUnless { message.isNull("cookies") }
        val headers = message.getJSONArray("headers").map { "$it" } + if (cookies == null) emptyList() else listOf("Cookie", cookies)
        details?.note("download $id: ${message.getString("url").substringBefore('?').substringAfterLast('/').take(128)}")
        current.start(Downloads.Request(id, message.getString("url"), message.getString("method"), headers, body, type))
    }

    private inner class Receiver : Downloads.Receiver {
        /** They are a part of the request already. */
        override fun cookiesFor(url: String): String? = null

        override fun note(event: String) = program.note("${account.title}: $event")

        override fun onResponse(id: Long, status: Int, url: String, type: String?, length: Long, isRedirected: Boolean) {
            details?.note("download $id: HTTP $status, $length bytes")
            tell("response") {
                put("id", id).put("status", status).put("url", url).put("contentType", type).put("length", length.takeIf { it >= 0 })
                put("redirected", isRedirected)
            }
        }

        override fun onData(id: Long, data: ByteArray, length: Int) = process.sendData(id, data, length)

        override fun onFetchEnd(id: Long, error: String?) = tell("fetched") { put("id", id).put("error", error) }
    }

    private fun onEvent(message: JSONObject) {
        when (message.getString("type")) {
            "inspect" -> inspection?.invoke(message.getFloat("x"), message.getFloat("y"), message.getBoolean("pick"))
            "start" -> onStart(GameLink.infoFrom(message.getString("variables")))
            "loaded" -> if (state == State.EXPIRED) onLoginWanted() else checkLogin()
            "connection" -> if (message.getBoolean("connected")) state = State.CONNECTED else if (state == State.CONNECTED) onDisconnected()
            "covered" -> {
                isCovered = message.getBoolean("on")
                if (isCovered) stopClicking()
            }
            "stats" -> onStats(message)
            "focused" -> onFocus()
            "mouse" -> onRecordedMouse(message.getString("action"), message.getFloat("x"), message.getFloat("y"))
            "ended" -> {
                details?.note(if (message.isNull("error")) "game ended" else "game error: ${message.getString("error")}")
                stop()
                if (state == State.CONNECTED) state = State.OPENING
                endQuestions()
                if (!message.isNull("error")) {
                    program.note("${account.title}: the game has crashed: ${message.getString("error")}")
                    log.add("游戏出错，窗口已关闭：${message.getString("error").lineSequence().first().take(200)}", Look.DANGER)
                    if (state == State.OPENING) log.add(WindowProcess.BROWSER_HINT, Look.GOLD)
                    state = State.CRASHED
                }
            }
        }
    }

    private var hasStarted = false

    private fun onStart(info: GameLink.Info) {
        details?.note("game started, server: ${info.server}")
        hasStarted = true
        account.login.isExpired = false
        val server = info.server
        if (server != null && account.server != null && server != account.server) {
            log.add("窗口里换到了 $server 区。刷新后会回到 ${account.server} 区；要固定打开它，请在左边添加区服", Look.GOLD)
        } else if (server != null) {
            program.accounts.visit(account, server, info.level, info.uid)
        }
        state = State.LOADING
    }

    private fun onDisconnected() {
        stopClicking()
        log.add("和游戏服务器的连接断开了", Look.DANGER)
        state = State.DISCONNECTED
    }

    /** Without a login that works, there's still a page, but not with the game. It takes the page a moment to have that. */
    private fun checkLogin() {
        hasStarted = false
        Timer(NO_GAME_TIME) {
            if (hasStarted || state != State.OPENING) return@Timer
            val link = link
            thread(isDaemon = true) {
                val result = GameLink.check(link)
                later { if (!hasStarted && state == State.OPENING && link == this.link) onNoGame(result) }
            }
        }.apply { isRepeats = false }.start()
    }

    private fun onNoGame(result: GameLink.State) {
        // Another account of the same player could have got a new login in the meantime
        if (result != GameLink.State.UNREACHABLE && account.link != null && account.link != link) return reload()
        when (result) {
            GameLink.State.EXPIRED -> {
                account.login.isExpired = true
                log.add("“${account.login.name}”的登录已过期，重新登录以后会自动刷新", Look.DANGER)
                state = State.EXPIRED
                onExpired()
            }
            GameLink.State.UNREACHABLE -> {
                log.add("打不开游戏页面，请检查网络后刷新", Look.DANGER)
                state = State.UNREACHABLE
            }
            // It only takes longer than usual
            GameLink.State.VALID -> {}
        }
    }

    private fun onStats(message: JSONObject) {
        val values = message.getJSONArray("values").run { List(length()) { getLong(it) } }
        val now = System.nanoTime()
        val counts = listOf(values[0], values[2])
        // They begin again along with the game
        val (pictures, frames) = counts.zip(lastCounts) { count, last -> if (lastStats == 0L || count < last) 0.0 else (count - last) * 1e9 / (now - lastStats) }
        lastCounts = counts
        lastStats = now
        stats = Stats(pictures, frames, message.getLong("memory"), values[7].takeIf { it >= 0 }?.div(1_000))
        details?.note("status: $state, frame rate $frames, draw rate $pictures, private ${message.getLong("memory") shr 20} MiB, " +
            "input ${values[5]} us, busy ${values[6]} us, latency ${values[7]} us")
        onChange()
    }

    private fun onEnd(code: Int) {
        stopDetails("游戏窗口已关闭（$code），已停止记录")
        if (code != 0 && state != State.CRASHED && !isKilled) {
            program.note("${account.title}: the window has ended with code ${code.toUInt().toString(16)}")
            log.add("游戏窗口意外关闭了（代码 ${code.toUInt().toString(16)}），可以重新打开", Look.DANGER)
        }
        stop()
        recorder = null
        endQuestions()
        place?.let { program.settings.setPlace(account.id, it) }
        if (state != State.CRASHED) state = State.CLOSED
        onClosed()
    }

    /** The flows that run, and what the current one does. */
    private var runner: FlowRunner? = null
    private var clicker: Clicker? = null
    private var isCovered = false
    val canClick get() = state == State.CONNECTED && !isCovered && width > 0 && height > 0
    val isClicking get() = clicker != null
    val isRunning get() = runner != null || isClicking
    var doing: String? = null
        private set(value) {
            field = value
            onChange()
        }

    /** Does flows one after another. The name is for all of them together. */
    fun run(tasks: List<FlowRunner.Task>, isTrial: Boolean, name: String) {
        if (isRunning || isRecording || tasks.isEmpty()) return
        tell("working") { put("on", true) }
        log.add((if (isTrial) "预览：" else "开始：") + name, Look.TEAL, isHeading = true)
        val isResized = program.settings.iconSize != 100
        var problems = 0
        var reason: String? = null
        val listener = object : FlowRunner.Listener {
            override fun onTask(number: Int) = later {
                val flow = FlowLibrary.nameOf(tasks[number].program.name)
                val progress = if (tasks.size > 1) " ${number + 1}/${tasks.size}" else ""
                doing = "${if (isTrial) "预览" else "执行"}$progress $flow"
                setTitle("▶ $doing")
                if (tasks.size > 1) log.add(flow, Look.BLUE, isHeading = true)
            }

            override fun onStep(order: FlowProgram.Order) {
                details?.note(order.logStep)
                // With a single flow, it's about how that works
                if (tasks.size == 1 && order.action.canFail) order.title.let { title -> later { log.add("› $title", Look.MUTED) } }
            }

            override fun onCondition(order: FlowProgram.Order, matched: Boolean) {
                details?.note("condition: ${order.file}:${order.step.line} = $matched")
            }

            override fun onNote(text: String) = later { log.add(text) }
            override fun onReason(text: String) = later { reason = text }

            override fun onProblem(text: String, file: String?, line: Int) = later {
                problems++
                log.add(text, Look.DANGER)
            }

            override fun onFound(rect: List<Int>) = later { mark(listOf(rect)) }

            override fun onEnd(message: String?) = later {
                runner = null
                doing = null
                tell("working") { put("on", false) }
                setTitle(null)
                val failed = if (problems > 0 && tasks.size > 1) "，$problems 项没做成" else ""
                val summary = when {
                    message != null -> message
                    tasks.size == 1 && problems > 0 -> "没有做完"
                    tasks.size == 1 && reason != null -> reason!!
                    isTrial -> "预览结束，没有领取$failed"
                    else -> "已完成$failed"
                }
                log.add("$name：$summary", if (problems == 0 && message == null) Look.TEAL else Look.GOLD)
                onChange()
            }
        }
        fun journal(text: String) {
            details?.note(text)
            program.note("${account.title}: $text")
        }
        details?.note("flow mode: ${if (isTrial) "preview" else "run"}, ${tasks.size} tasks")
        runner = FlowRunner(this, tasks, isTrial, if (isResized) LAYOUT_TIME else 0, ::journal, listener).also { it.start() }
        onChange()
    }

    /** Start only this window. Each selected game resolves selectors and counts rounds independently. */
    fun startClicker(targets: List<Clicker.Target>, interval: Int, rounds: Int): Boolean {
        if (!canClick || isRunning || isRecording || targets.isEmpty()) return false
        val total = if (rounds == 0) "∞" else rounds.toString()
        lateinit var run: Clicker
        run = Clicker(this, targets, interval, rounds, { round, point -> later {
            if (clicker !== run) return@later
            doing = "连点 $round/$total 轮 · 第 $point/${targets.size} 点"
            setTitle(doing)
        } }, { reason -> later {
            if (clicker !== run) return@later
            clicker = null
            tell("working") { put("on", false) }
            setTitle(null)
            log.add("连点器：${reason ?: "已完成"}", if (reason == null) Look.TEAL else Look.GOLD)
            doing = null
        } })
        clicker = run
        tell("working") { put("on", true).put("clicking", true) }
        log.add("连点器：${targets.size} 个点，间隔 $interval 毫秒，$total 轮", Look.TEAL, isHeading = true)
        doing = "正在连点"
        run.start()
        return true
    }

    private fun stopClicking() {
        stopInspecting()
        clicker?.stop()
        stopRecording()
    }

    fun stop() {
        runner?.stop()
        stopClicking()
    }

    /** What the player shows in the window goes there instead of straight to the game. */
    private var recorder: FlowRecorder? = null
    private var inspection: ((Float, Float, Boolean) -> Unit)? = null
    val isInspecting get() = inspection != null
    val isRecording get() = recorder != null || isInspecting
    val recordingToken: Any? get() = recorder ?: inspection

    fun inspect(onPoint: (Float, Float, Boolean) -> Unit): Boolean {
        if (!Program.HAS_DEBUG_MODE || isRunning || isRecording || !canClick) return false
        inspection = onPoint
        tell("inspect") { put("on", true) }
        setTitle("● 调试模式")
        onChange()
        return true
    }

    fun stopInspecting() {
        if (!isInspecting) return
        inspection = null
        cancelClicks()
        tell("inspect") { put("on", false) }
        setTitle(null)
        onChange()
    }

    private var startX = 0f
    private var startY = 0f
    private var isPressed = false
    private var pendingTap: (() -> Unit)? = null

    /** Has the player click on things in the window. With [pickOnly], the game doesn't get to know about that. */
    fun record(pickOnly: Boolean, pointsOnly: Boolean = false, onTap: (FlowRecorder.Tap) -> Unit) {
        if (isRunning || isRecording || !canClick) return
        lateinit var session: FlowRecorder
        session = FlowRecorder(pickOnly, ::later, pointsOnly) { if (recorder === session) onTap(it) }
        recorder = session
        onChange()
        tell("recording") { put("on", true) }
        setTitle(if (pickOnly) "● 请点一下目标" else "● 正在录制")
        showWindow()
    }

    fun finishRecording(done: () -> Unit) {
        val session = recorder ?: return
        session.finish {
            if (recorder === session) {
                stopRecording()
                done()
            }
        }
    }

    fun stopRecording() {
        if (recorder == null) return
        recorder = null
        pendingTap = null
        if (isPressed) {
            onMouse(MouseAction.UP, -10_000f, -10_000f)
            onMouse(MouseAction.LEAVE)
            isPressed = false
        }
        tell("recording") { put("on", false) }
        setTitle(null)
        onChange()
    }

    private fun onRecordedMouse(action: String, x: Float, y: Float) {
        val recorder = recorder ?: return
        fun press() {
            isPressed = true
            onMouse(MouseAction.DOWN, startX, startY)
        }
        val distance = hypot(x - startX, y - startY)
        when (action) {
            "down" -> {
                startX = x
                startY = y
                isPressed = false
                pendingTap = recorder.down(this, x, y)
                if (!recorder.pickOnly) press()
            }
            "move" -> {
                if (distance > SLOP) pendingTap = null
                // Something that's picked must not be clicked on, but the way there can be to move the base
                if (!isPressed && distance > SLOP * 2) press()
                if (isPressed) onMouse(MouseAction.MOVE, x, y)
            }
            else -> {
                if (isPressed) onMouse(MouseAction.UP, x, y)
                isPressed = false
                if (hypot(x - startX, y - startY) <= SLOP) pendingTap?.invoke()
                pendingTap = null
            }
        }
    }

    private companion object {
        /** What the server expects of a computer. */
        const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

        /** How long to wait for the game after its page has loaded, and how long it takes to lay itself out again. In milliseconds. */
        const val NO_GAME_TIME = 4_000
        const val LAYOUT_TIME = 2_000L

        /** How far the mouse can move during a click, in pixels. */
        const val SLOP = 6f
    }
}
