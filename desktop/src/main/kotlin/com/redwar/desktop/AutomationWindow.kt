package com.redwar.desktop

import com.formdev.flatlaf.util.SystemFileChooser
import com.redwar.core.Account
import com.redwar.core.Action
import com.redwar.core.Flow
import com.redwar.core.FlowLibrary
import com.redwar.core.FlowLibrary.Companion.BUILT_IN
import com.redwar.core.FlowLibrary.Companion.OTHERS
import com.redwar.core.FlowProgram
import com.redwar.core.FlowRunner
import com.redwar.core.FlowText
import com.redwar.core.FlowYaml
import com.redwar.core.Preset
import com.redwar.desktop.Look.addBelow
import com.redwar.desktop.Look.onClick
import com.redwar.desktop.Look.pad
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.Rectangle
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.io.File
import java.io.IOException
import javax.swing.BorderFactory
import javax.swing.JComponent
import javax.swing.JFrame
import javax.swing.JPanel
import javax.swing.JSplitPane

/**
 * Everything about flows: at the left the presets and all flows in their groups, at the right the chosen one of them, and below that the games
 * to run it in.
 */
class AutomationWindow(private val owner: MainWindow, private val program: Program) : JFrame("红警多开 · 自动化") {
    /** Something at the left side, along with what there is about it. */
    abstract class Page {
        abstract val title: String
        abstract fun show(): JComponent

        /** What to run in the game of an account, or null if there's something wrong with it. */
        abstract fun tasksFor(account: Account): List<FlowRunner.Task>?

        /** What that takes of the player's things. */
        abstract fun costsFor(account: Account): List<String>

        /** Whether it's fine to go to another page. */
        open fun leave() = true
    }

    private val library = program.library
    private val list = Look.column().pad(8, 10, 12)

    /** It takes the focus when what has had it goes away. Whatever would get it otherwise could be changed by accident. */
    private val body = JPanel(BorderLayout()).apply { isFocusable = true }
    private val foot = JPanel(BorderLayout(10, 0)).apply { pad(10, 14) }
    private var page: Page = PresetPage(this, program, FlowLibrary.DEFAULT)

    /** The games to run it in. */
    private val targets = linkedSetOf<Account>()

    /** The groups that only show their name. */
    private val folded = mutableSetOf<String>()

    init {
        iconImages = Look.logo
        defaultCloseOperation = DO_NOTHING_ON_CLOSE
        addWindowListener(object : WindowAdapter() {
            override fun windowClosing(event: WindowEvent) {
                if (page.leave()) isVisible = false
            }
        })
        owner.tray.take(this)
        contentPane = JPanel(BorderLayout()).apply {
            add(JSplitPane(JSplitPane.HORIZONTAL_SPLIT, side(), body).apply {
                border = BorderFactory.createMatteBorder(0, 0, 1, 0, Look.LINE)
                dividerSize = 5
                dividerLocation = 230
                isContinuousLayout = true
            })
            add(foot, BorderLayout.SOUTH)
        }
        minimumSize = Dimension(780, 480)
        size = Dimension(1060, 720)
        val place = program.settings.placeOf(PLACE)
        if (place != null) bounds = place.let { (x, y, width, height) -> Rectangle(x, y, width, height) } else setLocationRelativeTo(owner)
    }

    private fun side() = JPanel(BorderLayout()).apply {
        minimumSize = Dimension(190, 0)
        add(Look.scroll(list))
        val create = Look.button("创建流程", "add", Look.TEAL) {}
        create.addActionListener { Look.showMenu(create, waysTo(OTHERS) + ("新建分组" to ::addGroup)) }
        add(Look.row(create).pad(8, 12), BorderLayout.SOUTH)
    }

    /** Without any games, it's about the flows themselves. */
    fun open(games: List<Account>) {
        targets.clear()
        targets += games.ifEmpty { program.games.keys.toList() }
        refresh()
        bringBack()
    }

    override fun setVisible(isVisible: Boolean) {
        if (!isVisible) program.settings.setPlace(PLACE, bounds.run { listOf(x, y, width, height) })
        super.setVisible(isVisible)
    }

    /** The game to try things out in. */
    val game get() = (targets.toList() + program.games.keys).firstNotNullOfOrNull(program.games::get)

    /** Shows everything again after something has changed. */
    fun refresh() {
        list.removeAll()
        list.addBelow(Look.label("一键收菜", Look.TEAL, isBold = true).pad(4, 4))
        if (program.accounts.all.size > 1) addRow(OwnPage.NAME, isChosen = page is OwnPage) { OwnPage(this, program) }
        for (preset in library.presets) addRow(preset, isChosen = (page as? PresetPage)?.title == preset) { PresetPage(this, program, preset) }
        list.addBelow(Look.link("新建预设", icon = "add") { create(Preset()) }.pad(5, 12))
        for (group in library.groups) {
            val names = library.namesIn(group)
            val isFolded = group in folded
            list.addBelow(JPanel(BorderLayout()).apply {
                isOpaque = false
                pad(0, 4, 0, 0)
                add(Look.label("$group  ${names.size}", Look.GOLD, isBold = true).apply {
                    icon = Look.icon(if (isFolded) "next" else "open", Look.GOLD, 12)
                    cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
                    onClick {
                        if (!folded.remove(group)) folded += group
                        refresh()
                    }
                })
                if (group != BUILT_IN) add(Look.iconButton("more", "分组操作") { Look.showMenu(it, optionsOf(group)) }, BorderLayout.EAST)
                preferredSize = Dimension(0, 30)
            }, 8)
            if (isFolded) continue
            if (names.isEmpty()) list.addBelow(Look.label("还没有流程", Look.MUTED, 12f).pad(3, 14))
            for (name in names) {
                val path = "$group/$name"
                addRow(name, if (library.isChanged(path)) "已修改" else "", (page as? FlowPage)?.path == path) { FlowPage(this, program, path) }
            }
        }
        list.revalidate()
        list.repaint()
        showPage()
        refreshFoot()
    }

    private fun addRow(name: String, about: String = "", isChosen: Boolean, open: () -> Page) = list.addBelow(RowPanel().apply {
        pad(5, 12)
        this.isChosen = isChosen
        add(Look.label(name))
        if (about.isNotEmpty()) add(Look.label(about, Look.MUTED, 11f), BorderLayout.EAST)
        onClick { if (!isChosen && page.leave()) show(open()) }
    }, 1)

    fun show(page: Page) {
        this.page = page
        refresh()
    }

    fun openFlow(path: String) {
        if (page.leave()) show(FlowPage(this, program, path))
    }

    private fun showPage() {
        body.requestFocusInWindow()
        body.removeAll()
        body.add(page.show())
        body.revalidate()
        body.repaint()
    }

    /** Has to be called whenever a game was opened or closed, or when it begins or ends to run something. */
    fun refreshFoot() {
        targets.retainAll(program.games.keys)
        foot.removeAll()
        val chips = program.games.entries.map { (account, game) ->
            Look.chip(account.title + if (game.isRunning) "（执行中）" else if (game.isInspecting) "（调试中）" else if (game.isRecording) "（录制中）" else "", account in targets) {
                if (!targets.remove(account)) targets += account
                refreshFoot()
            }
        }
        val about = if (chips.isEmpty()) "打开游戏窗口以后，就可以在这里选择在哪些账号上执行" else "在这些账号上执行："
        foot.add(Look.row(Look.label(about, Look.MUTED, 12f)), BorderLayout.WEST)
        foot.add(Look.flow(chips))
        val hasTargets = targets.any { account -> program.games[account]?.let { !it.isRunning && !it.isRecording } == true }
        foot.add(Look.row(
            Look.button("预览", color = Look.BLUE) { start(isTrial = true) }.apply { isEnabled = hasTargets },
            Look.button("执行", "play", Look.TEAL, isMain = true) { start(isTrial = false) }.apply { isEnabled = hasTargets },
        ), BorderLayout.EAST)
        foot.revalidate()
        foot.repaint()
    }

    /** Has the flows of the current page be done in all of the chosen games at the same time. */
    private fun start(isTrial: Boolean) {
        if (!page.leave()) return
        val games = targets.mapNotNull(program.games::get).filter { !it.isRunning && !it.isRecording }
        val tasks = try {
            games.map { game -> game to (page.tasksFor(game.account) ?: return) }
        } catch (e: FlowProgram.Error) {
            Look.message(this, "流程有错：${e.message}")
            return openFlow(e.file)
        }
        val busy = tasks.filter { it.second.isNotEmpty() }
        if (busy.isEmpty()) return Look.message(this, "还没有勾选流程")
        val names = busy.joinToString("、") { it.first.account.title }
        if (isTrial) {
            // In those that come with the program, clicks only lead from one window to another
            val clicks = busy.flatMap { it.second }.map { it.program }.distinctBy { it.name }
                .filter { flow -> !library.isBuiltIn(flow.name) && flow.steps.any { it.action == Action.CLICK } }
            val note = clicks.joinToString("、") { "“${FlowLibrary.nameOf(it.name)}”" }
            if (clicks.isNotEmpty() && !Look.confirm(this, "预览", "预览只跳过“领取”步骤。${note}里有“点击”步骤，预览时也会真的点。", "继续预览")) return
        } else {
            val count = busy.maxOf { it.second.size }
            val what = if (count == 1) "“${page.title}”" else "“${page.title}”的 $count 个流程"
            val costs = busy.flatMap { page.costsFor(it.first.account) }.distinct()
            val warning = if (costs.isEmpty()) "" else "\n会消耗：${costs.joinToString("、")}。"
            val message = "在 $names 上执行$what。$warning\n勋章变少会立即停止，但已经点过的不能撤回。使用辅助功能有账号风险。"
            if (!Look.confirm(this, "开始执行", message, "开始")) return
        }
        for ((game, own) in busy) game.run(own, isTrial, page.title)
    }

    private fun waysTo(group: String): List<Pair<String, () -> Unit>> = listOf(
        "空白流程" to { create(group) },
        "录制（在游戏里点一遍）" to { create(group, isRecorded = true) },
        "从剪贴板导入" to ::paste,
        "从文件导入…" to ::import,
    )

    private fun addGroup() {
        Look.prompt(this, "新建分组", hint = "分组的名字") { library.addGroup(it) }
        refresh()
    }

    private fun optionsOf(group: String): List<Pair<String, () -> Unit>> = buildList {
        add("在这个分组里新建流程" to { create(group) })
        if (group == OTHERS) return@buildList
        add("分组改名" to {
            Look.prompt(this@AutomationWindow, "分组改名", group) { library.renameGroup(group, it) }
            refresh()
        })
        add("删除分组" to {
            val count = library.namesIn(group).size
            val rest = if (count == 0) "" else "里面的 $count 个流程会移到“$OTHERS”。"
            if (Look.confirm(this@AutomationWindow, "删除分组", "将删除“$group”。$rest", "删除")) library.deleteGroup(group)
            refresh()
        })
    }

    private fun create(group: String, isRecorded: Boolean = false) {
        if (isRecorded && game == null) return Look.message(this, "先打开一个游戏窗口，才能录制")
        val name = FlowLibrary.nameOf(library.freePath(group, if (isRecorded) "录制的流程" else "新流程"))
        Look.prompt(this, "创建流程", name, "流程的名字") {
            require(FlowLibrary.isValid(it)) { "名称不能有 / \\ : * ? \" < > |，最多 40 个字" }
            val path = "$group/$it"
            require(path !in library) { "已经有同名的流程了" }
            library.save(path, FlowYaml.write(Flow()))
            openFlow(path)
            (page as? FlowPage)?.run { if (isRecorded) record() }
        }
    }

    /** A flow from elsewhere is only shown, not run. */
    private fun adopt(name: String, flow: Flow) {
        val path = library.freePath(OTHERS, name)
        library.save(path, FlowYaml.write(flow))
        openFlow(path)
        val calls = flow.allSteps.filter { it.action == Action.CALL }.mapNotNull { it.text() }.distinct()
        val missing = calls.filterNot { runCatching { it in library }.getOrDefault(false) }
        val rest = if (missing.isEmpty()) "执行前请看一下它会做什么。" else "它要调用的这些还没有，请让对方也发过来：\n" + missing.joinToString("\n") { "· $it" }
        Look.message(this, "已导入到“$OTHERS”。$rest")
    }

    private fun tryImport(action: () -> Pair<String, Flow>) = try {
        action().let { (name, flow) -> adopt(name, flow) }
    } catch (e: FlowYaml.Error) {
        Look.message(this, "这不是能识别的流程：${e.message}")
    } catch (e: IllegalArgumentException) {
        Look.message(this, e.message ?: "导入不了")
    } catch (e: IOException) {
        Look.message(this, "读不了这个文件：${e.message}")
    }

    private fun paste() = tryImport {
        val text = runCatching { toolkit.systemClipboard.getData(java.awt.datatransfer.DataFlavor.stringFlavor) as String }.getOrDefault("")
        require(FlowText.isLikely(text)) { "剪贴板里没有流程的文本。先复制别人发来的整段文字" }
        FlowText.read(FlowText.clean(text)).let { (name, flow) -> (name ?: "导入的流程") to flow }
    }

    private fun import() {
        val chooser = SystemFileChooser().apply { fileFilter = SystemFileChooser.FileNameExtensionFilter("流程（yaml、yml、txt）", "yaml", "yml", "txt") }
        if (chooser.showOpenDialog(this) != SystemFileChooser.APPROVE_OPTION) return
        val file: File = chooser.selectedFile
        tryImport { FlowText.adopt(file.name, FlowText.decode(file.inputStream())) { library.load("$BUILT_IN/$it") } }
    }

    fun create(preset: Preset) {
        Look.prompt(this, "新建预设", hint = "预设的名字，例如：早上收菜") {
            library.addPreset(it, preset)
            show(PresetPage(this, program, it))
        }
    }

    /** Runs something that can fail because of what's in the library. */
    fun safely(action: () -> Unit) = try {
        action()
        true
    } catch (e: Exception) {
        Look.message(this, e.message ?: "没有成功")
        false
    }

    private companion object {
        const val PLACE = "automation"
    }
}

/** Has each account use the preset that was chosen for it. */
class OwnPage(private val window: AutomationWindow, private val program: Program) : AutomationWindow.Page() {
    override val title get() = NAME

    override fun show(): JComponent = Look.scroll(Look.column().pad(18, 22).apply {
        addBelow(Look.label("各用各的预设", size = 18f, isBold = true))
        addBelow(Look.hint("一起执行时，每个账号用自己的预设。预设里勾哪些流程、选什么参数，在左边点开它修改。"), 4)
        for (login in program.accounts.logins) for (account in program.accounts.of(login)) {
            addBelow(Look.label(account.title, isBold = true), 14)
            addBelow(Look.flow(program.library.presets.map { preset ->
                Look.chip(preset, preset == account.preset) {
                    account.preset = preset
                    program.accounts.save()
                    window.refresh()
                }
            }))
        }
    })

    override fun tasksFor(account: Account) = PresetPage.tasksOf(program, account.preset)
    override fun costsFor(account: Account) = PresetPage.costsOf(program, account.preset)

    companion object {
        const val NAME = "各用各的预设"
    }
}

/** The flows of a preset, with checkmarks for them and what there is to choose about each of them. */
class PresetPage(private val window: AutomationWindow, private val program: Program, override var title: String) : AutomationWindow.Page() {
    private val library = program.library
    private var preset = library.loadPreset(title)
    private val isDefault get() = title == FlowLibrary.DEFAULT
    private var place = 0
    private var scroll = Look.scroll(JPanel())

    private fun save() {
        window.safely { library.savePreset(title, preset) }
    }

    private fun change(action: () -> Unit) {
        action()
        save()
        window.refresh()
    }

    /** Has the accounts that use this preset use another one. */
    private fun replaceInAccounts(preset: String) {
        for (account in program.accounts.all) if (account.preset == title) account.preset = preset
        program.accounts.save()
    }

    private val options: List<Pair<String, () -> Unit>>
        get() = buildList {
            add("复制成新预设" to { window.create(library.loadPreset(title)) })
            if (isDefault) {
                add("恢复默认的勾选和选项" to { change { preset = library.usualDefault() } })
                return@buildList
            }
            add("改名" to {
                Look.prompt(window, "预设改名", title) {
                    library.renamePreset(title, it)
                    replaceInAccounts(it)
                    title = it
                }
                window.refresh()
            })
            add("删除预设" to {
                if (Look.confirm(window, "删除预设", "将删除“$title”。里面的流程本身不会删除。", "删除")) {
                    library.deletePreset(title)
                    replaceInAccounts(FlowLibrary.DEFAULT)
                    window.show(PresetPage(window, program, FlowLibrary.DEFAULT))
                }
            })
        }

    override fun show(): JComponent {
        place = scroll.verticalScrollBar.value
        preset = library.loadPreset(title)
        val list = Look.column().pad(18, 22)
        val isAll = preset.items.isNotEmpty() && preset.items.all { it.isOn }
        list.addBelow(JPanel(BorderLayout()).apply {
            isOpaque = false
            add(Look.label(title, size = 18f, isBold = true))
            val all = Look.link(if (isAll) "全不选" else "全选") { change { preset.items.forEach { it.isOn = !isAll } } }
            add(Look.row(all, Look.iconButton("more", "更多") { Look.showMenu(it, options) }), BorderLayout.EAST)
        })
        list.addBelow(Look.hint("勾选要做的事，按从上到下的顺序做完。"), 2)
        for (item in preset.items) list.addBelow(cardFor(item), 7)
        if (preset.items.isEmpty()) list.addBelow(Look.hint("还没有流程。"), 14)
        if (!isDefault) list.addBelow(Look.row(Look.button("添加流程", "add", Look.TEAL, onClick = ::addFlows)), 12)
        scroll = Look.scroll(list)
        javax.swing.SwingUtilities.invokeLater { scroll.verticalScrollBar.value = place }
        return scroll
    }

    private fun flowOf(item: Preset.Item): Any = try {
        library.load(item.flow) ?: "找不到这个流程"
    } catch (e: FlowYaml.Error) {
        "流程有错：${e.message}"
    }

    private fun cardFor(item: Preset.Item): JComponent {
        val flow = flowOf(item)
        val name = FlowLibrary.nameOf(item.flow)
        return RowPanel(Look.RAISED.darker()).apply {
            layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS)
            pad(6, 10, 8, 6)
            addBelow(JPanel(BorderLayout()).apply {
                isOpaque = false
                add(Look.checkBox(name, item.isOn) { change { item.isOn = it } }.apply { font = font.deriveFont(java.awt.Font.BOLD) })
                val notes = listOfNotNull<Component>(
                    if (library.isBuiltIn(item.flow)) null else Look.label(FlowLibrary.groupOf(item.flow), Look.MUTED, 12f),
                    if (library.isChanged(item.flow)) Look.label("已修改", Look.GOLD, 12f) else null,
                    Look.iconButton("more", "更多") { Look.showMenu(it, optionsOf(item)) },
                )
                add(Look.row(*notes.toTypedArray()), BorderLayout.EAST)
            })
            if (flow !is Flow) addBelow(Look.hint("$flow", Look.DANGER), 0, 26)
            else if (item.isOn) ParamForm(flow, item.args, window::game, ::save, window::refresh).addTo(this, 26)
        }
    }

    private fun optionsOf(item: Preset.Item): List<Pair<String, () -> Unit>> = buildList {
        val index = preset.items.indexOf(item)
        fun move(to: Int) = change { preset.items.add(to, preset.items.removeAt(index)) }
        val usual = if (isDefault) library.usualItem(FlowLibrary.nameOf(item.flow)).args else emptyMap()
        add("查看或修改这个流程" to { window.openFlow(item.flow) })
        if (item.args != usual) add("选项恢复默认" to {
            change {
                item.args.clear()
                item.args += usual
            }
        })
        if (isDefault) return@buildList
        if (index > 0) add("上移" to { move(index - 1) })
        if (index < preset.items.lastIndex) add("下移" to { move(index + 1) })
        add("移出预设" to { change { preset.items.removeAt(index) } })
    }

    private fun addFlows() {
        val chosen = linkedSetOf<String>()
        val list = Look.column()
        for (group in library.groups) {
            val names = library.namesIn(group)
            if (names.isEmpty()) continue
            list.addBelow(Look.label(group, Look.GOLD, isBold = true), 8)
            list.addBelow(Look.flow(names.map { flow ->
                val path = "$group/$flow"
                Look.chip(flow, false) { if (!chosen.remove(path)) chosen += path }
            }), 2)
        }
        val content = Look.scroll(list).apply { preferredSize = Dimension(520, 420) }
        val options = arrayOf("添加", "取消")
        val choice = javax.swing.JOptionPane.showOptionDialog(
            window, content, "添加到“$title”", javax.swing.JOptionPane.DEFAULT_OPTION, javax.swing.JOptionPane.PLAIN_MESSAGE, null, options, options[0],
        )
        if (choice == 0 && chosen.isNotEmpty()) change { preset.items += chosen.map { Preset.Item(it) } }
    }

    override fun tasksFor(account: Account) = tasksOf(program, title)
    override fun costsFor(account: Account) = costsOf(program, title)

    companion object {
        private fun presetOf(program: Program, preset: String) =
            program.library.run { loadPreset(if (preset in presets) preset else FlowLibrary.DEFAULT) }

        fun tasksOf(program: Program, preset: String) = presetOf(program, preset).tasks(program::compile)

        /** Only makes sense if all of them could be compiled. */
        fun costsOf(program: Program, preset: String) =
            presetOf(program, preset).enabled.flatMap { item -> program.library.load(item.flow)?.let { ParamForm.costsOf(it, item.args) }.orEmpty() }
    }
}
