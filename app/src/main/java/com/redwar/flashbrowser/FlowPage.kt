package com.redwar.flashbrowser

import android.content.Context
import android.view.View
import android.widget.LinearLayout
import androidx.core.content.edit
import com.redwar.core.Action
import com.redwar.core.Flow
import com.redwar.core.FlowLibrary
import com.redwar.core.FlowLibrary.Companion.BUILT_IN
import com.redwar.core.FlowLibrary.Companion.OTHERS
import com.redwar.core.FlowProgram
import com.redwar.core.FlowRunner
import com.redwar.core.FlowYaml
import com.redwar.core.Loop
import com.redwar.core.Param
import com.redwar.core.Selectors
import com.redwar.core.Step
import com.redwar.flashbrowser.SheetViews.Companion.addBelow
import com.redwar.flashbrowser.SheetViews.Companion.addWide
import com.redwar.flashbrowser.SheetViews.Companion.shortenTo
import org.json.JSONObject

/** Shows a flow, and everything there is to do about it. */
class FlowPage(host: AutomationView, val editor: FlowEditor) : SheetPage(host) {
    override val title get() = FlowLibrary.nameOf(editor.path)
    override val note get() = editor.note
    override val place get() = editor.path
    override val options get() = editor.options
    override val undo: (() -> Unit)? get() = if (editor.canUndo) editor::undo else null
    override fun show(list: LinearLayout) = editor.show(list)
    override fun showActions(bar: LinearLayout) = editor.showActions(bar)

    override fun onStep(flow: String, file: String, line: Int) {
        if (editor.path == file) editor.follow(line)
    }

    override fun onProblem(flow: String, text: String, file: String?, line: Int) {
        if (editor.path == file) editor.showTrouble(line, text)
    }

    override fun onEnd() = editor.follow(0)
}

/** Has the player choose flows for something else. */
class ChooseFlowsPopup(
    host: AutomationView,
    override val title: String,
    private val isSingle: Boolean = false,
    private val onChosen: (List<String>) -> Unit,
) : SheetPopup(host) {
    private val chosen = linkedSetOf<String>()

    override fun show(list: LinearLayout) {
        for (group in host.library.groups) {
            val names = host.library.namesIn(group)
            if (names.isEmpty()) continue
            list.addBelow(views.caption(group))
            list.addBelow(views.chips(names.map { name ->
                val path = "$group/$name"
                views.chip(name, path in chosen, R.color.drawer_teal) {
                    if (!chosen.remove(path)) chosen += path
                    if (isSingle) finish() else host.popups.refresh()
                }
            }))
        }
    }

    override fun showActions(bar: LinearLayout) {
        if (chosen.isEmpty() || isSingle) return
        bar.addWide(views.button("添加 ${chosen.size} 个", R.drawable.sheet_add, R.color.drawer_teal, isMain = true, onClick = ::finish))
    }

    private fun finish() {
        if (!host.safely { onChosen(chosen.toList()) }) return
        close()
        host.refresh()
    }
}

/**
 * A flow that's shown with its parameters and steps, so that everything about it can be changed. Each change is saved at once. For a flow
 * that comes with the app, that makes a copy.
 */
class FlowEditor(private val host: AutomationView, path: String) {
    var path = path
        private set
    private val views = host.views
    private val library = host.library
    private val isBuiltIn get() = library.isBuiltIn(path)
    private var text = ""
    private val past = ArrayDeque<String>()
    val canUndo get() = past.isNotEmpty()

    /** What's wrong with the file, if it can't be understood. */
    private var mistake: String? = null
    var flow = Flow()
        private set

    /** Where each of the steps is in the file, in the same order. */
    private var lines = emptyList<Int>()

    /** What was chosen for the parameters when it was last run from here. */
    val args = loadArgs()
    private val lastArgs get() = host.context.getSharedPreferences("flow_args", Context.MODE_PRIVATE)
    private fun loadArgs(): MutableMap<String, String> {
        val saved = lastArgs.getString(path, null)?.let(::JSONObject) ?: return mutableMapOf()
        return saved.keys().asSequence().associateWithTo(mutableMapOf(), saved::getString)
    }

    /** Has them still be there the next time. */
    fun saveArgs() = lastArgs.edit { if (args.isEmpty()) remove(path) else putString(path, JSONObject(args as Map<*, *>).toString()) }
    private var showsParams: Boolean? = null
    private val list = StepList(host, this)

    /** The step that has just come to its place, which has to be pointed out once. */
    var fresh: Step? = null

    /** The step that didn't work the last time, and why. */
    var troubled: Step? = null
        private set
    var trouble = ""
        private set

    init {
        load()
    }

    private fun load() {
        text = library.read(path).orEmpty()
        troubled = null
        try {
            flow = FlowYaml.read(text)
            lines = flow.allSteps.map { it.line }
            mistake = null
        } catch (e: FlowYaml.Error) {
            flow = Flow()
            lines = emptyList()
            mistake = e.message
        }
    }

    val note get() = when {
        library.isChanged(path) -> "$BUILT_IN · 已修改"
        else -> FlowLibrary.groupOf(path)
    }

    private fun stepAt(line: Int) = lines.indexOfLast { it in 1..line }.let(flow.allSteps::getOrNull)

    /** A run has got to this line, or has ended. */
    fun follow(line: Int) = list.follow(stepAt(line))

    fun showTrouble(line: Int, reason: String) {
        troubled = stepAt(line)
        trouble = reason
    }

    val options: List<Pair<String, () -> Unit>>
        get() = buildList {
            if (library.isChanged(path)) add("还原成内置的样子　删除你的修改" to ::restore)
            add("流程说明　${flow.about.ifEmpty { "一句话说明它做什么" }}" to {
                host.dialogs.prompt("流程说明", flow.about, "一句话说明它做什么") { change { flow.about = it } }
            })
            add("时限　最多运行 ${flow.maxTime} 分钟" to {
                host.dialogs.prompt("时限", "${flow.maxTime}", "超过这么多分钟就停止，1 到 ${Flow.MAX_TIME}", isNumber = true) { text ->
                    val minutes = requireNotNull(text.toIntOrNull()?.takeIf { it in 1..Flow.MAX_TIME }) { "请写 1 到 ${Flow.MAX_TIME} 之间的整数" }
                    change { flow.maxTime = minutes }
                }
            })
            add("编辑源码　直接改 YAML 文本" to ::editSource)
            if (!isBuiltIn) {
                add("改名" to { host.dialogs.prompt("流程改名", FlowLibrary.nameOf(path)) { moveTo("${FlowLibrary.groupOf(path)}/$it") } })
                add("移到其它分组" to ::chooseGroup)
            }
            add("复制一份" to {
                val copy = library.freePath(if (isBuiltIn) OTHERS else FlowLibrary.groupOf(path), FlowLibrary.nameOf(path))
                if (host.safely { library.save(copy, text) }) {
                    host.openFlow(copy, isInstead = true)
                    host.dialogs.message("已复制到“${FlowLibrary.groupOf(copy)}”")
                }
            })
            add("导出　复制成文本、分享，或者存成文件" to { host.export(path, text) })
            if (!isBuiltIn) add("删除流程" to ::deleteFlow)
            add("流程可以做什么　动作、条件和选择器的说明" to { host.popup(HelpPopup(host)) })
        }

    private fun restore() = host.dialogs.confirm("还原内置流程", "将删除你的副本，恢复成应用自带的“${FlowLibrary.nameOf(path)}”。", "还原") {
        host.safely { library.restore(path) }
        past.clear()
        load()
        host.refresh()
    }

    private fun moveTo(newPath: String) {
        library.move(path, newPath)
        lastArgs.edit { remove(path) }
        path = newPath
        saveArgs()
        host.refresh()
    }

    private fun chooseGroup() {
        val groups = library.groups - BUILT_IN - FlowLibrary.groupOf(path)
        if (groups.isEmpty()) return host.dialogs.message("还没有其它分组，可以先在“运行流程”里点“创建流程”新建")
        host.choose(null, "移到", groups) { index -> host.safely { moveTo("${groups[index]}/${FlowLibrary.nameOf(path)}") } }
    }

    private fun deleteFlow() {
        val callers = library.callersOf(path)
        val warning = if (callers.isEmpty()) "" else "\n${callers.joinToString("、", transform = FlowLibrary::nameOf)} 还在调用它，删除后会无法执行。"
        host.dialogs.confirm("删除流程", "将删除“${FlowLibrary.nameOf(path)}”，并把它移出所有预设。$warning", "删除") {
            host.safely { library.delete(path) }
            lastArgs.edit { remove(path) }
            host.onDeleted(path)
        }
    }

    private fun remember() {
        past.addLast(text)
        if (past.size > MAX_UNDO) past.removeFirst()
    }

    private fun editSource() = host.dialogs.edit("${FlowLibrary.nameOf(path)} · 源码", text) { new ->
        if (new == text) return@edit
        library.save(path, new)
        remember()
        load()
        host.refresh()
    }

    /** Changes something about the [flow]. If that doesn't make sense, everything stays as it was. */
    fun change(fresh: Step? = null, action: () -> Unit) {
        action()
        val new = FlowYaml.write(flow)
        if (new != text) {
            if (host.safely { library.save(path, new) }) {
                remember()
                text = new
                lines = FlowYaml.read(new).allSteps.map { it.line }
            } else {
                host.popups.closeAll()
                load()
            }
        }
        troubled = null
        this.fresh = fresh
        host.refresh()
    }

    fun undo() {
        val previous = past.removeLastOrNull() ?: return
        host.safely { library.save(path, previous) }
        load()
        host.refresh()
    }

    fun move(step: Step, block: MutableList<Step>, index: Int) = change(step) { flow.move(step, block, index) }

    fun insert(block: MutableList<Step>, index: Int, step: Step) = change(step) { block.add(index.coerceAtMost(block.size), step) }

    fun duplicate(step: Step) {
        val copy = FlowYaml.copyOf(step)
        val block = flow.blockOf(step)
        insert(block, block.indexOfFirst { it === step } + 1, copy)
    }

    /** That can be undone, so there's no need to ask. */
    fun delete(step: Step) {
        change { flow.remove(step) }
        host.dialogs.message("已删除，点“撤销”可以恢复")
    }

    fun edit(step: Step) = host.popup(StepPopup(host, this, step))

    /** Names that can be used in the steps, along with an example for each. */
    val examples: Map<String, String>
        get() = flow.paths.filterValues { it.type != Param.Type.GROUP }.mapValues { (_, param) -> param.example } +
            flow.allSteps.mapNotNull { it.loop() }.associate { loop ->
                val items = flow.paths[loop.source]?.options ?: loop.items
                loop.name to (items.values.firstOrNull() ?: loop.range.substringBefore("..").trim())
            }

    /** The names of what's read by a step. */
    val variables get() = flow.allSteps.mapNotNull { it.text("存为") }.distinct()

    /** Uses examples for the names in a selector, so that it can be tried. Returns null if that's not possible. */
    fun exampleOf(selector: String): String? = try {
        val names = examples
        Selectors.resolve(FlowProgram.PLACEHOLDER.replace(selector) { Selectors.escape(names.getValue(it.groupValues[1].trim())) })
    } catch (_: RuntimeException) {
        null
    }

    // What's recorded, and where the next of it goes

    private var recordedIn = flow.steps
    private var recordedAt = 0
    private val recorded = ArrayDeque<List<Step>>()
    private var isNew = false
    val recordedCount get() = recorded.size

    fun record(block: MutableList<Step> = flow.steps, index: Int = block.size, isNew: Boolean = false) {
        recordedIn = block
        recordedAt = index
        recorded.clear()
        this.isNew = isNew
        host.record(this)
    }

    fun addRecorded(steps: List<Step>) {
        // After something has been undone, these are other lists
        if (flow.blocks.none { it === recordedIn }) {
            recordedIn = flow.steps
            recordedAt = recordedIn.size
        }
        recordedAt = recordedAt.coerceAtMost(recordedIn.size)
        change(steps.last()) { recordedIn.addAll(recordedAt, steps) }
        recordedAt += steps.size
        recorded.addLast(steps)
    }

    fun dropRecorded() {
        val last = recorded.removeLastOrNull() ?: return
        change {
            for (step in last) {
                if (flow.allSteps.none { it === step }) continue
                if (recordedIn.indexOfFirst { it === step } in 0 until recordedAt) recordedAt--
                flow.remove(step)
            }
        }
    }

    /** Nobody needs a new flow without anything in it. */
    fun endRecording() {
        if (!isNew || flow.steps.isNotEmpty()) return
        host.safely { library.delete(path) }
        host.onDeleted(path)
    }

    /** Does a single step, with the first item of the loops around it. */
    fun tryOut(step: Step) {
        var tested = Step(step.action, step.values)
        var owner = flow.allSteps.find { it === step }?.let { flow.ownerOf(flow.blockOf(it)) }
        while (owner != null) {
            owner.loop()?.let { loop ->
                val items = flow.paths[loop.source]?.options ?: loop.items
                val first = if (items.isNotEmpty()) {
                    Loop(loop.name, items.entries.take(1).associate { it.toPair() })
                } else {
                    loop.range.substringBefore("..").trim().let { Loop(loop.name, range = "$it..$it") }
                }
                tested = Step(Action.EACH, mutableMapOf(Action.EACH.word to first, "步骤" to mutableListOf(tested)))
            }
            owner = flow.ownerOf(flow.blockOf(owner))
        }
        val program = host.compile(path, Flow(params = flow.params, steps = mutableListOf(tested))) ?: return
        val start = { host.run(listOf(FlowRunner.Task(program, args.toMap())), isTrial = false) }
        if (step.action != Action.TAKE) return start()
        host.dialogs.confirm("试这一步", "会真的领取：${step.title}", "执行") { start() }
    }

    /** Has the player choose the parameters first, if there are any. */
    private fun run(isTrial: Boolean, anchor: View) {
        if (flow.steps.isEmpty()) return host.dialogs.message("还没有步骤")
        if (flow.paths.values.all { it.type == Param.Type.GROUP }) return start(isTrial)
        if (host.compile(path) != null) host.popup(RunPopup(host, this, isTrial), anchor)
    }

    fun start(isTrial: Boolean) {
        val program = host.compile(path) ?: return
        troubled = null
        host.run(listOf(FlowRunner.Task(program, args.toMap())), isTrial)
    }

    fun show(content: LinearLayout) {
        if (library.read(path) != text) load()
        mistake?.let {
            content.addBelow(views.text(it, 13, R.color.drawer_danger), views.dp(8))
            content.addBelow(views.button("编辑源码", R.drawable.sheet_edit, R.color.drawer_teal, onClick = ::editSource), views.dp(12))
            return
        }
        if (flow.about.isNotEmpty()) content.addBelow(views.hint(flow.about).shortenTo(if (views.isLow) 1 else 3))
        val isOpen = showsParams ?: (flow.paths.size <= MAX_PARAMS && !views.isLow)
        content.addBelow(views.row(views.text("起点", 12, R.color.drawer_muted, isBold = true)).apply {
            minimumHeight = views.dp(34)
            setPadding(views.dp(2), 0, 0, 0)
            addWide(views.chips(listOf(
                views.chip("先回到基地", flow.isForBase) { startAt(isForBase = true) },
                views.chip("当前画面", !flow.isForBase) { startAt(isForBase = false) },
            )), views.dp(10))
        }, views.dp(4))
        content.addBelow(views.row().apply {
            minimumHeight = views.dp(32)
            background = views.ripple()
            val count = if (flow.paths.isEmpty()) "" else "　${flow.paths.size}"
            addView(views.text("参数$count", 12, R.color.drawer_muted, isBold = true).apply { setPadding(views.dp(2), 0, views.dp(6), 0) })
            if (flow.paths.isNotEmpty()) addView(views.text("").apply {
                setCompoundDrawables(views.icon(if (isOpen) R.drawable.sheet_open else R.drawable.drawer_next, R.color.drawer_muted, 13), null, null, null)
            })
            addView(views.link("加参数", R.drawable.sheet_add) { addParam(flow.params) })
            setOnClickListener {
                showsParams = !isOpen
                host.refresh()
            }
        })
        if (isOpen && flow.paths.isNotEmpty()) {
            for ((path, param) in flow.paths) content.addBelow(rowFor(path, param))
            content.addBelow(views.hint("点一下可以修改。运行时再选它们的值。").apply { setPadding(views.dp(8), 0, 0, 0) })
            val line = View(content.context).apply { setBackgroundColor(views.color(R.color.drawer_line)) }
            content.addView(line, LinearLayout.LayoutParams(-1, views.dp(1)).apply { topMargin = views.dp(6) })
        }
        list.addTo(content)
        if (flow.steps.size in 1..3) content.addBelow(views.hint("点一下编辑，双击复制，长按可以拖动。").apply { setPadding(views.dp(2), views.dp(8), 0, 0) })
    }

    /** Shows what a parameter is like. Which value it has is only chosen for each run. */
    private fun rowFor(path: String, param: Param) = views.row(views.text(param.name, 13)).apply {
        val usual = when (param.type) {
            Param.Type.GROUP -> ""
            Param.Type.CHOICES -> " · 默认勾选 ${Param.namesIn(param.default).size}/${param.options.size}"
            else -> " · 默认 ${param.default.ifEmpty { "空" }}"
        }
        minimumHeight = views.dp(32)
        background = views.ripple()
        setPadding(views.dp(8 + 14 * path.count { it == '.' }), 0, views.dp(4), 0)
        addWide(views.text(param.type.word + usual, 11, R.color.drawer_muted).shortenTo(1), views.dp(8))
        addView(views.text("").apply { setCompoundDrawables(views.icon(R.drawable.sheet_edit, R.color.drawer_muted, 13), null, null, null) })
        contentDescription = "参数 ${param.name}"
        setOnClickListener { host.popup(ParamPopup(host, this@FlowEditor, param)) }
    }

    private fun startAt(isForBase: Boolean) {
        change { flow.isForBase = isForBase }
        host.dialogs.message(if (isForBase) "运行前会先回到基地，关掉所有窗口" else "运行时直接从当时的画面开始")
    }

    fun addParam(params: MutableList<Param>) {
        val name = generateSequence(1) { it + 1 }.map { "新参数$it" }.first { name -> flow.paths.keys.none { it.substringAfterLast('.') == name } }
        val param = Param(name, Param.Type.SWITCH, Param.ON)
        showsParams = true
        change { params += param }
        host.popup(ParamPopup(host, this, param))
    }

    fun showActions(bar: LinearLayout) {
        if (mistake != null) return
        fun add(view: View) {
            // On small phones, there's just enough room for four of them
            view.setPadding(views.dp(3), 0, views.dp(3), 0)
            bar.addWide(view, views.dp(3))
        }
        add(views.button("录制", R.drawable.sheet_record, R.color.drawer_danger) { record() })
        val more = views.button("加步骤", R.drawable.sheet_add) {}
        more.setOnClickListener { host.popup(ActionPopup(host, this, flow.steps, flow.steps.size), it) }
        add(more)
        val trial = views.button("预览", tint = R.color.drawer_blue) {}
        trial.setOnClickListener { run(isTrial = true, it) }
        add(trial)
        val start = views.button("运行", R.drawable.sheet_play, R.color.drawer_teal, isMain = true) {}
        start.setOnClickListener { run(isTrial = false, it) }
        add(start)
    }

    private companion object {
        const val MAX_UNDO = 50

        /** More of them would push the steps too far down. */
        const val MAX_PARAMS = 4
    }
}

/** Has the player choose the parameters of a flow right before it runs. What they have chosen the last time is still there. */
class RunPopup(host: AutomationView, private val editor: FlowEditor, private val isTrial: Boolean) : SheetPopup(host) {
    override val title get() = (if (isTrial) "预览" else "运行") + "“${FlowLibrary.nameOf(editor.path)}”"
    private val rows get() = ParamRows(host, editor.flow, editor.args, onChange = ::update)

    private fun update() {
        editor.saveArgs()
        host.popups.refresh()
    }

    override fun show(list: LinearLayout) {
        rows.addTo(list)
        if (editor.args.isNotEmpty()) list.addBelow(views.row(views.link("恢复默认", R.drawable.sheet_undo) {
            editor.args.clear()
            update()
        }), views.dp(4))
    }

    override fun showActions(bar: LinearLayout) {
        val costs = rows.costs
        val (word, tint) = if (isTrial) "开始预览" to R.color.drawer_blue else "开始运行" to R.color.drawer_teal
        val note = when {
            isTrial && editor.flow.allSteps.any { it.action == Action.CLICK } -> "不会领取，但是“点击”的步骤会真的点"
            isTrial -> "只看有什么可以领，不会领取"
            costs.isEmpty() -> ""
            else -> "会消耗：${costs.joinToString("、")}"
        }
        bar.addWide(views.column().apply {
            // Close to the button, since it can't be undone
            val noteTint = if (isTrial) R.color.drawer_muted else R.color.drawer_gold
            if (note.isNotEmpty()) addBelow(views.text(note, 12, noteTint).apply { setPadding(views.dp(4), 0, 0, views.dp(6)) })
            addBelow(views.button(word, R.drawable.sheet_play, tint, isMain = true) {
                close()
                editor.start(isTrial)
            })
        })
    }
}
