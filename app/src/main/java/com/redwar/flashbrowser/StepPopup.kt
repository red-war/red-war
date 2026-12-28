package com.redwar.flashbrowser

import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.redwar.core.Action
import com.redwar.core.Condition
import com.redwar.core.Failure
import com.redwar.core.Field
import com.redwar.core.Flow
import com.redwar.core.FlowRecorder
import com.redwar.core.FlowYaml
import com.redwar.core.GameFunction
import com.redwar.core.Kind
import com.redwar.core.Loop
import com.redwar.core.Param
import com.redwar.core.Selectors
import com.redwar.core.Step
import com.redwar.flashbrowser.SheetViews.Companion.addBelow
import com.redwar.flashbrowser.SheetViews.Companion.addSpace
import com.redwar.flashbrowser.SheetViews.Companion.addWide
import com.redwar.flashbrowser.SheetViews.Companion.shortenTo

/** Has the player choose what a new step does. For most of them, all that's left to do then is to tap on something in the game. */
class ActionPopup(host: AutomationView, private val editor: FlowEditor, private val block: MutableList<Step>, private val index: Int) : SheetPopup(host) {
    override val title = "添加步骤"
    private val selectors = SelectorRows(host, editor)

    override fun show(list: LinearLayout) {
        list.addBelow(views.button("在这里录制", R.drawable.sheet_record, R.color.drawer_danger) {
            close()
            editor.record(block, index)
        }, views.dp(2))
        for ((name, actions) in GROUPS) {
            list.addBelow(views.caption(name))
            list.addBelow(views.chips(actions.map { action ->
                views.pill(action.word, StepList.colorOf(action)) { begin(action) }.apply {
                    setOnLongClickListener {
                        host.dialogs.message("${action.word}：${action.about}")
                        true
                    }
                }
            }))
        }
        list.addBelow(views.caption("常用功能"))
        list.addBelow(views.chips(GameFunction.entries.map { function ->
            views.pill(function.word, StepList.colorOf(Action.USE)) { begin(function) }.apply {
                setOnLongClickListener {
                    host.dialogs.message("${function.word}：${function.about}")
                    true
                }
            }
        }))
        list.addBelow(views.hint("长按可以看说明"), views.dp(6))
    }

    private fun insert(step: Step) = editor.insert(block, index, step)

    /** What the function is about comes first. Everything else has a default. */
    private fun begin(function: GameFunction) {
        close()
        val step = Step(Action.USE, mutableMapOf(Action.USE.word to function.word))
        fun add(args: Map<String, String>) {
            if (function.params.isNotEmpty()) step.values["参数"] = args
            insert(step)
            if (function.params.isNotEmpty()) editor.edit(step)
        }
        val item = function.item ?: return add(emptyMap())
        host.items.choose("") { chosen ->
            step.values[Step.TITLE] = function.word.removeSuffix(item.name) + Param.itemName(chosen)
            // It would be of no use without that
            if (function == GameFunction.COUNT_ITEM) step.values["存为"] = "数量"
            add(mapOf(item.name to chosen))
        }
    }

    /** Shows everything about the step before it's added. */
    private fun complete(step: Step) = host.popup(StepPopup(host, editor, step) { block.add(index.coerceAtMost(block.size), it) })

    private fun begin(action: Action) {
        close()
        val step = Step(action)
        val main = action.word
        fun pick(prompt: String, clicks: Boolean = false, onPicked: () -> Unit) =
            selectors.pick(prompt, clicks, { complete(step) }, step::nameAfter) {
                step.values[main] = it
                onPicked()
            }
        when (action) {
            Action.CLOSE, Action.LEAVE, Action.STOP -> insert(step)
            Action.PAUSE, Action.REPEAT -> insert(step.apply { values[main] = if (action == Action.PAUSE) "1" else "3" })
            Action.CLICK -> pick("点一下要点击的东西") { insert(step) }
            Action.TAKE -> pick("点一下领取按钮") { insert(step) }
            Action.WAIT, Action.VANISH -> pick("点一下要等的东西") { insert(step) }
            Action.CENTER, Action.LOCATE -> pick("点一下要找的东西") { insert(step) }
            Action.OPEN, Action.SHOW -> pick("第 1 下：点${if (action == Action.OPEN) "打开窗口" else "切换页面"}的按钮", clicks = true) {
                selectors.pick("第 2 下：等它出来后，点里面任意一样东西", false, { complete(step) }) {
                    step.values["出现"] = it
                    insert(step)
                }
            }
            Action.TYPE -> pick("点一下要填写的输入框") {
                host.dialogs.prompt("要填的内容", "", "文字或数字") {
                    require(it.isNotEmpty()) { "不能是空的" }
                    step.values["内容"] = it
                    insert(step)
                }
            }
            Action.READ -> pick("点一下要读的文字或数字") {
                host.dialogs.prompt("给它起个名字", "数量", "后面的步骤写 \${名字} 就是读到的内容") {
                    require(Param.NAME.matches(it)) { "只能用文字、数字和下划线" }
                    step.values["存为"] = it
                    insert(step)
                }
            }
            Action.NOTE -> host.dialogs.prompt("要写在记录里的话", "") {
                require(it.isNotEmpty()) { "不能是空的" }
                insert(step.apply { values[main] = it })
            }
            // Each of them has a button of its own
            Action.USE -> {}
            Action.CALL -> host.popup(ChooseFlowsPopup(host, "调用哪个流程", isSingle = true) { paths ->
                insert(step.apply { values[main] = paths.single() })
            })
            Action.EACH -> {
                insert(step.apply { values[main] = Loop("位置", range = "1..3") })
                editor.edit(step)
            }
            Action.IF, Action.WHILE -> complete(step)
        }
    }

    private companion object {
        val GROUPS = listOf(
            "操作" to listOf(Action.CLICK, Action.OPEN, Action.SHOW, Action.TAKE, Action.TYPE, Action.CLOSE, Action.CENTER),
            "等待" to listOf(Action.WAIT, Action.VANISH, Action.PAUSE),
            "判断和重复" to listOf(Action.IF, Action.EACH, Action.REPEAT, Action.WHILE, Action.LEAVE, Action.STOP),
            "其它" to listOf(Action.CALL, Action.READ, Action.LOCATE, Action.NOTE),
        )
    }
}

/** Everything about a step. If there's a lambda to put it somewhere, it's a new one that isn't a part of the flow before that. */
class StepPopup(
    host: AutomationView,
    private val editor: FlowEditor,
    private var step: Step,
    private val place: ((Step) -> Unit)? = null,
) : SheetPopup(host) {
    override val title get() = step.action.word
    private val action get() = step.action
    private val selectors = SelectorRows(host, editor)

    /** The conditions the way that they are being changed, by the key of their field. */
    private val conditions = mutableMapOf<String, ConditionRows>()
    private val missing get() = (listOf(action.main) + action.fields).find { it.isRequired && it.key !in step.values }

    override fun showHead(row: LinearLayout) {
        val canSwitch = action in SIMILAR && step.selectors().isNotEmpty()
        val tag = views.tag(action.word + if (canSwitch) " ▾" else "", StepList.colorOf(action))
        if (canSwitch) tag.setOnClickListener { anchor ->
            val others = SIMILAR - action
            host.choose(anchor, "换成", others.map { "${it.word}　${it.about}" }) { switchTo(others[it]) }
        }
        row.addView(tag)
        val function = step.text()?.takeIf { action == Action.USE }?.let(GameFunction::of)
        row.addWide(views.text(function?.about ?: action.about, 11, R.color.drawer_muted).shortenTo(if (views.isLow) 2 else 3), views.dp(8))
        val canTry = (action.canFail || action == Action.CLOSE) && missing == null
        if (canTry) row.addView(views.iconButton(R.drawable.sheet_play, "试一下", R.color.drawer_blue) { editor.tryOut(step) })
        row.addView(views.iconButton(R.drawable.drawer_close, "关闭", size = 16) { close() })
    }

    private fun set(key: String, value: Any?) = change { if (value == null) step.values -= key else step.values[key] = value }

    /** What's changed about a new step is only kept here until it's added. */
    private fun change(action: () -> Unit) = if (place == null) editor.change(action = action) else action().also { host.popups.refresh() }

    /** Keeps the selector and whatever else the other action has as well. */
    private fun switchTo(other: Action) {
        val new = Step(other, comments = step.comments)
        new.values[other.word] = step.selectors().first()
        for (field in other.fields) step.values[field.key]?.let { new.values[field.key] = it }
        step.target?.let(new::nameAfter)
        val old = step
        fun replace(it: Step) {
            val block = editor.flow.blockOf(old)
            block[block.indexOfFirst { other -> other === old }] = it
        }
        val isComplete = other.fields.none { it.isRequired && it.key !in new.values }
        if (place == null && !isComplete) {
            // It stays the way it was until everything is there
            close()
            return host.popup(StepPopup(host, editor, new, ::replace))
        }
        conditions.clear()
        step = new
        change { if (place == null) replace(new) }
    }

    override fun show(list: LinearLayout) {
        if (place == null && editor.flow.allSteps.none { it === step }) return close()
        val fields = action.fields.filter { it.kind != Kind.STEPS }
        val (shown, others) = fields.partition { it.key in step.values || it.isRequired || it.key in conditions }
        if (action.kind != Kind.NONE) add(list, action.main)
        for (field in shown.sortedBy { !it.isRequired }) add(list, field)
        if (others.isEmpty()) return
        list.addBelow(views.caption("还可以设置"))
        list.addBelow(views.chips(others.map { field ->
            views.pill("＋ ${field.key}", R.color.drawer_blue) { enter(field, it) }.apply {
                setOnLongClickListener {
                    host.dialogs.message("${field.key}：${field.about}")
                    true
                }
            }
        }))
    }

    /** Shows a value along with what's needed to change it. */
    private fun add(list: LinearLayout, field: Field) {
        val value = step.values[field.key]
        val isMain = field === action.main
        val count = views.text("", 11, R.color.drawer_muted)
        list.addBelow(views.row(views.text(if (isMain) nameOf(field.kind) else field.key, 13, isBold = true)).apply {
            addWide(views.text(if (isMain) "" else field.about, 11, R.color.drawer_muted).shortenTo(2), views.dp(8))
            if (field.kind == Kind.SELECTOR || field.kind == Kind.SELECTORS) addView(count)
            if (!isMain && !field.isRequired) {
                addView(views.iconButton(R.drawable.drawer_close, "去掉“${field.key}”", size = 13) {
                    conditions -= field.key
                    set(field.key, null)
                })
            }
            minimumHeight = views.dp(30)
        }, views.dp(4))
        when (field.kind) {
            Kind.SELECTOR -> selectors.addTo(list, value as String?, count, promptFor(field), if (isMain) step::nameAfter else null) { set(field.key, it) }
            Kind.SELECTORS -> addSelectors(list, field, count)
            Kind.CONDITION -> conditions.getOrPut(field.key) {
                ConditionRows(host, editor, isAfterClick = field.key == "直到", value as Condition?) { set(field.key, it) }
            }.addTo(list)
            Kind.FAILURE -> list.addBelow(views.chips(Failure.entries.map { failure ->
                views.chip(failure.word, failure == step.failure) { set(field.key, failure.word) }
            }))
            Kind.ARGUMENTS -> addArguments(list)
            Kind.FLAG -> list.addBelow(views.chips(listOf(views.chip("是", true) {}, views.chip("否", false) { set(field.key, null) })))
            Kind.NUMBER -> list.addBelow(numberRow(field, value as String?))
            else -> {
                val box = views.box(value?.let(::textOf) ?: "点这里填写", isCode = field.kind == Kind.PATTERN) {}
                box.setOnClickListener { enter(field, it) }
                list.addBelow(box)
            }
        }
    }

    private fun promptFor(field: Field) = if (field.key == "出现") "点一下打开后会出现的东西" else "在游戏里点一下目标"

    /** For most of them, a few taps are quicker than a keyboard. */
    private fun numberRow(field: Field, value: String?) = views.row().apply {
        val number = value?.toDoubleOrNull()
        val by = if (action == Action.PAUSE) 0.5 else 1.0
        fun add(difference: Double) {
            val new = ((number ?: return) + difference).coerceIn(field.range)
            set(field.key, "$new".removeSuffix(".0"))
        }
        if (number != null) addView(views.iconButton(R.drawable.sheet_minus, "减少") { add(-by) })
        val box = views.box(value ?: "点这里填写", isCode = false) {}
        box.setOnClickListener { enter(field, it) }
        if (number == null) addWide(box) else addView(box, views.dp(72), -2)
        if (number != null) addView(views.iconButton(R.drawable.sheet_add, "增加") { add(by) })
    }

    private fun textOf(value: Any) = if (value is Loop) "${value.name}\n${value.range.ifEmpty { ParamPopup.textOf(value.items) }}" else "$value"

    private fun nameOf(kind: Kind) = when (kind) {
        Kind.SELECTOR, Kind.SELECTORS -> "目标"
        Kind.CONDITION -> "条件"
        Kind.NUMBER -> if (action == Action.REPEAT) "次数" else "秒数"
        Kind.LOOP -> "每一项"
        Kind.FLOW -> "流程"
        Kind.FUNCTION -> "功能"
        else -> "内容"
    }

    private fun addSelectors(list: LinearLayout, field: Field, count: TextView) {
        val all = step.selectors()
        fun setAll(selectors: List<String>) = set(field.key, selectors.singleOrNull() ?: selectors.ifEmpty { null })
        val prompt = promptFor(field)
        if (all.isEmpty()) return selectors.addTo(list, null, count, prompt, step::nameAfter) { set(field.key, it) }
        all.forEachIndexed { i, selector ->
            // With several of them, the first one gives it its name
            selectors.addTo(list, selector, count.takeIf { i == 0 }, prompt, if (i == 0) step::nameAfter else null) { new ->
                setAll(all.toMutableList().apply { set(i, new) })
            }
        }
        val about = if ("剩余次数" in step.values) "再加一个，轮流点" else "再加一个，一起领"
        val links = mutableListOf<View>(views.link(about, R.drawable.sheet_add) { selectors.pick(prompt) { setAll(all + it) } })
        if (all.size > 1) links += views.link("去掉最后一个", R.drawable.sheet_minus) { setAll(all.dropLast(1)) }
        list.addBelow(views.chips(links))
    }

    private fun addArguments(list: LinearLayout) {
        val flow = try {
            step.text()?.let { if (action == Action.USE) GameFunction.of(it)?.signature else host.library.load(it) }
        } catch (_: FlowYaml.Error) {
            null
        }
        val args = step.arguments("参数").toMutableMap()
        if (flow == null || flow.params.isEmpty()) return list.addBelow(views.hint("没有参数"))
        if (args.values.any { "\${" in it }) {
            // Something that depends on the parameters of this flow
            val text = args.entries.joinToString("\n") { "${it.key} = ${it.value}" }
            return list.addBelow(views.box(text, isCode = true) {
                host.dialogs.prompt("参数", text, "每行一个：名字 = 值", isCode = true, lines = 4) { set("参数", ParamPopup.optionsIn(it)) }
            })
        }
        ParamRows(host, flow, args) { set("参数", args.toMap()) }.addTo(list)
    }

    private fun enter(field: Field, anchor: View) {
        val value = step.values[field.key]
        val name = if (field === action.main) nameOf(field.kind) else field.key
        when (field.kind) {
            Kind.SELECTOR -> selectors.pick(promptFor(field), onManual = { write(field) }) { set(field.key, it) }
            Kind.CONDITION -> {
                // This shows what there is to choose from. It isn't a part of the step before it's complete.
                conditions[field.key] = ConditionRows(host, editor, isAfterClick = field.key == "直到", null) { set(field.key, it) }
                host.popups.refresh()
            }
            Kind.FLAG -> set(field.key, "是")
            Kind.FAILURE -> set(field.key, step.failure.word)
            Kind.ARGUMENTS -> set(field.key, emptyMap<String, String>())
            Kind.FLOW -> host.popup(ChooseFlowsPopup(host, "调用哪个流程", isSingle = true) { paths ->
                change {
                    step.values -= "参数"
                    step.values[field.key] = paths.single()
                }
            }, anchor)
            Kind.FUNCTION -> host.choose(anchor, "功能", GameFunction.entries.map { "${it.word}　${it.about}" }) { index ->
                val function = GameFunction.entries[index]
                change {
                    step.values -= "参数"
                    step.values[Action.USE.word] = function.word
                    if (function.params.isNotEmpty()) step.values["参数"] = emptyMap<String, String>()
                }
            }
            Kind.LOOP -> enterLoop(value as Loop?)
            Kind.NUMBER -> host.dialogs.prompt(name, value as String? ?: "", rangeOf(field) + "，也可以写 \${参数名}") {
                require("\${" in it || it.toDoubleOrNull()?.let { number -> number in field.range } == true) { "请写 ${rangeOf(field)} 之间的数字" }
                set(field.key, it)
            }
            Kind.PATTERN -> host.dialogs.prompt(name, value as String? ?: "", field.about, isCode = true) {
                require(it.isNotEmpty() && runCatching { Regex(it) }.isSuccess) { "不是正确的正则表达式" }
                set(field.key, it)
            }
            Kind.NAME -> host.dialogs.prompt(name, value as String? ?: "", field.about) {
                require(Param.NAME.matches(it)) { "只能用文字、数字和下划线" }
                set(field.key, it)
            }
            else -> host.dialogs.prompt(name, value as String? ?: "", field.about) { set(field.key, it.ifEmpty { null }) }
        }
    }

    private fun write(field: Field) = host.dialogs.prompt(field.key, "", field.about, isCode = true, lines = 3) {
        set(field.key, it.replace("\n", " ").ifEmpty { null })
    }

    private fun rangeOf(field: Field) = field.range.run { "$start 到 $endInclusive".replace(".0", "") }

    private fun enterLoop(loop: Loop?) = host.dialogs.prompt("名字", loop?.name ?: "位置", "后面的步骤里写 \${名字}") { name ->
        require(Param.NAME.matches(name)) { "只能用文字、数字和下划线" }
        val items = loop?.run { range.ifEmpty { ParamPopup.textOf(items) } } ?: "1..3"
        host.dialogs.prompt("每一项", items, "一个范围，如 0..4；或每行一项，可以写“名字 = 选择器里用的值”；或 \$参数名，用多选参数里勾选的", lines = 4) { text ->
            val new = if (Loop.isRange(text)) Loop(name, range = text.trim()) else Loop(name, ParamPopup.optionsIn(text))
            change {
                step.values[action.word] = new
                if (loop != null && loop.name != name) Flow(steps = mutableListOf(step)).renameUses(loop.name, name)
            }
        }
    }

    override fun showActions(bar: LinearLayout) {
        if (place != null) {
            bar.addWide(views.button("取消", tint = R.color.drawer_muted) { close() }, views.dp(3))
            bar.addWide(views.button("添加", R.drawable.sheet_add, R.color.drawer_teal, isMain = true, onClick = ::finish), views.dp(3))
            return
        }
        bar.addView(views.iconButton(R.drawable.sheet_delete, "删除", R.color.drawer_danger) {
            close()
            editor.delete(step)
        })
        bar.addView(views.iconButton(R.drawable.sheet_copy, "复制", R.color.drawer_text) {
            close()
            editor.duplicate(step)
        })
        bar.addSpace()
        bar.addView(views.button("完成", tint = R.color.drawer_teal, isMain = true) { close() })
    }

    private fun finish() {
        missing?.let { return host.dialogs.message("还没有填写“${if (it === action.main) nameOf(it.kind) else it.key}”") }
        val place = place!!
        close()
        editor.change(step) { place(step) }
    }

    override fun onClosed() = host.cancelPicking()

    private companion object {
        /** All of these are about one thing in the game. */
        val SIMILAR = listOf(Action.CLICK, Action.OPEN, Action.SHOW, Action.TAKE, Action.WAIT, Action.VANISH, Action.LOCATE, Action.CENTER)
    }
}

/** Shows selectors along with ways to change them. */
class SelectorRows(private val host: AutomationView, private val editor: FlowEditor) {
    private val views = host.views

    /** The other ways to select what the player has tapped on, by the selector that was used. */
    private val choices = mutableMapOf<String, List<FlowRecorder.Suggestion>>()

    /** [onName] gets what the thing is called, right before [onChange] gets its selector. How many there are goes into [count]. */
    fun addTo(
        list: LinearLayout, selector: String?, count: TextView?, prompt: String,
        onName: ((String) -> Unit)? = null, onChange: (String) -> Unit,
    ) {
        val change = { text: String -> if (text.isEmpty()) host.dialogs.message("选择器不能是空的") else onChange(text) }
        list.addBelow(views.box(selector ?: "还没有选", isCode = selector != null) { write(selector, change) })
        val pick = views.pill("指选", R.color.drawer_teal) { pick(prompt, onName = onName, onPicked = change) }
        val links = mutableListOf<View>(pick)
        if (selector != null) {
            choices[selector]?.takeIf { it.size > 1 }?.let { others ->
                links += menuLink("换一种写法") { anchor ->
                    host.choose(anchor, "选中同一个东西的其它写法", others.map { "${it.selector}　${describe(it)}" }) { index ->
                        choices[others[index].selector] = others
                        change(others[index].selector)
                    }
                }
            }
            links += menuLink("多选一") { anchor -> chooseRule(selector, anchor, change) }
        }
        links += menuLink("快捷") { anchor -> chooseShortcut(anchor, onName, change) }
        val example = selector?.let(editor::exampleOf)
        if (example != null) links += views.link("在画面上框出来") { host.locate(example, showsPlaces = true) {} }
        list.addBelow(views.chips(links), views.dp(4))
        if (example != null && count != null) host.locate(example, showsPlaces = false) { number ->
            count.text = if (number == null) "" else "现在有 $number 个"
            count.setTextColor(views.color(if (number == 1) R.color.drawer_teal else R.color.drawer_muted))
        }
    }

    private fun menuLink(caption: String, onClick: (View) -> Unit) = views.link(caption) {}.apply { setOnClickListener(onClick) }

    private fun write(selector: String?, onWritten: (String) -> Unit) =
        host.dialogs.prompt("选择器", selector.orEmpty(), "例如 #bHero 或 [text=领取]", isCode = true, lines = 3) { onWritten(it.replace("\n", " ")) }

    private fun describe(suggestion: FlowRecorder.Suggestion) =
        if (suggestion.selector.startsWith(Selectors.BAG_ITEM)) "按物品编号，有几份时点第一份"
        else if (suggestion.rule.isEmpty()) "只有这一个" else "${suggestion.count} 个里${RULES[suggestion.rule] ?: suggestion.rule}"

    fun pick(
        prompt: String, clicks: Boolean = false, onManual: (() -> Unit)? = null,
        onName: ((String) -> Unit)? = null, onPicked: (String) -> Unit,
    ) = host.pick(prompt, clicks, onManual) { tap ->
        val best = tap.choices.first()
        choices[best.selector] = tap.choices
        tap.name?.let { onName?.invoke(it) }
        onPicked(best.selector)
    }

    /** Has the player choose which one to take of several that fit a selector. */
    private fun chooseRule(selector: String, anchor: View, onChoose: (String) -> Unit) {
        val base = selector.trim().replace(Selectors.RANKING, "")
        host.choose(anchor, "有几个符合时", RULES.values.toList()) { index ->
            when (val rule = RULES.keys.elementAt(index)) {
                ":nth" -> host.dialogs.prompt("第几个", "2", "从 1 开始数", isNumber = true) { number ->
                    require((number.toIntOrNull() ?: 0) > 0) { "请写 1 以上的整数" }
                    onChoose("$base:nth($number)")
                }
                ":min", ":max" -> host.dialogs.prompt("看哪个属性", "_lvl", "例如 _lvl、_stored、data.level", isCode = true) { key ->
                    require(Regex("""[\w$]+(\.[\w$]+)*""").matches(key)) { "属性名只有字母、数字、下划线和点" }
                    onChoose("$base$rule($key)")
                }
                else -> onChoose(base + rule)
            }
        }
    }

    private fun chooseShortcut(anchor: View, onName: ((String) -> Unit)?, onChange: (String) -> Unit) {
        host.choose(anchor, "快捷写法", Selectors.SHORTCUTS.map { "${it.name}　${it.about}" }) { index ->
            val shortcut = Selectors.SHORTCUTS[index]
            fun use(text: String, name: String = "${shortcut.name} $text".trim()) {
                onName?.invoke(name)
                onChange("${shortcut.name}($text)")
            }
            if (shortcut.example.isEmpty()) return@choose use("")
            if (shortcut.name == Selectors.BAG_ITEM) return@choose host.items.choose("") { use(it, Param.itemName(it)) }
            host.dialogs.prompt(shortcut.name, shortcut.example, shortcut.about) {
                require("\${" in it || shortcut.build(it) != null) { "例如：${shortcut.example}" }
                use(it)
            }
        }
    }

    private companion object {
        /** What can be at the end of a selector, see [Selectors.RANKING]. */
        val RULES = linkedMapOf(
            "" to "不指定（必须只有一个）", ":last" to "最前面的（最后画的）", ":first" to "最后面的（最先画的）", ":top" to "最上边的", ":bottom" to "最下边的",
            ":left" to "最左边的", ":right" to "最右边的", ":nth" to "第几个…", ":max" to "某个数值最大的…", ":min" to "某个数值最小的…", ":random" to "随便一个",
        )
    }
}

/**
 * Shows a condition along with everything that it's made of, so that all of it can be changed right there. As long as something is still
 * missing, that's only kept here.
 */
class ConditionRows(
    private val host: AutomationView,
    private val editor: FlowEditor,
    /** Whether it's about what a click has changed. */
    private val isAfterClick: Boolean,
    private var condition: Condition?,
    private val onChange: (Condition) -> Unit,
) {
    private val views = host.views
    private val selectors = SelectorRows(host, editor)

    fun addTo(list: LinearLayout) = show(list, condition, onRemove = null, ::change)

    private fun change(new: Condition?) {
        condition = new
        if (new != null && new.isComplete) onChange(new) else host.popups.refresh()
    }

    private fun show(list: LinearLayout, condition: Condition?, onRemove: (() -> Unit)?, onNew: (Condition?) -> Unit) {
        if (condition == null) return showTypes(list, onNew)
        val box = views.column().apply {
            val line = if (condition.isComplete) R.color.drawer_line else R.color.drawer_danger
            background = views.shape(views.color(R.color.drawer_field), 8, views.color(line))
            setPadding(views.dp(8), views.dp(3), views.dp(4), views.dp(7))
        }
        val isGroup = condition.type == Condition.Type.ALL || condition.type == Condition.Type.ANY
        box.addBelow(views.row().apply {
            minimumHeight = views.dp(34)
            if (isGroup) {
                for ((type, word) in listOf(Condition.Type.ALL to "都成立", Condition.Type.ANY to "有一个成立")) {
                    addView(views.chip(word, type == condition.type, R.color.drawer_violet) { onNew(condition.copy(type = type)) })
                    addView(View(host.context), views.dp(5), 1)
                }
                addSpace()
            } else {
                val tag = views.tag("${condition.type.word} ▾", R.color.drawer_violet)
                tag.setOnClickListener { anchor -> chooseType(anchor) { begin(it, anchor, onNew, condition) } }
                addView(tag)
                addWide(views.text(condition.type.about, 11, R.color.drawer_muted).shortenTo(1), views.dp(7))
                addView(views.link("反过来") { onNew(reverse(condition)) })
            }
            if (onRemove != null) addView(views.iconButton(R.drawable.drawer_close, "去掉这个条件", size = 13) { onRemove() })
        })
        when (condition.type) {
            Condition.Type.VALUE -> showValue(box, condition, onNew)
            Condition.Type.SAID -> box.addBelow(views.box(condition.text.ifEmpty { "点这里填写" }, isCode = false) { enterText(condition.text, onNew) })
            Condition.Type.ALL, Condition.Type.ANY -> {
                condition.parts.forEachIndexed { index, part ->
                    val holder = views.column()
                    show(holder, part, onRemove = {
                        val rest = condition.parts.filterIndexed { i, _ -> i != index }
                        onNew(rest.singleOrNull() ?: condition.copy(parts = rest).takeIf { rest.isNotEmpty() })
                    }) { new -> if (new != null) onNew(condition.copy(parts = condition.parts.toMutableList().apply { set(index, new) })) }
                    box.addBelow(holder, views.dp(5))
                }
                addMore(box) { onNew(condition.copy(parts = condition.parts + it)) }
            }
            Condition.Type.NOT -> show(box, condition.parts.firstOrNull(), onRemove = null) { onNew(condition.copy(parts = listOfNotNull(it))) }
            Condition.Type.DONE, Condition.Type.FAILED, Condition.Type.TRIAL -> {}
            else -> {
                selectors.addTo(box, condition.text.ifEmpty { null }, null, "在游戏里点一下条件里说的东西") { onNew(condition.copy(text = it)) }
                if (condition.type == Condition.Type.CHANGED || condition.type == Condition.Type.LESS) {
                    box.addBelow(views.row(views.text("看", 12, R.color.drawer_muted)).apply {
                        addWide(views.box(condition.key.ifEmpty { "显示的文字" }, isCode = false) {
                            host.dialogs.prompt("属性", condition.key, "不填就看显示的文字，例如 _stored", isCode = true) { onNew(condition.copy(key = it)) }
                        }, views.dp(6))
                    }, views.dp(4))
                }
            }
        }
        list.addBelow(box)
        // Several conditions only make sense in a group
        if (condition === this.condition && !isGroup && condition.isComplete) {
            addMore(list) { onNew(Condition(Condition.Type.ALL, parts = listOf(condition, it))) }
        }
    }

    private fun addMore(list: LinearLayout, onMore: (Condition) -> Unit) {
        val link = views.link("再加一个条件", R.drawable.sheet_add) {}
        link.setOnClickListener { anchor -> chooseType(anchor) { type -> begin(type, anchor, { if (it != null) onMore(it) }) } }
        list.addBelow(views.row(link))
    }

    private val types: List<Condition.Type>
        get() {
            val onlyAfterClick = setOf(Condition.Type.CHANGED, Condition.Type.LESS)
            val neverAfterClick = setOf(Condition.Type.DONE, Condition.Type.FAILED, Condition.Type.TRIAL)
            val hasNames = editor.examples.isNotEmpty() || editor.variables.isNotEmpty()
            return Condition.Type.entries - (if (isAfterClick) neverAfterClick else onlyAfterClick) - if (hasNames) emptySet() else setOf(Condition.Type.VALUE)
        }

    private fun showTypes(list: LinearLayout, onNew: (Condition?) -> Unit) {
        list.addBelow(views.hint("选一种条件，长按可以看说明"))
        list.addBelow(views.chips(types.map { type ->
            views.pill(type.word, R.color.drawer_violet) { begin(type, it, onNew) }.apply {
                setOnLongClickListener {
                    host.dialogs.message("${type.word}：${type.about}")
                    true
                }
            }
        }))
    }

    private fun chooseType(anchor: View, onChosen: (Condition.Type) -> Unit) =
        host.choose(anchor, "条件", types.map { "${it.word}　${it.about}" }) { onChosen(types[it]) }

    /** Asks for what a condition of this type needs. The one that it takes the place of can have some of that already. */
    private fun begin(type: Condition.Type, anchor: View, onNew: (Condition?) -> Unit, previous: Condition? = null) {
        when (type) {
            Condition.Type.VALUE -> chooseName(anchor) { onNew(Condition(type, "$$it")) }
            Condition.Type.SAID -> enterText("", onNew)
            Condition.Type.ALL, Condition.Type.ANY, Condition.Type.NOT -> onNew(Condition(type, parts = listOfNotNull(previous)))
            Condition.Type.DONE, Condition.Type.FAILED, Condition.Type.TRIAL -> onNew(Condition(type))
            else -> {
                val text = previous?.text?.takeIf { previous.type.kind == Kind.SELECTOR }.orEmpty()
                onNew(Condition(type, text))
                if (text.isEmpty()) selectors.pick("在游戏里点一下条件里说的东西") { onNew(Condition(type, it)) }
            }
        }
    }

    private fun reverse(condition: Condition) = when (condition.type) {
        Condition.Type.FOUND -> condition.copy(type = Condition.Type.MISSING)
        Condition.Type.MISSING -> condition.copy(type = Condition.Type.FOUND)
        Condition.Type.DONE -> Condition(Condition.Type.FAILED)
        Condition.Type.FAILED -> Condition(Condition.Type.DONE)
        Condition.Type.NOT -> condition.parts.firstOrNull()
        else -> Condition(Condition.Type.NOT, parts = listOf(condition))
    }

    private fun chooseName(anchor: View, onChosen: (String) -> Unit) {
        val names = (editor.examples.keys + editor.variables).toList()
        host.choose(anchor, "看哪个的值", names) { onChosen(names[it]) }
    }

    private fun showValue(list: LinearLayout, condition: Condition, onNew: (Condition?) -> Unit) {
        val (left, sign, right) = Condition.COMPARISON.matchEntire(condition.text)?.destructured?.toList() ?: listOf(condition.text, "", "")
        val name = left.trim().removePrefix("$")
        val box = views.box(name, isCode = false) {}
        box.setOnClickListener { anchor -> chooseName(anchor) { onNew(condition.copy(text = "$$it")) } }
        list.addBelow(box)
        val signs = mapOf("" to "打开", "=" to "等于", "!=" to "不等于", ">=" to "至少", "<=" to "至多", ">" to "大于", "<" to "小于")
        list.addBelow(views.chips(signs.map { (key, word) ->
            val value = right.ifEmpty { editor.examples[name] ?: "1" }
            views.chip(word, key == sign) { onNew(condition.copy(text = if (key.isEmpty()) "$$name" else "$$name $key $value")) }
        }), views.dp(6))
        if (sign.isEmpty()) return
        val param = editor.flow.paths[name]
        if (param?.type == Param.Type.CHOICES) list.addBelow(views.hint("“等于”表示勾选了它"))
        if (!param?.options.isNullOrEmpty()) {
            val chips = param!!.options.keys.map { option ->
                views.chip(option, option == right.trim(), R.color.drawer_teal) { onNew(condition.copy(text = "$$name $sign $option")) }
            }
            return list.addBelow(views.chips(chips), views.dp(6))
        }
        list.addBelow(views.box(right, isCode = false) {
            host.dialogs.prompt("和什么比较", right, "数字、文字，或者 $${"名字"}") {
                require(it.isNotEmpty()) { "不能是空的" }
                onNew(condition.copy(text = "$$name $sign $it"))
            }
        }, views.dp(6))
    }

    private fun enterText(text: String, onNew: (Condition?) -> Unit) = host.dialogs.prompt("提示里的字", text, "例如：成功") {
        require(it.isNotEmpty()) { "不能是空的" }
        onNew(Condition(Condition.Type.SAID, it))
    }
}
