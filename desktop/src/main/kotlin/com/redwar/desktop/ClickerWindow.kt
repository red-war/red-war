package com.redwar.desktop

import com.redwar.core.Clicker
import com.redwar.desktop.Look.addBelow
import com.redwar.desktop.Look.pad
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.ButtonGroup
import javax.swing.DefaultListModel
import javax.swing.JFrame
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JRadioButton
import javax.swing.JScrollPane
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities
import javax.swing.Timer
import kotlin.concurrent.thread

/** The window used to pick targets needn't be one of the windows that repeat them. */
class ClickerWindow(private val owner: MainWindow, private val program: Program) : JFrame("红警多开 · 连点器") {
    private val windows = Look.column()
    private val selected = linkedSetOf<OpenGame>()
    private var source: OpenGame? = null
    private var recording: OpenGame? = null
    private var token: Any? = null
    private var generation = 0
    private var checking = false
    private val games get() = program.games.values
    private val steps = mutableListOf<Clicker.Target>()
    private val items = DefaultListModel<String>()
    private val list = JList(items).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        fixedCellHeight = 26
    }
    private val interval = Look.field("${Clicker.DEFAULT_INTERVAL}", columns = 5)
    private val rounds = Look.field("${Clicker.DEFAULT_ROUNDS}", columns = 5)
    private val message = Look.label("", Look.MUTED, 12f)
    private val point = Look.chip("坐标", true) {}
    private val selector = Look.chip("选择器", false) {}
    private val pick = Look.button("取一点", "inspect") { capture(once = true) }
    private val record = Look.button("开始录制", "record") { capture(once = false) }
    private val finish = Look.button("结束录制", "stop") { finishRecording() }
    private val manual = Look.button("手动添加", "add") { addManually() }
    private val remove = Look.button("删除", "delete") {
        val index = list.selectedIndex
        if (index >= 0) {
            steps.removeAt(index)
            refreshList()
            list.selectedIndex = minOf(index, steps.lastIndex)
        }
    }
    private val clear = Look.button("清空") { steps.clear(); refreshList() }
    private val start = Look.button("循环点击", "play", Look.TEAL, isMain = true) { start() }
    private val stop = Look.button("结束点击", "power", Look.DANGER) {
        generation++
        checking = false
        stopAll()
        update()
    }
    private val timer = Timer(400) { update() }
    private var rows = emptyList<WindowRow>()

    init {
        iconImages = Look.logo
        owner.tray.take(this)
        defaultCloseOperation = DO_NOTHING_ON_CLOSE
        addWindowListener(object : WindowAdapter() {
            override fun windowClosing(event: WindowEvent) {
                generation++
                checking = false
                cancelCapture()
                stopAll()
                timer.stop()
                selected.clear()
                source = null
                rows = emptyList()
                windows.removeAll()
                isVisible = false
            }
        })
        ButtonGroup().apply { add(point); add(selector) }
        val selectAll = Look.button("全选") { selected.addAll(games.filter { it.canClick && !it.isRunning && !it.isRecording }); update() }
        val selectNone = Look.button("全不选") { selected.clear(); update() }
        val top = JPanel(BorderLayout(0, 6)).apply {
            add(Look.row(Look.label("录制来源　　执行窗口", isBold = true), selectAll, selectNone), BorderLayout.NORTH)
            add(Look.scroll(windows).apply { preferredSize = Dimension(640, 117) })
            add(Look.row(point, selector, pick, record, finish, manual).pad(6, 0), BorderLayout.SOUTH)
        }
        val bottom = Look.column().apply {
            addBelow(Look.row(remove, clear, message), 7)
            addBelow(Look.row(Look.label("间隔（毫秒）"), interval, Look.label("重复（轮）"), rounds, Look.label("0 表示无限", Look.MUTED, 12f), start, stop), 12)
        }
        contentPane = JPanel(BorderLayout()).apply {
            pad(14, 16)
            add(top, BorderLayout.NORTH)
            add(JScrollPane(list))
            add(bottom, BorderLayout.SOUTH)
        }
        minimumSize = Dimension(720, 460)
        size = Dimension(800, 590)
        setLocationRelativeTo(owner)
    }

    fun open() {
        if (!isVisible && !timer.isRunning) {
            val ready = games.filter { it.canClick && !it.isRunning && !it.isRecording }
            source = ready.find { it.account === owner.chosen } ?: ready.firstOrNull()
            selected.addAll(ready.filter { it.account.id in program.settings.chosen })
            if (selected.isEmpty()) source?.let(selected::add)
            message.text = "取一点不实际点击；连续录制会在游戏里实际点击。"
        }
        update()
        timer.start()
        bringBack()
    }

    private inner class WindowRow(val game: OpenGame, group: ButtonGroup) : JPanel(BorderLayout(8, 0)) {
        val radio = JRadioButton().apply {
            group.add(this)
            addActionListener { source = game }
            toolTipText = "从这个窗口取点"
        }
        val check = Look.checkBox(game.account.title, game in selected) {
            if (it) selected += game else selected -= game
            update()
        }
        val state = Look.label("", Look.MUTED, 12f)
        val end = Look.button("停止", color = Look.DANGER) { if (game.isClicking) game.stop() }

        init {
            isOpaque = false
            add(Look.row(radio, check, gap = 47))
            add(Look.row(state, end), BorderLayout.EAST)
        }

        fun refresh() {
            radio.isEnabled = recording == null && game.canClick && !game.isRunning && !game.isRecording
            radio.isSelected = source === game
            check.isSelected = game in selected
            check.isEnabled = !checking && (check.isSelected || game.canClick && !game.isRunning && !game.isRecording)
            state.text = when {
                game.isInspecting -> "调试中"
                game.isRecording -> "正在录制"
                game.doing != null -> game.doing
                game.canClick -> "${game.width} × ${game.height}"
                game.state == OpenGame.State.CONNECTED -> "游戏被遮挡"
                else -> game.state.word
            }
            end.isEnabled = game.isClicking
        }
    }

    private fun update() {
        if (recording != null && recording?.recordingToken !== token) cancelCapture()
        if (rows.map { it.game } != games.toList()) {
            selected.retainAll(games.toSet())
            if (source !in games) source = null
            val group = ButtonGroup()
            rows = games.map { WindowRow(it, group) }
            windows.removeAll()
            if (rows.isEmpty()) windows.addBelow(Look.hint("请先打开游戏窗口，再选录制来源和要执行的窗口。"))
            rows.forEach { windows.addBelow(it, 3) }
            windows.revalidate()
            windows.repaint()
        }
        if (source == null && !checking) source = games.firstOrNull { it.canClick && !it.isRunning && !it.isRecording }
        rows.forEach { it.refresh() }
        val idle = recording == null && !checking
        listOf(point, selector, pick, record, manual, remove, clear, interval, rounds).forEach { it.isEnabled = idle }
        finish.isEnabled = recording != null
        start.isEnabled = idle && steps.isNotEmpty() && selected.isNotEmpty()
        stop.isEnabled = checking || games.any { it.isClicking }
    }

    private fun refreshList() {
        items.clear()
        steps.forEachIndexed { i, target -> items.addElement("  ${i + 1}.   ${target.label}") }
        update()
    }

    private fun append(target: Clicker.Target) {
        steps += target
        items.addElement("  ${steps.size}.   ${target.label}")
        list.ensureIndexIsVisible(steps.lastIndex)
        update()
    }

    private fun addManually() {
        if (selector.isSelected) {
            Look.prompt(this, "添加选择器", hint = "每次点击前重新查找，例如 #bHero") {
                require(it.isNotBlank()) { "请输入选择器" }
                append(Clicker.Selector(it.trim()))
            }
        } else {
            val game = source?.takeIf { it.canClick } ?: return Look.message(this, "先选择录制来源")
            val (width, height) = game.width to game.height
            Look.prompt(this, "添加坐标", hint = "相对游戏左上角的 X, Y，画面 $width × $height") { text ->
                val pair = text.trim().split(Regex("""[,，\s]+""")).mapNotNull(String::toIntOrNull)
                require(pair.size == 2 && text.trim().matches(Regex("""\d+[,，\s]+\d+"""))) { "请输入 X, Y 两个整数" }
                val target = Clicker.Point(pair[0], pair[1], width, height)
                target.at(width, height)
                append(target)
            }
        }
    }

    private fun capture(once: Boolean) {
        val game = source?.takeIf { it.canClick && !it.isRunning && !it.isRecording } ?: return Look.message(this, "请先选一个空闲且已连接的录制窗口")
        if (!once && steps.isNotEmpty() && !Look.confirm(this, "开始录制", "会清空当前点位并实际点击游戏。", "重新录制")) return
        val bySelector = selector.isSelected
        val id = ++generation
        game.record(pickOnly = once, pointsOnly = !bySelector) { tap ->
            if (id != generation || game.recordingToken !== token) return@record
            val choices = if (bySelector) tap.choices.map { Clicker.Selector(it.selector) }.distinct() else listOfNotNull(tap.point)
            if (choices.isEmpty()) {
                message.text = "没有识别到目标，请换个位置或用坐标。"
                return@record
            }
            if (once) {
                cancelCapture()
                bringBack()
            }
            if (once && choices.size > 1) {
                Look.showMenu(pick, choices.map { choice -> choice.label to { append(choice) } })
            } else append(choices.first())
        }
        token = game.recordingToken ?: return
        recording = game
        if (!once) steps.clear()
        message.text = if (once) "请在来源窗口点一下目标，不会触发游戏。" else "正在录制，点击会传入游戏。"
        refreshList()
    }

    private fun finishRecording() {
        val game = recording ?: return
        if (game.recordingToken !== token) return cancelCapture()
        game.finishRecording { cancelCapture() }
    }

    private fun cancelCapture() {
        val game = recording ?: return
        generation++
        recording = null
        if (game.recordingToken === token) game.stopRecording()
        token = null
        message.text = "共 ${steps.size} 个点"
        update()
    }

    private fun start() {
        val targets = steps.toList()
        val chosen = selected.toList()
        val delay = interval.text.trim().toIntOrNull() ?: -1
        val times = rounds.text.trim().toIntOrNull() ?: -1
        fun available(game: OpenGame) = program.games[game.account] === game && game.canClick && !game.isRunning && !game.isRecording
        if (chosen.isEmpty() || !chosen.all(::available)) return Look.message(this, "请选择已连接且空闲的窗口，取消勾选正在执行的窗口")
        checking = true
        val id = ++generation
        update()
        thread(isDaemon = true, name = "check-clicks") {
            val result = runCatching { Clicker.validate(targets, delay, times, program::selectorError) }
            SwingUtilities.invokeLater {
                if (id != generation) return@invokeLater
                checking = false
                update()
                result.exceptionOrNull()?.let { return@invokeLater Look.message(this, it.message ?: "点位检查失败") }
                val names = chosen.joinToString("、") { it.account.title }
                val count = if (times == 0) "无限循环" else "$times 轮"
                val warning = if (targets.any { it is Clicker.Point }) "坐标按窗口宽高比例换算，请确认各窗口布局一致。" else "选择器须唯一且可点击。"
                val text = "在 $names 上同时点击 ${targets.size} 个点，间隔 $delay 毫秒，$count。\n$warning 会实际点击，已发生的消耗无法撤回。"
                if (!Look.confirm(this, "循环点击", text, "开始")) return@invokeLater
                if (id != generation || !chosen.all(::available)) return@invokeLater Look.message(this, "窗口状态已变化，请重新选择")
                val started = chosen.count { it.startClicker(targets, delay, times) }
                message.text = "已在 $started 个窗口启动，关闭连点器会停止连点。"
                update()
            }
        }
    }

    private fun stopAll() = games.filter { it.isClicking }.forEach(OpenGame::stop)
}
