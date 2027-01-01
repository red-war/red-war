package com.redwar.desktop

import com.formdev.flatlaf.util.SystemFileChooser
import com.redwar.core.Account
import com.redwar.core.Accounts
import com.redwar.core.GameLink
import com.redwar.core.GamePage
import com.redwar.core.Login
import org.json.JSONException
import org.json.JSONObject
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.Rectangle
import java.awt.Toolkit
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.io.IOException
import javax.swing.BorderFactory
import javax.swing.JComponent
import javax.swing.JFrame
import javax.swing.JPanel
import javax.swing.JSplitPane
import javax.swing.SwingUtilities
import javax.swing.Timer
import com.redwar.desktop.Look.addBelow
import com.redwar.desktop.Look.onClick
import com.redwar.desktop.Look.pad
import kotlin.concurrent.thread
import kotlin.math.ceil
import kotlin.math.sqrt
import kotlin.system.exitProcess

/**
 * The window that everything begins with. At its left are the player's logins, each with the servers that they play on, and at its right is
 * what there is about the chosen one of them.
 */
class MainWindow(private val program: Program) : JFrame("红警多开") {
    private val accounts = program.accounts
    private val games get() = program.games
    private val list = Look.column().pad(6, 10, 10)
    private val panel = GamePanel(this, program)
    private val add = Look.button("", "add", Look.TEAL) { logIn(null) }
    private val logInButton = Look.button("", "login", Look.TEAL, onClick = ::logInAll)

    /** The windows for logging in that are open, by the login that they are for. */
    private val logins = HashMap<Login, WindowProcess>()

    /** What the player wants to open as soon as they have logged in. */
    private val waiting = HashSet<Account>()

    /** Set while everybody in the list is logged in. */
    private var round: Round? = null

    /** The one that the right side is about. */
    var chosen: Account? = accounts.current ?: accounts.all.firstOrNull()
        private set
    private val lazyAutomation = lazy { AutomationWindow(this, program) }
    val automation by lazyAutomation
    val tray = Tray(this, program)
    private val clicker by lazy { ClickerWindow(this, program) }
    private val activities by lazy { ActivityWindow(this) }
    private val debugger by lazy { DebugWindow(this) }

    init {
        iconImages = Look.logo
        defaultCloseOperation = DO_NOTHING_ON_CLOSE
        addWindowListener(object : WindowAdapter() {
            override fun windowClosing(event: WindowEvent) = exit()
        })
        tray.take(this)
        contentPane = JPanel(BorderLayout()).apply {
            add(toolbar(), BorderLayout.NORTH)
            add(JSplitPane(JSplitPane.HORIZONTAL_SPLIT, sidebar(), panel).apply {
                border = BorderFactory.createMatteBorder(1, 0, 0, 0, Look.LINE)
                dividerSize = 5
                dividerLocation = 380
                isContinuousLayout = true
            })
        }
        isAlwaysOnTop = program.settings.isOnTop
        minimumSize = Dimension(900, 420)
        size = Dimension(1040, 640)
        val place = program.settings.placeOf(PLACE)
        if (place != null) bounds = place.let { (x, y, width, height) -> Rectangle(x, y, width, height) } else setLocationRelativeTo(null)
        refresh()
        Timer(REFRESH_TIME) {
            panel.refreshStatus()
            if (program.takeCall()) bringBack()
        }.start()
    }

    private fun toolbar() = JPanel(BorderLayout()).apply {
        pad(9, 12)
        val left = Look.row(
            logInButton,
            Look.button("打开勾选的账号", "play", Look.TEAL, isMain = true, onClick = ::openChosen),
            Look.button("全部执行", "automation", Look.TEAL) { automation.open(games.keys.toList()) },
            Look.button("全部停止", "power") { stopAll() },
            Look.button("全部刷新", "refresh", onClick = ::reloadAll),
            Look.button("排列窗口", "desktop", onClick = ::arrange),
        )
        val tools = Look.button("工具", "mouse") {}.apply {
            addActionListener { Look.showMenu(this, toolsFor(chosen?.let(games::get))) }
        }
        val right = Look.row(
            Look.button("流程", "flow", Look.VIOLET) { automation.open(emptyList()) },
            tools,
            Look.button("设置", "toolbar") { SettingsDialog(this@MainWindow, program).isVisible = true },
        )
        add(left, BorderLayout.WEST)
        add(right, BorderLayout.EAST)
    }

    private fun toolsFor(game: OpenGame?): List<Pair<String, () -> Unit>> = buildList {
        add("连点器" to { clicker.open() })
        add("活动预告" to { activities.open() })
        if (!Program.HAS_DEBUG_MODE) return@buildList
        fun selected(action: (OpenGame) -> Unit) {
            if (game == null || games[game.account] !== game) Look.message(this@MainWindow, "请先在左侧选中已打开的游戏窗口")
            else action(game)
        }
        add("" to {})
        add("调试模式" to { selected { debugger.open(it) } })
        add((if (game?.isLogging == true) "停止记录详细日志" else "记录详细日志") to { selected(::toggleDetails) })
    }

    private fun toggleDetails(game: OpenGame) {
        try {
            if (!game.isLogging) return game.startDetails()
            val file = game.stopDetails() ?: return
            if (Look.confirm(this, "详细日志", "已保存到：${file.path}\n可以将这个文件发给开发者。", "打开所在文件夹")) {
                java.awt.Desktop.getDesktop().open(file.parentFile)
            }
        } catch (e: IOException) {
            Look.message(this, "无法打开详细日志：${e.message}")
        }
    }

    private fun sidebar() = JPanel(BorderLayout()).apply {
        minimumSize = Dimension(230, 0)
        add(Look.scroll(list))
        val more = Look.iconButton("more", "更多") { Look.showMenu(it, listOf(
            "从 MultiWar 导入账号…" to ::importAccounts,
            "导出错误报告…" to ::exportReport,
            "打开数据文件夹" to ::showFolder,
        )) }
        add(Look.row(add, more).pad(8, 12), BorderLayout.SOUTH)
    }

    /** Shows everything again after something has changed. */
    fun refresh() {
        if (chosen !in accounts.all) chosen = accounts.all.firstOrNull()
        list.removeAll()
        if (accounts.logins.isEmpty()) {
            list.addBelow(Look.hint("还没有账号。登录一次以后，就能在这里直接打开游戏。", width = 200), 16, 6)
        }
        add.text = if (accounts.logins.isEmpty()) "登录 QQ" else "登录另一个 QQ"
        logInButton.text = if (round == null) "一键登录" else "停止登录"
        for (login in accounts.logins) {
            list.addBelow(headOf(login), 8)
            for (account in accounts.of(login)) list.addBelow(rowFor(account), 1)
            list.addBelow(Look.link("添加区服", icon = "add") { addServer(login) }.apply { pad(5, 34, 5, 0) })
        }
        list.revalidate()
        list.repaint()
        panel.show(chosen)
        if (lazyAutomation.isInitialized()) automation.refreshFoot()
    }

    private fun choose(account: Account) {
        chosen = account
        refresh()
    }

    private fun headOf(login: Login): JComponent = JPanel(BorderLayout(6, 0)).apply {
        isOpaque = false
        pad(2, 4, 2, 0)
        add(Look.label(login.name, Look.GOLD, isBold = true).apply { icon = Look.icon("account", Look.GOLD) })
        val isBusy = login in logins
        val state = if (isBusy) Look.label("正在登录", Look.MUTED, 12f) else if (login.hasToLogIn) Look.link("登录", Look.DANGER) { logIn(login) } else null
        val items = listOf(
            (if (login.link == null) "登录" else "重新登录") to { logIn(login) },
            "检查登录是否有效" to { check(login) },
            "改名" to {
                Look.prompt(this@MainWindow, "改名", login.name) { accounts.rename(login, it) }
                refresh()
            },
            "添加区服" to { addServer(login) },
            "" to {},
            "删除" to { remove(login) },
        )
        add(Look.row(*listOfNotNull<Component>(state, Look.iconButton("more", "更多") { Look.showMenu(it, items) }).toTypedArray(), gap = 4), BorderLayout.EAST)
    }

    private fun rowFor(account: Account): JComponent = RowPanel().apply {
        pad(5, 8, 5, 2)
        isChosen = account === chosen
        val game = games[account]
        val box = Look.checkBox("", account.id in program.settings.chosen) { isOn -> program.settings.run { chosen = if (isOn) chosen + account.id else chosen - account.id } }
        add(box.apply { toolTipText = "勾选后，可以一起打开" }, BorderLayout.WEST)
        val about = listOfNotNull(account.serverName.takeIf { account.name.isNotEmpty() }, account.level?.let { "$it 级" }).joinToString("  ")
        val title = Look.label(account.name.ifEmpty { account.serverName }, isBold = game != null).apply { icon = Dot(game?.state?.color ?: Look.LINE) }
        add(Look.row(title, Look.label(about, Look.MUTED, 12f)))
        val state = when {
            game == null -> null
            game.isInspecting -> Look.label("调试中", Look.GOLD, 12f)
            game.isRunning -> Look.label(if (game.isClicking) "连点中" else "执行中", Look.TEAL, 12f)
            game.isLogging -> Look.label("记录中", Look.GOLD, 12f)
            game.state != OpenGame.State.CONNECTED -> Look.label(game.state.word, game.state.color, 12f)
            else -> null
        }
        val uid = account.uid?.let { Look.label(it, Look.MUTED, 12f) }
        val more = Look.iconButton("more", "更多") { Look.showMenu(it, optionsOf(account)) }
        add(Look.row(*listOfNotNull<Component>(state, uid, more).toTypedArray(), gap = 5), BorderLayout.EAST)
        toolTipText = "双击打开"
        onClick { choose(account) }
        onClick(2) { if (account in games) games[account]?.showWindow() else open(account) }
    }

    private fun optionsOf(account: Account): List<Pair<String, () -> Unit>> = buildList {
        val game = games[account]
        if (game == null) add("打开" to { open(account) }) else add("关闭" to game::close)
        add("改名" to {
            Look.prompt(this@MainWindow, "改名", account.name, "例如：大号。不填就只显示几区") { accounts.change(account, it) }
            refresh()
        })
        add("设置 UID" to { askForUid(account) })
        if (game != null) return@buildList
        add("改区服" to {
            Look.prompt(this@MainWindow, "改区服", account.server?.toString().orEmpty(), "几区，只写数字。没玩过的区会从头开始") {
                accounts.change(account, account.name, serverIn(it))
            }
            refresh()
        })
        add("从列表里去掉" to {
            accounts.remove(account)
            refresh()
        })
    }

    private fun serverIn(text: String) = requireNotNull(text.toIntOrNull()) { "请写数字，例如 36" }

    private fun addServer(login: Login) {
        Look.prompt(this, "添加区服 · ${login.name}", hint = "几区，只写数字。没玩过的区会从头开始") { chosen = accounts.add(login, serverIn(it)) }
        refresh()
    }

    private fun remove(login: Login) {
        val open = accounts.of(login).filter { it in games }
        if (open.isNotEmpty()) return Look.message(this, "请先关闭这个 QQ 的游戏窗口")
        val what = if (program.passwords[login].isEmpty()) "登录状态和它的区服列表" else "登录状态、记住的密码和它的区服列表"
        val message = "将删除“${login.name}”的$what。\n游戏里的角色不受影响，重新登录就能再玩。"
        if (!Look.confirm(this, "删除账号", message, "删除")) return
        accounts.remove(login)
        program.passwords[login] = null
        refresh()
    }

    private fun check(login: Login) {
        val link = login.link ?: return Look.message(this, "还没有登录过")
        thread(isDaemon = true) {
            val state = GameLink.check(link)
            SwingUtilities.invokeLater {
                if (state != GameLink.State.UNREACHABLE) login.isExpired = state == GameLink.State.EXPIRED
                refresh()
                Look.message(this, "“${login.name}”的登录：${state.word}")
            }
        }
    }

    /** Has the player say which number an account has. */
    private fun askForUid(account: Account) {
        val hint = "填游戏画面下方显示的 ID。在这里打开过的账号会自动填好。"
        Look.prompt(this, "设置 UID · ${account.title}", account.uid.orEmpty(), hint) { text ->
            val uid = text.ifEmpty { null }
            accounts.setUid(account, uid)
            refresh()
        }
    }

    /** Whatever has waited for this login can go on. */
    private fun goOn(login: Login) {
        for (account in accounts.of(login)) {
            games[account]?.takeIf { it.state == OpenGame.State.EXPIRED }?.reload()
            if (waiting.remove(account)) start(account, isActive = true)
        }
        refresh()
    }

    /** Asks the server about these logins. */
    private fun check(wanted: Collection<Login>, onDone: (Map<Login, GameLink.State>) -> Unit) {
        val states = wanted.associateWithTo(LinkedHashMap()) { login ->
            val isOpen = accounts.of(login).any { games[it]?.state in listOf(OpenGame.State.OPENING, OpenGame.State.LOADING, OpenGame.State.CONNECTED) }
            // To ask while a game is about to connect could keep it from that
            if (isOpen) GameLink.State.VALID else if (login.link == null) GameLink.State.EXPIRED else null
        }
        val links = states.filterValues { it == null }.keys.map { it to it.link!! }
        thread(name = "links", isDaemon = true) {
            val answers = links.parallelStream().map { (_, link) -> GameLink.check(link, CHECK_TIME) }.toList()
            SwingUtilities.invokeLater {
                links.zip(answers) { (login, _), state ->
                    states[login] = state
                    if (state != GameLink.State.UNREACHABLE) login.isExpired = state == GameLink.State.EXPIRED
                }
                refresh()
                onDone(states.mapValues { it.value!! })
            }
        }
    }

    private fun renew(wanted: Set<Login>, onDone: (Set<Login>) -> Unit) = check(wanted) { states ->
        onDone(states.filterValues { it == GameLink.State.EXPIRED }.keys)
    }

    fun logIn(wanted: Login?) {
        openLogin(wanted)
    }

    private fun logInAll() {
        round?.let { return it.stop() }
        round = Round().also { it.start() }
        refresh()
    }

    /** Logs in everybody in the list, one after another. */
    private inner class Round {
        /** Those who still have to do it in a browser, and the one who does at the moment. */
        private val left = ArrayDeque<Login>()
        private var current: Login? = null
        private var isStopped = false

        /** What has become of whom. */
        private val results = LinkedHashMap<String, MutableSet<String>>()
        private var problem = ""

        private fun note(result: String, login: Login) {
            results.getOrPut(result) { LinkedHashSet() } += login.name
        }

        fun start() {
            check(accounts.logins) { states ->
                for ((login, state) in states) when (state) {
                    GameLink.State.VALID -> note("登录还有效", login)
                    GameLink.State.EXPIRED -> left += login
                    GameLink.State.UNREACHABLE -> note("连不上服务器", login)
                }
                next()
            }
        }

        private fun next() {
            refresh()
            if (isStopped) left.onEach { note("没有登录", it) }.clear()
            val login = left.removeFirstOrNull() ?: return end()
            // By now, it could have been removed, or there could be a window for it already
            if (login !in accounts.logins || login in logins) return next()
            current = login
            val isOpen = openLogin(login) {
                current = null
                note(if (login.hasToLogIn) "没有登录" else "从网页登录", login)
                next()
            }
            if (!isOpen) end()
        }

        fun stop(problem: String = "") {
            if (problem.isNotEmpty()) this.problem = problem
            isStopped = true
            current?.let(logins::get)?.close()
        }

        private fun end() {
            round = null
            refresh()
            if (accounts.logins.isEmpty() && !isStopped) return logIn(null)
            val lines = results.map { (result, names) -> "$result：${names.joinToString("、")}" }
            val text = (lines + problem).filter { it.isNotEmpty() }.joinToString("\n")
            if (text.isNotEmpty()) Look.message(this@MainWindow, text)
        }
    }

    /**
     * Has the player log in in a browser, which keeps the login of each of them on its own. The lambda is called once it's closed again. Returns
     * whether there is one.
     */
    private fun openLogin(wanted: Login?, onEnd: () -> Unit = {}): Boolean {
        val login = wanted ?: accounts.prepareLogin()
        if (login in logins) return true
        val secret = program.passwords[login]
        val task = JSONObject().put("type", "log in").put("title", if (wanted == null) "登录 QQ" else "登录：${wanted.name}")
            .put("url", GameLink.LOGIN_PAGE).put("host", GameLink.HOST).put("folder", program.webFolder(login.id).path)
            .put("script", GamePage.loginScript)
            .put("remembers", secret.isNotEmpty() || program.settings.remembersPasswords).put("secret", secret)
        try {
            logins[login] = WindowProcess(task, "login", { SwingUtilities.invokeLater { onLogin(login, it) } }) {
                SwingUtilities.invokeLater {
                    logins -= login
                    waiting.removeAll { it.login === login }
                    refresh()
                    onEnd()
                }
            }
        } catch (e: IOException) {
            showMissing(e)
            return false
        }
        refresh()
        return true
    }

    private fun onLogin(wanted: Login, message: JSONObject) {
        when (message.getString("type")) {
            "link" -> {
                val number = message.optString("player").takeUnless { message.isNull("player") }
                val login = accounts.onLoggedIn(message.getString("url"), wanted, number?.let(Accounts::nameFor).orEmpty())
                if (!message.isNull("secret")) program.passwords[login] = message.getString("secret")
                if (accounts.of(login).isEmpty()) chosen = accounts.add(login, GameLink.serverOf(message.getString("url")))
                goOn(login)
                toFront()
                if (login !== wanted && wanted in accounts.logins) Look.message(this, "刚才登录的是另一个 QQ（${login.name}），“${wanted.name}”还没有登录")
            }
            "remember" -> {
                program.settings.remembersPasswords = message.getBoolean("on")
                if (!message.getBoolean("on")) program.passwords[wanted] = null
            }
            "ended" -> {
                val problem = "登录窗口打不开：${message.optString("error")}\n${WindowProcess.BROWSER_HINT}"
                // It would be the same with the others
                round?.stop(problem) ?: Look.message(this, problem)
            }
        }
    }

    private fun showMissing(error: IOException) = Look.message(this, "找不到或者打不开“${WindowProcess.executable.name}”，请重新解压完整的程序。\n${error.message}")

    /** Has the player log in before if they have to. */
    fun open(account: Account) = renew(setOf(account.login)) { expired ->
        if (expired.isEmpty()) return@renew start(account, isActive = true)
        waiting += account
        if (!openLogin(account.login)) waiting -= account
    }

    /** If it isn't active, what the player writes still goes to the window that they were in before. */
    private fun start(account: Account, isActive: Boolean) {
        if (account in games) return
        val game = OpenGame(program, account)
        game.onChange = {
            if (account === chosen) panel.refreshStatus()
            refreshRow()
        }
        game.onLoginWanted = { logIn(account.login) }
        game.onFocus = { watch(game) }
        game.onClosed = {
            games -= account
            if (game.isWatched) watch(games.values.lastOrNull())
            refresh()
        }
        game.isWatched = isActive || games.values.none { it.isWatched }
        try {
            game.open(isActive)
        } catch (e: IOException) {
            return showMissing(e)
        }
        games[account] = game
        if (game.isWatched) watch(game)
        accounts.current = account
        chosen = account
        refresh()
    }

    /** There can only be one of them that is watched, since showing them that smoothly is a lot of work. */
    private fun watch(game: OpenGame?) = games.values.forEach { it.isWatched = it === game }

    /** What the rows say changes much more seldom than the figures. */
    private var rows = ""
    private fun refreshRow() {
        val now = games.entries.joinToString { (account, game) -> "${account.title}${account.level}${game.state}${game.isRunning}${game.isRecording}${game.isLogging}" }
        if (now != rows) {
            rows = now
            refresh()
        }
    }

    private fun openChosen() {
        val wanted = accounts.all.filter { it.id in program.settings.chosen && it !in games }
        if (wanted.isEmpty()) return Look.message(this, if (games.isEmpty()) "先在左边勾选要打开的账号" else "勾选的账号都已经打开了")
        renew(wanted.mapTo(LinkedHashSet()) { it.login }) { expired ->
            // All at once would only get in each other's way
            wanted.filter { it.login !in expired }.forEachIndexed { i, account ->
                Timer(i * OPENING_GAP + 1) { start(account, isActive = false) }.apply { isRepeats = false }.start()
            }
            if (expired.isNotEmpty()) Look.message(this, "这些 QQ 要先登录，可以点“一键登录”：${expired.joinToString("、") { it.name }}")
        }
    }

    fun stopAll() = games.values.forEach { it.stop() }

    private fun reloadAll() {
        if (games.isEmpty()) return
        val running = games.values.count { it.isRunning }
        val note = if (running > 0) "\n有 $running 个窗口正在执行流程或连点，会先停止。" else ""
        if (!Look.confirm(this, "全部刷新", "刷新全部 ${games.size} 个游戏窗口？$note", "刷新")) return
        games.values.forEach {
            it.stop()
            it.reload()
        }
    }

    /** Has all games next to each other on the screen that this window is on. */
    private fun arrange() {
        if (games.isEmpty()) return
        val screen = graphicsConfiguration
        val insets = Toolkit.getDefaultToolkit().getScreenInsets(screen)
        val scale = screen.defaultTransform.scaleX
        val area = screen.bounds.run { Rectangle(x + insets.left, y + insets.top, width - insets.left - insets.right, height - insets.top - insets.bottom) }
        // As large as possible, with about the shape that the game was made for
        val count = games.size
        val columns = (1..count).maxBy { columns ->
            val rows = ceil(count / columns.toDouble())
            minOf(area.width / columns / SHAPE, area.height / rows)
        }
        val rows = ceil(count / columns.toDouble()).toInt()
        val width = area.width / columns
        val height = minOf(area.height / rows, (width / SHAPE).toInt() + BORDER)
        games.values.forEachIndexed { i, game ->
            game.moveWindow(listOf(area.x + i % columns * width, area.y + i / columns * height, width, height).map { (it * scale).toInt() })
        }
    }

    fun importAccounts() {
        val chooser = SystemFileChooser().apply {
            dialogTitle = "选择 MultiWar 文件夹里的 config.json"
            fileFilter = SystemFileChooser.FileNameExtensionFilter("config.json", "json")
        }
        if (chooser.showOpenDialog(this) != SystemFileChooser.APPROVE_OPTION) return
        try {
            val count = accounts.importFrom(chooser.selectedFile.readText())
            refresh()
            Look.message(this, if (count == 0) "没有新的账号" else "导入了 $count 个账号。密码没有导入，登录过期时重新登录就行")
        } catch (e: JSONException) {
            Look.message(this, "这不是 MultiWar 的配置文件：${e.message}")
        } catch (e: IOException) {
            Look.message(this, "读不了这个文件：${e.message}")
        }
    }

    private fun exportReport() {
        val file = Look.chooseTarget(this, ErrorReport.fileName) ?: return
        try {
            file.writeText(ErrorReport.create(program))
            Look.message(this, "已保存。里面没有登录信息，可以发给开发者")
        } catch (e: IOException) {
            Look.message(this, "写不了这个文件：${e.message}")
        }
    }

    private fun showFolder() = java.awt.Desktop.getDesktop().open(program.folder)

    /** The games can't go on without this program, since it loads their files. */
    fun exit() {
        if (games.isNotEmpty() && !Look.confirm(this, "退出", "还开着 ${games.size} 个游戏窗口，会一起关闭。", "全部关闭并退出")) return
        program.settings.setPlace(PLACE, bounds.run { listOf(x, y, width, height) })
        isVisible = false
        tray.close()
        games.values.forEach { it.close() }
        // They still save what the game has
        Timer(100) { if (games.isEmpty()) exitProcess(0) }.start()
        Timer(MAX_CLOSING_TIME) {
            games.values.forEach { it.kill() }
            exitProcess(0)
        }.start()
    }

    private companion object {
        const val PLACE = "main"

        /** In milliseconds. */
        const val REFRESH_TIME = 1_000
        const val OPENING_GAP = 1_500

        /** For how long to wait for the server before a game is opened anyway. */
        const val CHECK_TIME = 5_000
        const val MAX_CLOSING_TIME = 6_000

        /** The original width of the game in relation to its height, and the height of a window's title. */
        const val SHAPE = 950.0 / 730
        const val BORDER = 32
    }
}

/** The right side of the [MainWindow]: what there is about a single account, and what can be done with it. */
class GamePanel(private val window: MainWindow, private val program: Program) : JPanel(BorderLayout()) {
    private var account: Account? = null
    private val head = JPanel(BorderLayout()).apply { pad(12, 16, 10, 12) }
    private val logView = LogView()
    private val state = Look.label("", size = 12f)
    private val figures = Look.label("", Look.MUTED, 12f)

    fun show(account: Account?) {
        val log = account?.let(program::logOf)
        val hasChanged = log !== shownLog
        this.account = account
        head.removeAll()
        removeAll()
        add(head, BorderLayout.NORTH)
        val game = account?.let(program.games::get)
        if (account == null) {
            add(centered(welcome()))
        } else {
            fillHead(account, game)
            // There can be something about why it isn't open any more
            if (game == null && log!!.lines.isEmpty()) add(centered(startPanel(account))) else add(logView)
        }
        if (hasChanged) {
            shownLog = log
            logView.show(log)
        }
        refreshStatus()
        revalidate()
        repaint()
    }

    private var shownLog: Log? = null

    private fun centered(part: Component) = JPanel(java.awt.GridBagLayout()).apply { add(part) }

    private fun fillHead(account: Account, game: OpenGame?) {
        val about = listOfNotNull(account.login.name, account.serverName, account.level?.let { "$it 级" }).joinToString(" · ")
        val titles = Look.column().apply {
            addBelow(Look.label(account.name.ifEmpty { account.serverName }, size = 18f, isBold = true))
            addBelow(Look.label(about, Look.MUTED, 12f), 2)
        }
        head.add(titles)
        if (game == null) {
            val log = program.logOf(account)
            if (log.lines.isNotEmpty()) head.add(Look.row(startButton(account), clearButton(log)).pad(12, 0, 0, 0), BorderLayout.SOUTH)
            return
        }
        head.add(Look.column().apply {
            addBelow(Look.row(state))
            addBelow(Look.row(figures), 3)
        }, BorderLayout.EAST)
        val main = when {
            game.isRunning -> Look.button("停止", "power", Look.DANGER, onClick = game::stop)
            game.state == OpenGame.State.EXPIRED -> Look.button("重新登录", "login", Look.TEAL, isMain = true) { window.logIn(account.login) }
            else -> Look.button("执行流程", "play", Look.TEAL, isMain = true) { window.automation.open(listOf(account)) }
        }
        val buttons = Look.row(
            main,
            Look.button("显示窗口", "desktop", onClick = game::showWindow),
            Look.button("刷新游戏", "refresh") {
                if (!game.isRunning || Look.confirm(window, "刷新游戏", "正在执行流程或连点，刷新会停止它。", "刷新")) {
                    game.stop()
                    game.reload()
                }
            },
            clearButton(game.log),
            Look.button("关闭", "close", onClick = game::close),
        )
        head.add(buttons.pad(12, 0, 0, 0), BorderLayout.SOUTH)
    }

    private fun startButton(account: Account) =
        Look.button(if (account.login.hasToLogIn) "登录并打开" else "打开游戏", "play", Look.TEAL, isMain = true) { window.open(account) }

    private fun clearButton(log: Log) = Look.button("清空记录", "delete") {
        log.clear()
        show(account)
    }

    /** For when there aren't any accounts yet. */
    private fun welcome() = Look.column().apply {
        addBelow(Look.row(Look.button("登录 QQ", "login", Look.TEAL, isMain = true) { window.logIn(null) }))
        addBelow(Look.hint("用网页版 QQ 游戏登录，可以扫码。用密码登录时勾选“记住密码”，下次会自动填好。密码加密保存在这台电脑上。", width = 300), 10)
        addBelow(Look.link("从 MultiWar 导入账号") { window.importAccounts() }, 14)
    }

    /** For an account that isn't open. */
    private fun startPanel(account: Account) = Look.column().apply {
        addBelow(Look.row(startButton(account)))
        if (account.login.hasToLogIn) addBelow(Look.label(if (account.login.link == null) "还没有登录" else "登录已过期", Look.DANGER, 12f), 8)
        addBelow(Look.label("一键收菜用的预设", Look.MUTED, 12f), 26)
        addBelow(Look.flow(program.library.presets.map { preset ->
            Look.chip(preset, preset == account.preset) {
                account.preset = preset
                program.accounts.save()
                show(account)
            }
        }).apply { preferredSize = Dimension(360, preferredSize.height) }, 4)
    }

    /** The figures change all the time. */
    fun refreshStatus() {
        val game = account?.let(program.games::get) ?: return
        val status = if (game.isInspecting) "调试模式" else game.doing ?: game.state.word
        state.text = status + if (game.isLogging) " · 正在记录详细日志" else ""
        state.icon = Dot(if (game.isRunning) Look.TEAL else game.state.color)
        figures.text = game.stats?.run { listOfNotNull("画面 %.0f 帧".format(pictures), "逻辑 %.0f 帧".format(frames), "${memory shr 20} MB", latency?.let { "延迟 $it ms" }).joinToString("   ") }.orEmpty()
    }
}
