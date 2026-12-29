package com.redwar.desktop

import com.redwar.core.Account
import com.redwar.core.Action
import com.redwar.core.Condition
import com.redwar.core.Failure
import com.redwar.core.Field
import com.redwar.core.Flow
import com.redwar.core.FlowLibrary
import com.redwar.core.FlowProgram
import com.redwar.core.FlowRecorder
import com.redwar.core.FlowRunner
import com.redwar.core.FlowText
import com.redwar.core.FlowYaml
import com.redwar.core.GameFunction
import com.redwar.core.Kind
import com.redwar.core.Loop
import com.redwar.core.Param
import com.redwar.core.Selectors
import com.redwar.core.Step
import com.redwar.desktop.Look.addBelow
import com.redwar.desktop.Look.pad
import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea
import org.fife.ui.rsyntaxtextarea.Theme
import org.fife.ui.rtextarea.RTextScrollPane
import org.json.JSONArray
import org.json.JSONException
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Font
import java.awt.datatransfer.StringSelection
import java.io.IOException
import javax.swing.JComponent
import javax.swing.JMenu
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.text.BadLocationException
import javax.swing.text.StyleContext
import kotlin.concurrent.thread

/** A flow: what to choose before it runs, and its text to change what it does. */
class FlowPage(private val window: AutomationWindow, private val program: Program, path: String) : AutomationWindow.Page() {
    var path = path
        private set
    override val title get() = FlowLibrary.nameOf(path)
    private val library = program.library

    /** What was chosen for the parameters when it was last run from here. */
    private val args = loadArgs()
    private var isEditing = false
    private val editor by lazy { FlowEditor(window, program, this) }
    private val hasEditor get() = isEditing || editorIsThere
    private var editorIsThere = false

    private fun loadArgs(): MutableMap<String, String> {
        val saved = program.settings.json.optJSONObject("args")?.optJSONObject(path) ?: return mutableMapOf()
        return saved.keys().asSequence().associateWithTo(mutableMapOf(), saved::getString)
    }

    private fun saveArgs() = program.settings.change {
        val all = optJSONObject("args") ?: org.json.JSONObject().also { put("args", it) }
        if (args.isEmpty()) all.remove(path) else all.put(path, args as Map<*, *>)
    }

    private val flow: Flow?
        get() = try {
            library.load(path)
        } catch (_: FlowYaml.Error) {
            null
        }

    override fun show(): JComponent = JPanel(BorderLayout()).apply {
        add(head(), BorderLayout.NORTH)
        if (isEditing) {
            editorIsThere = true
            add(editor.view)
        } else {
            add(Look.scroll(form()))
        }
    }

    private fun head() = JPanel(BorderLayout()).apply {
        pad(18, 22, 10, 16)
        val group = if (library.isChanged(path)) "${FlowLibrary.BUILT_IN} · 已修改" else FlowLibrary.groupOf(path)
        add(Look.row(Look.label(title, size = 18f, isBold = true), Look.label(group, Look.MUTED, 12f), gap = 12))
        val tabs = listOf("参数" to false, "编辑" to true).map { (word, edits) ->
            Look.chip(word, isEditing == edits) {
                isEditing = edits
                window.refresh()
            }
        }
        add(Look.row(*tabs.toTypedArray(), Look.iconButton("more", "更多") { Look.showMenu(it, options) }), BorderLayout.EAST)
    }

    private fun form() = Look.column().pad(4, 22, 18).apply {
        val flow = flow ?: return@apply addBelow(Look.hint("这个流程有错，请点右上角的“编辑”修改。", Look.DANGER))
        if (flow.about.isNotEmpty()) addBelow(Look.hint(flow.about, Look.TEXT, 520))
        addBelow(Look.hint(if (flow.isForBase) "执行前会先回到基地，关掉所有窗口。" else "直接从当时的画面开始。"), 2)
        if (flow.steps.isEmpty()) addBelow(Look.hint("还没有步骤。点右上角的“编辑”，可以录制，也可以直接写。", Look.GOLD), 10)
        if (flow.params.isEmpty()) return@apply
        ParamForm(flow, args, window::game, ::saveArgs, window::refresh).addTo(this)
        if (args.isNotEmpty()) addBelow(Look.link("恢复默认", icon = "undo") {
            args.clear()
            saveArgs()
            window.refresh()
        }, 10)
    }

    private val options: List<Pair<String, () -> Unit>>
        get() = buildList {
            val isBuiltIn = library.isBuiltIn(path)
            if (library.isChanged(path)) add("还原成内置的样子" to ::restore)
            if (!isBuiltIn) {
                add("改名" to {
                    Look.prompt(window, "流程改名", title) { moveTo("${FlowLibrary.groupOf(path)}/$it") }
                    window.refresh()
                })
                for (group in library.groups - FlowLibrary.BUILT_IN - FlowLibrary.groupOf(path)) {
                    add("移到“$group”" to {
                        window.safely { moveTo("$group/$title") }
                        window.refresh()
                    })
                }
            }
            add("复制一份" to {
                val copy = library.freePath(if (isBuiltIn) FlowLibrary.OTHERS else FlowLibrary.groupOf(path), title)
                if (window.safely { library.save(copy, library.read(path)!!) }) window.openFlow(copy)
            })
            add("" to {})
            add("复制文本（发给别人）" to {
                window.toolkit.systemClipboard.setContents(StringSelection(FlowText.pack(title, library.read(path)!!)), null)
                Look.message(window, "已复制。手机和电脑都可以导入这段文字")
            })
            add("导出文件…" to ::export)
            if (!isBuiltIn) {
                add("" to {})
                add("删除流程" to ::delete)
            }
        }

    private fun moveTo(newPath: String) {
        if (editorIsThere) editor.save()
        library.move(path, newPath)
        path = newPath
        saveArgs()
    }

    private fun restore() {
        if (!Look.confirm(window, "还原内置流程", "将删除你的修改，恢复成自带的“$title”。", "还原")) return
        library.restore(path)
        window.show(FlowPage(window, program, path))
    }

    private fun delete() {
        val callers = library.callersOf(path)
        val warning = if (callers.isEmpty()) "" else "\n${callers.joinToString("、", transform = FlowLibrary::nameOf)} 还在调用它，删除后会无法执行。"
        if (!Look.confirm(window, "删除流程", "将删除“$title”，并把它移出所有预设。$warning", "删除")) return
        library.delete(path)
        window.show(PresetPage(window, program, FlowLibrary.DEFAULT))
    }

    private fun export() {
        val file = Look.chooseTarget(window, title + FlowLibrary.EXTENSION) ?: return
        try {
            file.writeText(library.read(path)!!)
        } catch (e: IOException) {
            Look.message(window, "写不了这个文件：${e.message}")
        }
    }

    override fun leave() = !hasEditor || editor.leave()

    override fun tasksFor(account: Account) = listOf(FlowRunner.Task(program.compile(path), args.toMap()))

    override fun costsFor(account: Account) = flow?.let { ParamForm.costsOf(it, args) }.orEmpty()

    /** Has what the player clicks on in the game become the steps of the flow. */
    fun record() {
        isEditing = true
        window.refresh()
        editor.record()
    }
}

/** Changes the text of a flow, with some help for what's hard to write. */
class FlowEditor(private val window: AutomationWindow, private val program: Program, private val page: FlowPage) {
    private val library = program.library
    private val area = RSyntaxTextArea().apply {
        Theme.load(javaClass.getResourceAsStream("/org/fife/ui/rsyntaxtextarea/themes/dark.xml")).apply(this)
        FlowTokens.applyTo(this)
        // These fonts don't have any Chinese characters. This way of getting them adds those of another one
        font = StyleContext.getDefaultStyleContext().getFont(if ("Cascadia Mono" in FONTS) "Cascadia Mono" else "Consolas", Font.PLAIN, 14)
        background = Look.FIELD
        currentLineHighlightColor = Look.SURFACE
        tabSize = 2
        setTabsEmulated(true)
        isAutoIndentEnabled = true
        isCodeFoldingEnabled = false
        antiAliasingEnabled = true
    }
    private val state = Look.label("", size = 12f)
    private val record = Look.button("录制", "record", Look.DANGER, onClick = ::toggleRecording)

    /** What the file has. */
    private var saved = ""
    private val checker = Timer(CHECK_DELAY) { check() }.apply { isRepeats = false }

    val view: JComponent = JPanel(BorderLayout()).apply {
        val insert = Look.button("插入步骤", "add") {}
        insert.addActionListener { stepMenu().show(insert, 0, insert.height) }
        val tools = Look.row(
            Look.button("保存", color = Look.TEAL, isMain = true) { save() },
            insert, record,
            Look.button("指选", "mouse", Look.TEAL, onClick = ::pick).apply { toolTipText = "在游戏里点一下，把它的选择器写到光标这里。游戏不会有反应" },
            Look.button("框出来", "inspect", onClick = ::locate).apply { toolTipText = "把光标所在的选择器在游戏里选中的东西框出来" },
            Look.button("说明", "report") { HelpWindow(window).isVisible = true },
        )
        add(tools.pad(0, 20, 10), BorderLayout.NORTH)
        add(RTextScrollPane(area).apply {
            border = null
            gutter.background = Look.FIELD
            gutter.borderColor = Look.LINE
            gutter.lineNumberColor = Look.MUTED
        })
        add(Look.row(state).pad(6, 16), BorderLayout.SOUTH)
    }

    init {
        load()
        area.document.addDocumentListener(onEdit(checker::restart))
        area.inputMap.put(KeyStroke.getKeyStroke("control S"), "save")
        area.actionMap.put("save", object : javax.swing.AbstractAction() {
            override fun actionPerformed(event: java.awt.event.ActionEvent) {
                save()
            }
        })
        state.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mousePressed(event: java.awt.event.MouseEvent) = trouble?.let(::goTo) ?: Unit
        })
    }

    private fun load() {
        saved = library.read(page.path).orEmpty()
        area.text = saved
        area.discardAllEdits()
        area.caretPosition = 0
        check()
    }

    private val isChanged get() = area.text != saved

    /** The line that something is wrong with. */
    private var trouble: Int? = null

    private fun goTo(line: Int) = try {
        area.caretPosition = area.getLineStartOffset((line - 1).coerceIn(0, area.lineCount - 1))
        area.requestFocusInWindow()
        Unit
    } catch (_: BadLocationException) {
    }

    /** Looks for mistakes, also in the selectors and in the flows that this one calls. */
    private fun check() {
        val text = area.text
        val path = page.path
        thread(isDaemon = true, name = "check") {
            var line: Int? = null
            val problem = try {
                val flow = FlowYaml.read(text)
                if (flow.steps.isNotEmpty()) FlowProgram.compile(path, { if (it == path) flow else library.load(it) }, program::selectorError)
                null
            } catch (e: FlowYaml.Error) {
                line = e.line
                e.message
            } catch (e: FlowProgram.Error) {
                if (e.file == path) line = e.line
                e.message!!.removePrefix("$path ")
            } catch (e: Exception) {
                e.message ?: "检查不了"
            }
            SwingUtilities.invokeLater { if (area.text == text) showState(problem, line) }
        }
    }

    private fun showState(problem: String?, line: Int?) {
        area.removeAllLineHighlights()
        trouble = line
        // The color of the current line would hide that of a mistake there
        area.highlightCurrentLine = line == null
        if (line != null) try {
            area.addLineHighlight((line - 1).coerceIn(0, area.lineCount - 1), java.awt.Color(0x4A2530))
        } catch (_: BadLocationException) {
        }
        val changed = if (isChanged) "还没有保存。" else ""
        state.text = if (problem == null) "$changed 没有错误" else "$changed$problem"
        state.foreground = if (problem == null) Look.MUTED else Look.DANGER
        if (game?.let { it.isRecording && !it.isInspecting } == true) state.text = "● 正在录制：在游戏里点一遍要做的事，点一下记一步。再点“完成录制”结束。${state.text}"
    }

    /** Returns whether it could be saved. Only what can be read again is taken. */
    fun save(): Boolean {
        if (!isChanged) return true
        try {
            library.save(page.path, area.text)
        } catch (e: FlowYaml.Error) {
            showState(e.message, e.line)
            goTo(e.line)
            Look.message(window, "还不能保存：${e.message}")
            return false
        }
        saved = area.text
        check()
        return true
    }

    /** Asks what to do with changes that haven't been saved. */
    fun leave(): Boolean {
        stopRecording()
        if (!isChanged) return true
        val options = arrayOf("保存", "不保存", "取消")
        val choice = javax.swing.JOptionPane.showOptionDialog(
            window, "“${page.title}”改过了，还没有保存。", "保存流程", javax.swing.JOptionPane.DEFAULT_OPTION, javax.swing.JOptionPane.PLAIN_MESSAGE,
            null, options, options[0],
        )
        if (choice == 1) load()
        return choice == 1 || choice == 0 && save()
    }

    /** Puts steps after the one that the cursor is in, with the same indentation. */
    private fun insert(steps: List<Step>) {
        // They are the only ones in there, so everything after the headline is about them
        val lines = FlowYaml.write(Flow(steps = steps.toMutableList())).lines().dropWhile { it != "步骤:" }.drop(1).filter(String::isNotEmpty)
        val all = area.text.lines()
        val current = area.caretLineNumber.coerceIn(0, all.lastIndex)
        val start = (current downTo 0).find { STEP.containsMatchIn(all[it]) && isAmongSteps(all, it) }
        if (start == null) {
            // There aren't any steps yet
            val text = area.text.replace(Regex("""(?m)^步骤:.*\n?"""), "").trimEnd()
            area.text = (if (text.isEmpty()) "" else "$text\n") + "步骤:\n" + lines.joinToString("\n") + "\n"
            area.caretPosition = area.document.length - 1
            return
        }
        val indent = all[start].takeWhile { it == ' ' }.length
        val end = (start + 1..all.lastIndex).find { line -> all[line].isNotBlank() && all[line].takeWhile { it == ' ' }.length <= indent } ?: all.size
        val last = (end - 1 downTo start).first { all[it].isNotBlank() }
        val offset = area.getLineEndOffset(last).let { if (last == all.lastIndex) it else it - 1 }
        val block = lines.joinToString("") { "\n" + " ".repeat(indent) + it.drop(2) }
        area.insert(block, offset)
        area.caretPosition = offset + block.length
    }

    /** Parameters can also have lists in them. */
    private fun isAmongSteps(lines: List<String>, line: Int) = (line downTo 0).any { lines[it].startsWith("步骤:") }

    /** Everything that a step can do, with an example for what it needs. */
    private fun stepMenu() = JPopupMenu().apply {
        for ((name, actions) in GROUPS) add(JMenu(name).apply {
            for (action in actions) add(item(action.word, action.about) { insert(listOf(exampleOf(action))) })
        })
        add(JMenu("自带功能").apply {
            for (function in GameFunction.entries) add(item(function.word, function.about) {
                val step = Step(Action.USE, mutableMapOf(Action.USE.word to function.word))
                if (function.params.isNotEmpty()) step.values["参数"] = function.params.associate { it.name to it.default }
                if (function.result.isNotEmpty()) step.values["存为"] = "结果"
                insert(listOf(step))
            })
        })
    }

    private fun item(word: String, about: String, action: () -> Unit) = JMenuItem("<html>$word&nbsp;&nbsp;<font color='#A6B8CF'>${Look.escape(about)}</font></html>").apply {
        addActionListener { action() }
    }

    private fun exampleOf(action: Action): Step {
        val step = Step(action)
        for (field in listOf(action.main) + action.fields.filter { it.isRequired }) exampleFor(field, action)?.let { step.values[field.key] = it }
        for (field in action.fields) if (field.kind == Kind.STEPS && field.key != "否则") step.values[field.key] = mutableListOf(Step(Action.NOTE, mutableMapOf(Action.NOTE.word to "在这里写步骤")))
        return step
    }

    private fun exampleFor(field: Field, action: Action): Any? = when (field.kind) {
        Kind.SELECTOR, Kind.SELECTORS -> "#名称"
        Kind.CONDITION -> Condition(Condition.Type.FOUND, "#名称")
        Kind.NUMBER -> if (action == Action.REPEAT) "3" else "1"
        Kind.TEXT -> if (field.isRequired) "内容" else null
        Kind.NAME -> "数量"
        Kind.LOOP -> Loop("位置", range = "1..3")
        Kind.FLOW -> "${FlowLibrary.BUILT_IN}/每日签到"
        else -> null
    }

    private val game get() = window.game

    private fun needGame(): OpenGame? {
        val game = game
        if (game == null) Look.message(window, "先打开一个游戏窗口，并在下面选中它")
        else if (!game.canClick) Look.message(window, "请等游戏连接并显示画面")
        else if (game.isRunning || game.isRecording && game.recordingToken !== token) Look.message(window, "“${game.account.title}”正在执行或录制，请等它结束")
        return game?.takeIf { it.canClick && !it.isRunning && (!it.isRecording || it.recordingToken === token) }
    }

    private var recording: OpenGame? = null
    private var token: Any? = null

    private fun toggleRecording() = if (recording == null) record() else stopRecording()

    /** Everything that the player clicks on in the game becomes a step at once. */
    fun record() {
        val game = needGame() ?: return
        stopRecording()
        recording = game
        record.text = "完成录制"
        game.record(pickOnly = false) { tap ->
            val best = tap.choices.firstOrNull()
            if (best == null) {
                state.text = "刚才点的东西认不出来，没有记下。可以手动补上"
                return@record
            }
            // The next time, something on the ground can be outside of the screen
            val actions = if (tap.isOnMap) listOf(Action.CENTER, Action.CLICK) else listOf(Action.CLICK)
            insert(actions.map { action -> Step(action, mutableMapOf(action.word to best.selector)).apply { tap.name?.let(::nameAfter) } })
        }
        token = game.recordingToken
        check()
    }

    private fun stopRecording() {
        recording?.takeIf { it.recordingToken === token }?.stopRecording()
        recording = null
        token = null
        record.text = "录制"
        check()
    }

    /** Has the player show something in the game, and writes how to select it. */
    private fun pick() {
        val game = needGame() ?: return
        stopRecording()
        state.text = "在“${game.account.title}”的窗口里点一下目标。只是指给我看，游戏不会有反应，可以先拖动画面"
        state.foreground = Look.TEAL
        game.record(pickOnly = true) { tap ->
            if (tap.choices.isEmpty()) {
                state.text = "认不出这个东西，请换个地方点"
                return@record
            }
            stopRecording()
            window.toFront()
            choose(tap)
        }
        recording = game
        token = game.recordingToken
    }

    private fun choose(tap: FlowRecorder.Tap) {
        if (tap.choices.size == 1) return write(tap.choices.single().selector)
        val menu = Look.menu(tap.choices.map { choice ->
            val rule = if (choice.rule.isEmpty()) "只有这一个" else "${choice.count} 个里选一个"
            "${choice.selector}    $rule" to { write(choice.selector) }
        })
        val place = runCatching { area.modelToView2D(area.caretPosition).bounds }.getOrDefault(java.awt.Rectangle(0, 0, 1, 20))
        menu.show(area, place.x, place.y + place.height)
    }

    /** The text within quotes that the cursor is in, by where it begins and ends. */
    private fun quoted(): IntRange? {
        val line = area.caretLineNumber
        val start = area.getLineStartOffset(line)
        val text = area.text.substring(start, area.getLineEndOffset(line))
        val column = area.caretPosition - start
        return QUOTED.findAll(text).map { it.range }.find { column in it.first..it.last + 1 }?.let { start + it.first..start + it.last }
            // It's most likely about the only one in the line
            ?: QUOTED.findAll(text).singleOrNull()?.range?.let { start + it.first..start + it.last }
    }

    private fun write(selector: String) {
        val text = "'${selector.replace("'", "''")}'"
        val range = quoted()
        if (range == null) area.replaceSelection(text) else area.replaceRange(text, range.first, range.last + 1)
        area.requestFocusInWindow()
    }

    /** Shows what the selector at the cursor finds in the game. */
    private fun locate() {
        val game = needGame() ?: return
        val range = quoted() ?: return Look.message(window, "先把光标放在一个带引号的选择器里")
        val selector = area.text.substring(range).removeSurrounding("'").replace("''", "'")
        val flow = runCatching { FlowYaml.read(area.text) }.getOrNull()
        val example = try {
            val names = flow?.paths.orEmpty().filterValues { it.type != Param.Type.GROUP }.mapValues { (_, param) -> param.example }
            Selectors.resolve(FlowProgram.PLACEHOLDER.replace(selector) { Selectors.escape(names[it.groupValues[1].trim()] ?: "1") })
        } catch (e: IllegalArgumentException) {
            return Look.message(window, e.message ?: "看不懂这个选择器")
        }
        game.find(example).whenComplete { answer, _ ->
            SwingUtilities.invokeLater {
                val places = try {
                    JSONArray(answer.orEmpty()).let { found -> List(found.length()) { found.getJSONObject(it).getJSONArray("rect") } }
                } catch (_: JSONException) {
                    emptyList()
                }
                state.text = "在“${game.account.title}”里找到 ${places.size} 个"
                state.foreground = if (places.size == 1) Look.TEAL else Look.GOLD
                game.mark(places.map { place -> List(4) { place.getInt(it) } })
                if (places.isNotEmpty()) game.showWindow()
            }
        }
    }

    private companion object {
        const val CHECK_DELAY = 400
        val STEP = Regex("""^ *- """)
        val QUOTED = Regex("""'(?:[^']|'')*'""")
        val FONTS = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().availableFontFamilyNames.toSet()
        val GROUPS = listOf(
            "操作" to listOf(Action.CLICK, Action.OPEN, Action.SHOW, Action.TAKE, Action.TYPE, Action.CLOSE, Action.CENTER),
            "等待" to listOf(Action.WAIT, Action.VANISH, Action.PAUSE),
            "判断和重复" to listOf(Action.IF, Action.EACH, Action.REPEAT, Action.WHILE, Action.LEAVE, Action.STOP),
            "其它" to listOf(Action.CALL, Action.READ, Action.LOCATE, Action.NOTE),
        )
    }
}

/** Explains what flows can do. It's made from the same descriptions that they are checked with. */
class HelpWindow(owner: Component) : javax.swing.JFrame("流程可以做什么") {
    init {
        iconImages = Look.logo
        val list = Look.column().pad(14, 20)
        list.addBelow(Look.hint("流程是一个 YAML 文本：开头是参数，后面是步骤。手机和电脑用的是同一种，可以互相导入。", Look.TEXT, 560))
        fun section(title: String) = list.addBelow(Look.label(title, Look.GOLD, 15f, isBold = true), 18)
        fun entry(word: String, about: String, details: Map<String, String> = emptyMap()) {
            list.addBelow(Look.row(Look.label(word, Look.TEAL, isBold = true), Look.label(about)), 8)
            for ((key, text) in details) list.addBelow(Look.hint("$key：$text", width = 560), 1, 20)
        }
        section("步骤")
        for (action in Action.entries) {
            val fields = action.fields.filter { it.key != Step.TITLE && it.key != Step.FAILED }
            entry(action.word, action.about, fields.associate { it.key to it.about })
        }
        section("自带的功能，写在“${Action.USE.word}”后面")
        for (function in GameFunction.entries) {
            val details = function.params.associate { it.name to it.about } + ("结果" to function.result)
            entry(function.word, function.about, details.filterValues { it.isNotEmpty() })
        }
        section("条件")
        for (type in Condition.Type.entries) entry(type.word, type.about)
        section("没成功时，写在“${Step.FAILED}”后面")
        for (failure in Failure.entries) entry(failure.word, failure.about)
        section("快捷写法，可以代替选择器")
        for (shortcut in Selectors.SHORTCUTS) entry("${shortcut.name}(${shortcut.example})", shortcut.about)
        section("选择器")
        list.addBelow(Look.hint(SELECTORS, Look.TEXT, 560), 6)
        contentPane.add(Look.scroll(list))
        setSize(680, 760)
        setLocationRelativeTo(owner)
    }

    private companion object {
        const val SELECTORS = "#名称　.资源类　[text=领取]　[picture=图片]　[_lvl>=5]\n" +
            "A B：A 里面的 B　A > B：直接在 A 里的 B　A, B：两种都算\n" +
            ":has(…) 里面有　:not(…) 不是　:gray 灰色的　:direct 能直接点到的\n" +
            "放在最后，从几个里选一个：:first :last :top :bottom :left :right :nth(2) :max(_lvl) :min(_lvl) :random\n" +
            "\${参数名} 会换成参数的值，数字还可以写 \${数+1}。不确定怎么写时，用“指选”在游戏里点一下目标。\n" +
            "随时可以用的名字：\${小时}、\${分钟}、\${星期}，按北京时间。条件里写成 \$小时 >= 20"
    }
}
