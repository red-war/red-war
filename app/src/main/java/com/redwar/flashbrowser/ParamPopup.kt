package com.redwar.flashbrowser

import android.view.View
import android.widget.LinearLayout
import com.redwar.core.Param
import com.redwar.flashbrowser.SheetViews.Companion.addBelow
import com.redwar.flashbrowser.SheetViews.Companion.addSpace

/** Everything about a parameter of a flow. */
class ParamPopup(host: AutomationView, private val editor: FlowEditor, private val param: Param) : SheetPopup(host) {
    override val title get() = "参数：${param.name}"
    private val path get() = editor.flow.paths.entries.first { it.value === param }.key
    private val siblings get() = (listOf(editor.flow.params) + editor.flow.paths.values.map { it.parts }).first { list -> list.any { it === param } }

    override fun show(list: LinearLayout) {
        if (editor.flow.paths.values.none { it === param }) return close()
        fun add(name: String, view: View) = list.run {
            addBelow(views.caption(name))
            addBelow(view)
        }
        fun change(action: () -> Unit) = editor.change(action = action)
        add("名字", views.box(param.name, isCode = false) { host.dialogs.prompt("参数名字", param.name, "文字、数字和下划线", onEnter = ::rename) })
        add("类型", views.chips(Param.Type.entries.map { type -> views.chip(type.word, type == param.type) { change { switchTo(type) } } }))
        when (param.type) {
            Param.Type.SWITCH -> {
                add("默认", views.chips(listOf(Param.ON, Param.OFF).map { value ->
                    views.chip(value, value == param.default) { change { param.default = value } }
                }))
                add("会花掉什么（会标成黄色提醒）", views.box(param.cost.ifEmpty { "不花东西" }, isCode = false) {
                    host.dialogs.prompt("会花掉什么", param.cost, "例如：演习令") { change { param.cost = it } }
                })
            }
            Param.Type.CHOICE, Param.Type.CHOICES -> {
                val isSingle = param.type == Param.Type.CHOICE
                add("可以选的内容", views.box(textOf(param.options), isCode = false) {
                    host.dialogs.prompt("可以选的内容", textOf(param.options), "每行一项。需要时写“名字 = 选择器里用的值”", lines = 4) { text ->
                        val options = optionsIn(text)
                        require(isSingle || options.keys.none { Param.SEPARATOR in it }) { "名字里不能有“${Param.SEPARATOR}”" }
                        change {
                            val isAll = param.default == Param.join(param.options.keys)
                            param.options = options
                            if (!isSingle) param.default = if (isAll) Param.join(options.keys) else param.accept(param.default)
                            if (isSingle && param.default !in options) param.default = options.keys.first()
                        }
                    }
                })
                val chosen = if (isSingle) listOf(param.default) else Param.namesIn(param.default)
                add(if (isSingle) "默认" else "默认勾选", views.chips(param.options.keys.map { value ->
                    views.chip(value, value in chosen) {
                        val names = if (isSingle) listOf(value) else if (value in chosen) chosen - value else chosen + value
                        change { param.default = param.accept(Param.join(names)) }
                    }
                }))
            }
            Param.Type.NUMBER -> {
                fun number(name: String, value: Int?, set: (Int?) -> Unit) = add(name, views.box(value?.toString() ?: "不限", isCode = false) {
                    host.dialogs.prompt(name, value?.toString().orEmpty(), isNumber = true) { text ->
                        val number = if (text.isEmpty() && name != "默认") null else requireNotNull(text.toIntOrNull()) { "请写整数" }
                        change { set(number) }
                    }
                })
                number("默认", param.default.toInt()) { param.default = "$it" }
                number("最小", param.min) { param.min = it }
                number("最大", param.max) { param.max = it }
            }
            Param.Type.TEXT -> add("默认", views.box(param.default.ifEmpty { "空" }, isCode = false) {
                host.dialogs.prompt("默认的文字", param.default) { change { param.default = it } }
            })
            Param.Type.ITEM -> add("默认", views.box(param.default.ifEmpty { "点这里选" }, isCode = false) {
                host.items.choose(param.default) { change { param.default = it } }
            })
            Param.Type.GROUP -> {}
        }
        add("说明", views.box(param.about.ifEmpty { "没有" }, isCode = false) { host.dialogs.prompt("说明", param.about) { change { param.about = it } } })
        if (param.type == Param.Type.SWITCH || param.type == Param.Type.GROUP) {
            add(if (param.type == Param.Type.SWITCH) "下级参数（打开时才显示）" else "组里的参数", views.column().apply {
                val parts = param.parts.map { part -> views.pill(part.name, R.color.drawer_gold) { host.popup(ParamPopup(host, editor, part)) } }
                addBelow(views.chips(parts + views.pill("＋ 添加", R.color.drawer_blue) { editor.addParam(param.parts) }))
            })
        }
        list.addBelow(views.hint("步骤里写 \${$path} 会换成它的值，也可以在“如果”里按它决定做不做。"), views.dp(12))
    }

    private fun switchTo(type: Param.Type) {
        param.type = type
        param.min = null
        param.max = null
        val hasOptions = type == Param.Type.CHOICE || type == Param.Type.CHOICES
        param.options = if (!hasOptions) emptyMap() else param.options.ifEmpty { mapOf("甲" to "甲", "乙" to "乙") }
        param.default = when (type) {
            Param.Type.SWITCH -> Param.OFF
            Param.Type.CHOICE -> param.options.keys.first()
            Param.Type.CHOICES -> Param.join(param.options.keys)
            Param.Type.NUMBER -> "1"
            else -> ""
        }
    }

    /** The steps use it by its name. */
    private fun rename(name: String) {
        require(Param.NAME.matches(name)) { "只能用文字、数字和下划线，最多 24 个字" }
        if (name == param.name) return
        require(siblings.none { it.name == name }) { "已经有这个名字了" }
        val old = path
        editor.change {
            param.name = name
            editor.flow.renameUses(old, path)
        }
    }

    override fun showActions(bar: LinearLayout) {
        val index = siblings.indexOfFirst { it === param }
        fun move(to: Int) = editor.change { siblings.run { add(to, removeAt(index)) } }
        bar.addView(views.iconButton(R.drawable.sheet_delete, "删除", R.color.drawer_danger, onClick = ::delete))
        if (index > 0) bar.addView(views.iconButton(R.drawable.sheet_up, "上移", R.color.drawer_text) { move(index - 1) })
        if (index < siblings.lastIndex) bar.addView(views.iconButton(R.drawable.sheet_down, "下移", R.color.drawer_text) { move(index + 1) })
        bar.addSpace()
        bar.addView(views.button("完成", tint = R.color.drawer_teal, isMain = true) { close() })
    }

    private fun delete() {
        val uses = editor.flow.usesOf(path)
        if (uses.isNotEmpty()) {
            return host.dialogs.explain("还不能删除", "这些步骤还在用它，请先修改：\n" + uses.joinToString("\n") { "· ${it.title}" })
        }
        val siblings = siblings
        close()
        editor.change { siblings.removeAll { it === param } }
    }

    companion object {
        /** One line for each option. */
        fun textOf(options: Map<String, String>) =
            options.entries.joinToString("\n") { (name, value) -> if (name == value) name else "$name = $value" }

        fun optionsIn(text: String): Map<String, String> {
            val lines = text.lines().map(String::trim).filter(String::isNotEmpty)
            require(lines.isNotEmpty()) { "至少要有一项" }
            return lines.associate { line -> line.substringBefore('=').trim() to line.substringAfter('=').trim() }.also { options ->
                require(options.size == lines.size && options.keys.none(String::isEmpty)) { "有重复的或者空的" }
            }
        }
    }
}
