package com.redwar.desktop

import com.redwar.core.ElementInfo
import com.redwar.core.Question
import com.redwar.core.Secrets
import com.redwar.core.Selectors
import com.redwar.desktop.Look.addBelow
import com.redwar.desktop.Look.pad
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Point
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.util.concurrent.TimeUnit
import javax.swing.JCheckBox
import javax.swing.JFrame
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTextArea
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

/** The game window supplies its own client coordinates, so this also works across monitors and DPI settings. */
class DebugWindow(owner: MainWindow) : JFrame("调试模式") {
    private val status = Look.label("", Look.GOLD, 12f)
    private val summary = JTextArea(3, 38).apply {
        isEditable = false
        lineWrap = true
        foreground = Look.TEXT
        background = Look.RAISED
        pad(6, 8)
    }
    private val selector = Look.field("", "输入选择器，或在游戏中点选元素")
    private val matches = Look.label("", Look.MUTED, 12f)
    private val conditions = Look.column().pad(4, 8)
    private val scroll = Look.scroll(conditions)
    private val again = Look.button("继续选取", "inspect", Look.TEAL) { follow() }
    private val other = Look.button("画面层级") { element?.let { showLevels(if (levels === it.target) it.picture else it.target) } }
    private val all = Look.button("全部数据") { showData() }
    private val click = Look.button("点击一次", "mouse") { clickOnce() }
    private val boxes = mutableListOf<Pair<Int, JCheckBox>>()
    private var composing = false
    private var game: OpenGame? = null
    private var token: Any? = null
    private var point: Point? = null
    private var locked = false
    private var element: ElementInfo? = null
    private var raw = ""
    private var levels = emptyList<ElementInfo.Level>()
    private var generation = 0
    private var waiting = false
    private var due = 0L
    private var lastMarks = emptyList<List<Int>>()
    private var markedAt = 0L
    private val timer = Timer(120) { update() }

    init {
        iconImages = Look.logo
        defaultCloseOperation = DISPOSE_ON_CLOSE
        owner.tray.take(this)
        val header = Look.column().apply {
            addBelow(Look.row(status, again))
            addBelow(summary, 8)
            addBelow(JPanel(BorderLayout(6, 0)).apply {
                add(selector)
                add(Look.button("复制", "copy") {
                    if (selector.text.isNotBlank()) Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(selector.text), null)
                }, BorderLayout.EAST)
            }, 10)
            addBelow(matches, 6)
            addBelow(Look.row(other, all, click), 8)
        }
        contentPane = JPanel(BorderLayout(0, 8)).apply {
            pad(12, 14)
            add(header, BorderLayout.NORTH)
            add(scroll)
            add(Look.label("单击游戏锁定目标，不会实际点击。关闭此窗口退出调试。", Look.MUTED, 12f), BorderLayout.SOUTH)
        }
        selector.document.addDocumentListener(object : DocumentListener {
            override fun changedUpdate(e: DocumentEvent) = changed()
            override fun insertUpdate(e: DocumentEvent) = changed()
            override fun removeUpdate(e: DocumentEvent) = changed()
            private fun changed() {
                if (composing) return
                boxes.forEach { it.second.isSelected = false }
                status.text = "手动输入选择器"
                locked = true
                restart()
            }
        })
        minimumSize = Dimension(470, 410)
        size = Dimension(520, 630)
        val screen = owner.graphicsConfiguration
        val room = screen.bounds
        val inset = Toolkit.getDefaultToolkit().getScreenInsets(screen)
        setLocation(room.x + room.width - width - inset.right - 12, room.y + inset.top + 12)
    }

    fun open(target: OpenGame) {
        if (game === target && owns(target)) return bringBack()
        if (target.isRecording || target.isRunning || !target.canClick) return Look.message(null, "请先选中已进入游戏、没有在执行或录制的窗口")
        detach()
        if (!target.inspect(::pointAt)) return
        game = target
        token = target.recordingToken
        title = "调试模式 · ${target.account.title}"
        follow()
        timer.start()
        target.showWindow()
        bringBack()
    }

    private fun owns(target: OpenGame) = target.isInspecting && token === target.recordingToken

    private fun detach() {
        timer.stop()
        generation++
        game?.takeIf(::owns)?.stopInspecting()
        game = null
        token = null
        waiting = false
        lastMarks = emptyList()
        raw = ""
        element = null
        levels = emptyList()
        boxes.clear()
        conditions.removeAll()
    }

    override fun dispose() {
        detach()
        super.dispose()
    }

    private fun follow() {
        point = null
        locked = false
        restart()
        raw = ""
        element = null
        summary.text = "在游戏画面里移动鼠标，或在下方直接输入选择器。"
        status.text = "跟随鼠标"
        showLevels(emptyList())
        all.isEnabled = false
        setSelector("")
        mark(emptyList())
    }

    private fun pointAt(x: Float, y: Float, pick: Boolean) {
        if (locked) return
        point = Point(x.toInt(), y.toInt())
        status.text = "${if (pick) "已锁定" else "跟随鼠标"} · ${x.toInt()}, ${y.toInt()}"
        due = 0
        if (pick) {
            locked = true
            restart()
            // Query the actual click position, not the last hover result.
            inspect(point!!, true)
        }
    }

    private fun restart() {
        generation++
        waiting = false
        due = 0
        matches.text = " "
        click.isEnabled = false
        again.isEnabled = locked
        if (locked && selector.text.isBlank()) mark(emptyList())
    }

    private fun setSelector(value: String) {
        composing = true
        selector.text = value
        selector.caretPosition = 0
        composing = false
        if (locked) restart() else {
            again.isEnabled = false
            click.isEnabled = false
            matches.text = " "
        }
    }

    private fun update() {
        val target = game ?: return
        if (!owns(target)) return dispose()
        if (waiting || System.nanoTime() < due) return
        due = System.nanoTime() + if (locked) 450_000_000L else 850_000_000L
        if (locked) search() else point?.let { inspect(it, false) }
    }

    /** Only one periodic query at a time. A pick can supersede a pending hover. */
    private fun <T> query(question: Question, parse: (String) -> T, show: (T) -> Unit) {
        val target = game?.takeIf(::owns) ?: return
        val id = generation
        waiting = true
        target.ask(question).orTimeout(5, TimeUnit.SECONDS).thenApplyAsync { text ->
            parse(requireNotNull(text) { "游戏窗口已关闭" })
        }.whenComplete { result, error -> SwingUtilities.invokeLater {
            if (target !== game || !owns(target)) return@invokeLater
            if (id == generation) {
                waiting = false
                if (error == null) show(result) else {
                    if (question is Question.Press) target.cancelClicks()
                    matches.text = "没有收到游戏的回答"
                    click.isEnabled = false
                    mark(emptyList())
                }
            }
        } }
    }

    private fun inspect(position: Point, pick: Boolean) {
        query(Question.At(position.x.toFloat(), position.y.toFloat()), { it to ElementInfo.parse(it) }) { (text, info) ->
            if (!pick && point != position) return@query
            element = info
            raw = if (pick) text else ""
            all.isEnabled = pick && info != null
            if (info == null) {
                summary.text = "这里没有可识别的元素"
                mark(emptyList())
                setSelector("")
                return@query
            }
            summary.text = (listOf(info.title) + info.facts.map { "${it.first}：${it.second}" }).joinToString("　")
            summary.caretPosition = 0
            mark(listOf(info.rect))
            setSelector(info.shortcut ?: info.selector)
            matches.text = if (info.number == 1) "唯一" else "共 ${info.number} 个，第 ${info.position} 个，顺序可能变化"
            if (pick) {
                showLevels(info.main)
                toFront()
            }
        }
    }

    private fun showLevels(shown: List<ElementInfo.Level>) {
        levels = shown
        conditions.removeAll()
        boxes.clear()
        val info = element
        other.isEnabled = info != null && info.target.isNotEmpty() && info.picture.isNotEmpty() && locked
        other.text = if (levels === info?.target) "画面层级" else "目标层级"
        shown.forEachIndexed { i, level ->
            val where = if (i == 0) "元素本身" else "上级 $i"
            conditions.addBelow(Look.label("$where  ${level.title}", Look.GOLD, isBold = true), 9)
            val facts = level.state + level.events.map { "事件 $it" }
            if (facts.isNotEmpty()) conditions.addBelow(Look.hint(facts.joinToString("  "), width = 300))
            for (part in level.conditions.distinct()) {
                if (part.startsWith("[frame=")) continue
                val box = Look.checkBox(part, false) { buildSelector() }
                boxes += i to box
                conditions.addBelow(box, 2, 8)
            }
        }
        conditions.revalidate()
        conditions.repaint()
        scroll.verticalScrollBar.value = 0
    }

    private fun buildSelector() {
        val selected = boxes.filter { it.second.isSelected }.groupBy { it.first }.toSortedMap(reverseOrder())
        setSelector(selected.values.joinToString(" ") { parts ->
            parts.map { it.second.text }.sortedBy { it.firstOrNull() in listOf('#', '.', '[', ':') }.joinToString("")
        })
    }

    private fun search() {
        if (selector.text.isBlank()) return
        val path = try {
            Selectors.resolve(selector.text)
        } catch (e: IllegalArgumentException) {
            matches.text = e.message
            return mark(emptyList())
        }
        query(Question.Find(path, ""), { JSONTokener(it).nextValue() }) { found ->
            val results = found as? JSONArray
            val count = results?.length() ?: 0
            val objects = List(count) { results!!.getJSONObject(it) }
            val reachable = objects.count { it.optJSONArray("point") != null }
            click.isEnabled = count == 1 && reachable == 1
            matches.text = when {
                results == null -> "选择器有误：$found"
                count == 0 -> "没有匹配的元素"
                count == 1 -> if (click.isEnabled) "唯一，可以点击" else "唯一，但被遮挡或在屏幕外"
                else -> "匹配 $count 个，$reachable 个可点击。只标出前 24 个"
            }
            mark(objects.take(24).map { item -> item.getJSONArray("rect").let { rect -> List(4) { rect.getInt(it) } } })
        }
    }

    private fun mark(places: List<List<Int>>) {
        val now = System.nanoTime()
        if (lastMarks == places && (places.isEmpty() || now - markedAt < 3_000_000_000L)) return
        game?.takeIf(::owns)?.mark(places)
        lastMarks = places
        markedAt = now
    }

    private fun clickOnce() {
        val target = game?.takeIf(::owns) ?: return
        val path = Selectors.resolve(selector.text)
        if (!Look.confirm(this, "点击一次", "会在 ${target.account.title} 中实际点击一次，已发生的消耗无法撤回。", "点击")) return
        if (game !== target || !owns(target) || !target.canClick) return
        restart()
        query(Question.Press(path), { it == "true" }) { clicked ->
            matches.text = if (clicked) "已点击" else "目标已变化，没有点击"
            due = System.nanoTime() + 1_000_000_000L
        }
    }

    private fun showData() {
        val target = game ?: return
        val data = JSONObject(raw).optJSONArray(if (levels === element?.picture) "picture" else "target") ?: return
        val links = listOfNotNull(target.account.link)
        val field = JTextArea(Secrets.redact(data.toString(2), links), 24, 64).apply { isEditable = false; caretPosition = 0 }
        JOptionPane.showMessageDialog(this, JScrollPane(field), "全部数据 · 可选中复制", JOptionPane.PLAIN_MESSAGE)
    }
}
