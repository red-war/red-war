package com.redwar.flashbrowser

import android.view.Gravity
import android.widget.LinearLayout
import androidx.core.content.edit
import com.redwar.core.Action
import com.redwar.core.Choices
import com.redwar.core.Condition
import com.redwar.core.Failure
import com.redwar.core.Flow
import com.redwar.core.FlowLibrary
import com.redwar.core.FlowYaml
import com.redwar.core.GameFunction
import com.redwar.core.Param
import com.redwar.core.Preset
import com.redwar.core.Selectors
import com.redwar.core.Step
import com.redwar.flashbrowser.SheetViews.Companion.addBelow
import com.redwar.flashbrowser.SheetViews.Companion.addSpace
import com.redwar.flashbrowser.SheetViews.Companion.addWide
import com.redwar.flashbrowser.SheetViews.Companion.shortenTo

/** Runs the flows of a preset, with checkmarks for them and what there is to choose about each of them. */
class HarvestPage(host: AutomationView) : SheetPage(host) {
    override val title = "一键收菜"
    override val place = PLACE
    private val library = host.library
    private var name = host.prefs.getString("preset", null)?.takeIf { it in library.presets } ?: FlowLibrary.DEFAULT
    private var preset = library.loadPreset(name)
    private val isDefault get() = name == FlowLibrary.DEFAULT

    /** The flows of the items. There's a message instead for those that can't be used. */
    private val flows = HashMap<Preset.Item, Any>()

    /** The flow that is being done, and what has gone wrong with some of them, along with the line where that was. */
    private var current: String? = null
    private val problems = HashMap<String, Pair<String, Int>>()

    override val options: List<Pair<String, () -> Unit>>
        get() = buildList {
            add("新建预设" to { create(Preset()) })
            add("复制成新预设" to { create(library.loadPreset(name)) })
            if (isDefault) {
                add("恢复默认的勾选和选项" to { change { preset = library.usualDefault() } })
            } else {
                add("改名" to {
                    host.dialogs.prompt("预设改名", name) {
                        library.renamePreset(name, it)
                        switchTo(it)
                    }
                })
                add("删除预设" to {
                    host.dialogs.confirm("删除预设", "将删除“$name”。里面的流程本身不会删除。", "删除") {
                        host.safely { library.deletePreset(name) }
                        switchTo(FlowLibrary.DEFAULT)
                    }
                })
            }
        }

    private fun create(preset: Preset) = host.dialogs.prompt("新建预设", "", "预设的名字，例如：早上收菜") {
        library.addPreset(it, preset)
        switchTo(it)
    }

    private fun switchTo(name: String) {
        this.name = name
        host.prefs.edit { putString("preset", name) }
        host.refresh()
    }

    private fun change(action: () -> Unit) {
        action()
        host.safely { library.savePreset(name, preset) }
        host.refresh()
    }

    override fun show(list: LinearLayout) {
        preset = library.loadPreset(name)
        flows.clear()
        for (item in preset.items) {
            flows[item] = try {
                library.load(item.flow) ?: "找不到这个流程"
            } catch (e: FlowYaml.Error) {
                "流程有错：${e.message}"
            }
        }
        val chips = library.presets.map { preset -> views.chip(preset, preset == name, R.color.drawer_teal) { switchTo(preset) } } +
            views.chip("＋ 新建预设", false) { create(Preset()) }
        list.addBelow(views.chips(chips), views.dp(6))
        if (preset.items.isEmpty()) list.addBelow(views.hint("还没有流程。添加后会按从上到下的顺序执行。").apply { setPadding(0, views.dp(14), 0, views.dp(8)) })
        for (item in preset.items) list.addBelow(views.column().also { fill(it, item) }, views.dp(5))
        if (!isDefault) {
            list.addBelow(views.button("添加流程", R.drawable.sheet_add, R.color.drawer_teal) {
                host.popup(ChooseFlowsPopup(host, "添加到“$name”") { paths ->
                    preset.items += paths.map { Preset.Item(it) }
                    library.savePreset(name, preset)
                })
            }, views.dp(10))
        }
    }

    /** Shows an item and what there is to choose about it. */
    private fun fill(group: LinearLayout, item: Preset.Item) {
        group.removeAllViews()
        group.background = views.shape(views.color(R.color.drawer_raised), 9, if (item.flow == current) views.color(R.color.drawer_teal) else 0)
        val flow = flows[item]
        val changeItem = {
            host.safely { library.savePreset(name, preset) }
            host.refresh()
        }
        val row = views.row(views.check(item.isOn)).apply {
            minimumHeight = views.rowHeight
            setPadding(views.dp(8), 0, views.dp(2), 0)
            background = views.ripple(radius = 9)
            addWide(views.text(FlowLibrary.nameOf(item.flow), 14, isBold = true).shortenTo(1))
            if (!library.isBuiltIn(item.flow)) addView(views.text(FlowLibrary.groupOf(item.flow), 11, R.color.drawer_muted))
            if (library.isChanged(item.flow)) addView(views.tag("已修改", R.color.drawer_gold))
            val more = views.iconButton(R.drawable.sheet_more, "“${FlowLibrary.nameOf(item.flow)}”的更多操作") {}
            more.setOnClickListener { host.menu(it, FlowLibrary.nameOf(item.flow), optionsOf(item)) }
            addView(more)
            contentDescription = "${FlowLibrary.nameOf(item.flow)}，${if (item.isOn) "已勾选" else "未勾选"}"
            setOnClickListener {
                item.isOn = !item.isOn
                changeItem()
            }
        }
        group.addBelow(row)
        if (flow !is Flow) {
            group.addBelow(views.text("$flow", 11, R.color.drawer_danger).apply { setPadding(views.dp(42), 0, views.dp(10), views.dp(8)) })
        } else if (item.isOn && flow.params.isNotEmpty()) {
            val params = views.column().apply { setPadding(views.dp(34), 0, views.dp(8), views.dp(6)) }
            ParamRows(host, flow, item.args, onChange = changeItem).addTo(params)
            group.addBelow(params)
        }
        problems[item.flow]?.let { (text, line) ->
            group.addBelow(views.row().apply {
                setPadding(views.dp(38), 0, views.dp(4), views.dp(2))
                addWide(views.text(text, 11, R.color.drawer_danger).shortenTo(3))
                addView(views.link("去看看") { host.openFlow(item.flow, line.takeIf { it > 0 }) })
            })
        }
        group.alpha = if (item.isOn) 1f else 0.6f
    }

    private fun optionsOf(item: Preset.Item): List<Pair<String, () -> Unit>> {
        val index = preset.items.indexOf(item)
        fun move(to: Int) = change { preset.items.add(to, preset.items.removeAt(index)) }
        val usual = if (isDefault) library.usualItem(FlowLibrary.nameOf(item.flow)).args else emptyMap()
        return buildList {
            add("查看或修改这个流程" to { host.openFlow(item.flow) })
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
    }

    override fun onStep(flow: String, file: String, line: Int) {
        if (flow == current) return
        current = flow
        host.refresh()
    }

    override fun onProblem(flow: String, text: String, file: String?, line: Int) {
        problems[flow] = text to if (file == flow) line else 0
    }

    override fun onEnd() {
        current = null
    }

    override fun showActions(bar: LinearLayout) {
        val count = preset.items.count { it.isOn }
        if (preset.items.isEmpty()) return
        val isAll = count == preset.items.size
        bar.addView(views.button(if (isAll) "全不选" else "全选", tint = R.color.drawer_muted) { change { preset.items.forEach { it.isOn = !isAll } } })
        bar.addWide(views.button("预览", tint = R.color.drawer_blue) { start(isTrial = true) }, views.dp(8))
        bar.addWide(views.button("开始（$count）", R.drawable.sheet_play, R.color.drawer_teal, isMain = true) { start(isTrial = false) })
    }

    private fun start(isTrial: Boolean) {
        val items = preset.enabled
        if (items.isEmpty()) return host.dialogs.message("还没有勾选流程")
        val tasks = preset.tasks { host.compile(it) ?: return }
        problems.clear()
        if (isTrial) {
            // In those that come with the app, clicks only lead from one window to another
            val own = items.filterNot { library.isBuiltIn(it.flow) }
            val clicking = own.filter { item -> (flows[item] as? Flow)?.allSteps.orEmpty().any { it.action == Action.CLICK } }
            if (clicking.isEmpty()) return host.run(tasks, isTrial = true)
            val names = clicking.joinToString("、") { "“${FlowLibrary.nameOf(it.flow)}”" }
            return host.dialogs.confirm("预览", "预览只跳过“领取”步骤。${names}里有“点击”步骤，预览时也会真的点。", "继续预览") { host.run(tasks, isTrial = true) }
        }
        val costs = items.flatMap { item -> (flows[item] as? Flow)?.let { ParamRows(host, it, item.args) {}.costs }.orEmpty() }
        val warning = if (costs.isEmpty()) "" else "\n会消耗：${costs.joinToString("、")}。"
        host.dialogs.confirm("开始收菜", "将依次执行 ${items.size} 个流程。$warning\n勋章变少会立即停止，但已经点过的不能撤回。使用辅助功能有账号风险。", "开始") {
            host.run(tasks, isTrial = false)
        }
    }

    companion object {
        const val PLACE = "harvest"
    }
}

/** Has the player choose the values of parameters. Those within a switch only appear once that's on. */
class ParamRows(
    private val host: AutomationView,
    private val flow: Flow,
    private val args: MutableMap<String, String>,
    private val onChange: () -> Unit,
) {
    private val views = host.views

    fun addTo(list: LinearLayout) {
        val choices = Choices(flow, args)
        for ((path, param) in flow.paths) {
            if (!choices.isActive(path)) continue
            val row = rowFor(path, param, choices[path]).apply {
                minimumHeight = views.dp(36)
                setPadding(views.dp(16 * path.count { it == '.' }), 0, 0, 0)
            }
            list.addBelow(row)
            if (param.about.isNotEmpty()) {
                list.addBelow(views.hint(param.about).apply { setPadding(row.paddingLeft + views.dp(4), 0, 0, views.dp(4)) })
            }
        }
    }

    /** Only what differs from the default is kept, so that it follows when that changes along with the flow. */
    private fun set(path: String, param: Param, value: String) {
        if (value == param.default) args -= path else args[path] = value
        onChange()
    }

    private fun rowFor(path: String, param: Param, value: String): LinearLayout = when (param.type) {
        Param.Type.SWITCH -> {
            val isOn = value == Param.ON
            views.row(views.check(isOn)).apply {
                addView(views.text(param.name))
                if (param.cost.isNotEmpty()) {
                    addView(views.tag("花${param.cost}", R.color.drawer_gold), LinearLayout.LayoutParams(-2, -2).apply { marginStart = views.dp(8) })
                }
                background = views.ripple()
                contentDescription = "${param.name}，${if (isOn) "已打开" else "已关闭"}"
                setOnClickListener { set(path, param, if (isOn) Param.OFF else Param.ON) }
            }
        }
        Param.Type.CHOICE -> labelled(param).apply {
            addWide(views.chips(param.options.keys.map { option -> views.chip(option, option == value) { set(path, param, option) } }))
        }
        Param.Type.CHOICES -> views.column().apply {
            val chosen = Param.namesIn(value)
            addBelow(labelled(param).apply {
                if (param.cost.isNotEmpty()) addView(views.tag("花${param.cost}", R.color.drawer_gold))
                addSpace()
                val isAll = chosen.size == param.options.size
                addView(views.link(if (isAll) "全不选" else "全选") { set(path, param, if (isAll) "" else Param.join(param.options.keys)) })
            })
            addBelow(views.chips(param.options.keys.map { option ->
                val others = if (option in chosen) chosen - option else chosen + option
                views.chip(option, option in chosen) { set(path, param, param.accept(Param.join(others))) }
            }), indent = views.dp(6))
        }
        Param.Type.NUMBER -> labelled(param).apply {
            fun step(by: Int) = param.accept("${value.toInt() + by}").let { if (it == "${value.toInt() + by}") set(path, param, it) }
            addView(views.iconButton(R.drawable.sheet_minus, "减少") { step(-1) })
            val box = views.box(value, isCode = false) { enter(path, param, value, isNumber = true) }
            addView(box.apply { gravity = Gravity.CENTER }, views.dp(56), -2)
            addView(views.iconButton(R.drawable.sheet_add, "增加") { step(1) })
        }
        Param.Type.TEXT -> labelled(param).apply {
            addWide(views.box(value.ifEmpty { "未填写" }, isCode = false) { enter(path, param, value, isNumber = false) }.shortenTo(1))
        }
        Param.Type.ITEM -> labelled(param).apply {
            addWide(views.box(value.ifEmpty { "点这里选" }, isCode = false) { choose(path, param, value) }.shortenTo(1))
            if (value.isNotEmpty()) addView(views.iconButton(R.drawable.drawer_close, "不选${param.name}", size = 13) { set(path, param, "") })
        }
        Param.Type.GROUP -> views.row(views.caption(param.name))
    }

    private fun labelled(param: Param): LinearLayout {
        val name = views.text(param.name, tint = R.color.drawer_muted)
        return views.row(name.apply { setPadding(views.dp(6), 0, views.dp(10), 0) })
    }

    private fun choose(path: String, param: Param, value: String) {
        val function = GameFunction.entries.find { function -> function.params.any { it === param } }
        val pack = function?.item?.takeIf { it !== param }
        if (pack == null) return host.items.choose(value) { set(path, param, it) }
        host.items.chooseContents(Choices(flow, args)[pack.name], value) { set(path, param, it) }
    }

    private fun enter(path: String, param: Param, value: String, isNumber: Boolean) {
        host.dialogs.prompt(param.name, value, param.about, isNumber) { text ->
            val range = listOfNotNull(param.min?.let { "最小 $it" }, param.max?.let { "最大 $it" }).joinToString("，")
            require(!isNumber || param.accept(text) == text) { "请写整数" + if (range.isEmpty()) "" else "（$range）" }
            set(path, param, text)
        }
    }

    /** What the choices take of the player's things. */
    val costs: List<String>
        get() = Choices(flow, args).let { choices ->
            val used = flow.paths.filter { (path, param) -> param.cost.isNotEmpty() && choices.isActive(path) && choices[path] == Param.ON }
            used.values.map { "${it.name}（${it.cost}）" }
        }
}

/** Explains what flows can do. It's made from the same descriptions that the editor uses. */
class HelpPopup(host: AutomationView) : SheetPopup(host) {
    override val title = "流程可以做什么"

    override fun show(list: LinearLayout) {
        list.addBelow(views.hint("流程是一个 YAML 文本文件：开头是参数，后面是步骤。可以录制，可以在这里点着改，也可以导出成文本或者文件，发给别人，或者用电脑编辑后再导入。"))
        list.addBelow(views.caption("步骤"))
        for (action in Action.entries) {
            val fields = action.fields.filter { it.key != Step.TITLE && it.key != Step.FAILED }
            addEntry(list, action.word, StepList.colorOf(action), action.about, fields.associate { it.key to it.about })
        }
        list.addBelow(views.caption("应用自带的功能，写在“${Action.USE.word}”后面"))
        for (function in GameFunction.entries) {
            val details = function.params.associate { it.name to it.about } + ("结果" to function.result)
            addEntry(list, function.word, R.color.drawer_teal, function.about, details.filterValues { it.isNotEmpty() })
        }
        list.addBelow(views.caption("条件"))
        for (type in Condition.Type.entries) addEntry(list, type.word, R.color.drawer_violet, type.about)
        list.addBelow(views.caption("没成功时"))
        for (failure in Failure.entries) addEntry(list, failure.word, R.color.drawer_danger, failure.about)
        list.addBelow(views.caption("快捷写法，可以代替选择器"))
        for (shortcut in Selectors.SHORTCUTS) addEntry(list, "${shortcut.name}(${shortcut.example})", R.color.drawer_blue, shortcut.about)
        list.addBelow(views.caption("选择器"))
        list.addBelow(views.hint(SELECTORS))
    }

    private fun addEntry(list: LinearLayout, word: String, tint: Int, about: String, details: Map<String, String> = emptyMap()) {
        val row = views.row(views.tag(word, tint)).apply { addWide(views.text(about, 12), views.dp(8)) }
        list.addBelow(row, views.dp(7))
        for ((key, text) in details) list.addBelow(views.hint("$key：$text").apply { setPadding(views.dp(14), views.dp(2), 0, 0) })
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
