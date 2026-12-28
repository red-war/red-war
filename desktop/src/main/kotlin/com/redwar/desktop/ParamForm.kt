package com.redwar.desktop

import com.redwar.core.Choices
import com.redwar.core.Flow
import com.redwar.core.GameFunction
import com.redwar.core.Param
import com.redwar.core.Stage
import com.redwar.desktop.Look.addBelow
import com.redwar.desktop.Look.pad
import java.awt.Component
import java.awt.Dimension
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JSpinner
import javax.swing.SpinnerNumberModel
import javax.swing.SwingUtilities
import javax.swing.text.DefaultFormatter
import kotlin.concurrent.thread

/** Has the player choose the values of parameters. Those within a switch only appear once that's on. */
class ParamForm(
    private val flow: Flow,
    private val args: MutableMap<String, String>,
    /** Where to look for what the player has in their bag. */
    private val findGame: () -> OpenGame?,
    private val save: () -> Unit,
    /** Shows everything again. Other parameters can appear, but the player couldn't go on with typing. */
    private val refresh: () -> Unit,
) {
    fun addTo(list: JPanel, indent: Int = 0) {
        val choices = Choices(flow, args)
        for ((path, param) in flow.paths) {
            if (!choices.isActive(path)) continue
            val inset = indent + 22 * path.count { it == '.' }
            list.addBelow(rowFor(path, param, choices[path]), 3, inset)
            if (param.about.isNotEmpty()) list.addBelow(Look.hint(param.about), 0, inset + 24)
        }
    }

    /** Only what differs from the default is kept, so that it follows when that changes along with the flow. */
    private fun type(path: String, param: Param, value: String) {
        if (value == param.default) args -= path else args[path] = value
        save()
    }

    private fun set(path: String, param: Param, value: String) {
        type(path, param, value)
        refresh()
    }

    private fun costOf(param: Param) = if (param.cost.isEmpty()) emptyList() else listOf(Look.label("花${param.cost}", Look.GOLD, 12f))

    private fun rowFor(path: String, param: Param, value: String): JComponent = when (param.type) {
        Param.Type.SWITCH ->
            Look.row(Look.checkBox(param.name, value == Param.ON) { set(path, param, if (it) Param.ON else Param.OFF) }, *costOf(param).toTypedArray())
        Param.Type.CHOICE -> labelled(param, Look.flow(param.options.keys.map { option -> Look.chip(option, option == value) { set(path, param, option) } }))
        Param.Type.CHOICES -> {
            val chosen = Param.namesIn(value)
            val isAll = chosen.size == param.options.size
            val all = Look.link(if (isAll) "全不选" else "全选") { set(path, param, if (isAll) "" else Param.join(param.options.keys)) }
            Look.column().apply {
                addBelow(Look.row(nameOf(param), all, *costOf(param).toTypedArray()))
                addBelow(Look.flow(param.options.keys.map { option ->
                    val others = if (option in chosen) chosen - option else chosen + option
                    Look.chip(option, option in chosen) { set(path, param, param.accept(Param.join(others))) }
                }), indent = 6)
            }
        }
        Param.Type.NUMBER -> {
            val model = SpinnerNumberModel(value.toIntOrNull() ?: 0, param.min ?: Int.MIN_VALUE, param.max ?: Int.MAX_VALUE, 1)
            labelled(param, JSpinner(model).apply {
                maximumSize = Dimension(100, 28)
                preferredSize = maximumSize
                // Otherwise it would wait until the player goes somewhere else
                ((editor as JSpinner.NumberEditor).textField.formatter as DefaultFormatter).commitsOnValidEdit = true
                addChangeListener { type(path, param, "${model.number}") }
            })
        }
        Param.Type.TEXT -> labelled(param, Look.field(value).apply {
            maximumSize = Dimension(320, 28)
            document.addDocumentListener(onEdit { type(path, param, text) })
        })
        Param.Type.ITEM -> {
            val field = Look.field(value, "编号，后面可以加名称")
            field.maximumSize = Dimension(230, 28)
            field.document.addDocumentListener(onEdit { if (param.accept(field.text) == field.text) type(path, param, field.text) })
            labelled(param, field, Look.link("从背包里选") { choose(field, param) { field.text = it } })
        }
        Param.Type.GROUP -> nameOf(param)
    }

    private fun nameOf(param: Param): JLabel = Look.label(param.name, Look.MUTED)
    private fun labelled(param: Param, vararg parts: Component) = Look.row(nameOf(param), *parts).pad(1, 2)

    private fun choose(owner: Component, param: Param, onChosen: (String) -> Unit) {
        val function = GameFunction.entries.find { function -> function.params.any { it === param } }
        val pack = function?.item?.takeIf { it !== param }
        val game = findGame() ?: return Look.message(owner, "先打开一个游戏窗口，才能看背包里有什么")
        if (pack == null) return ItemChooser.choose(owner, game, null, onChosen)
        val id = Param.itemNumber(Choices(flow, args)[pack.name]) ?: return Look.message(owner, "请先选好物品")
        ItemChooser.choose(owner, game, id, onChosen)
    }

    companion object {
        /** What the choices take of the player's things. */
        fun costsOf(flow: Flow, args: Map<String, String>): List<String> {
            val choices = Choices(flow, args)
            val used = flow.paths.filter { (path, param) -> param.cost.isNotEmpty() && choices.isActive(path) && choices[path] == Param.ON }
            return used.values.map { "${it.name}（${it.cost}）" }
        }
    }
}

fun onEdit(action: () -> Unit) = object : javax.swing.event.DocumentListener {
    override fun insertUpdate(event: javax.swing.event.DocumentEvent) = action()
    override fun removeUpdate(event: javax.swing.event.DocumentEvent) = action()
    override fun changedUpdate(event: javax.swing.event.DocumentEvent) {}
}

/**
 * Has the player choose something from their bag by its name, so that nobody has to know any numbers. The game only knows what's in there
 * while the bag is open, so this opens it for a moment. That doesn't use anything.
 */
object ItemChooser {
    private var isLooking = false

    /** With the number of something that has several things in it, it's about those. The lambda gets the number and the name of what was chosen. */
    fun choose(owner: Component, game: OpenGame, pack: String?, onChosen: (String) -> Unit) {
        if (isLooking) return
        if (game.isRunning) return Look.message(owner, "“${game.account.title}”正在执行流程，请等它结束")
        isLooking = true
        owner.cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.WAIT_CURSOR)
        thread(name = "items", isDaemon = true) {
            val items = runCatching { Stage(game, isTrial = true) {}.run { if (pack == null) findItems() else findContents(pack) } }.getOrNull()
            SwingUtilities.invokeLater {
                isLooking = false
                owner.cursor = null
                val problem = if (pack == null) "没能打开背包。先在“${game.account.title}”里回到基地，或者直接写编号" else "它不是自选包，或者背包里没有它，不用填这一项"
                if (items.isNullOrEmpty()) return@invokeLater Look.message(owner, problem)
                show(owner, items.sortedByDescending { it.count }, onChosen)
            }
        }
    }

    private fun show(owner: Component, items: List<Stage.Item>, onChosen: (String) -> Unit) {
        val dialog = javax.swing.JDialog(SwingUtilities.getWindowAncestor(owner), "背包里的物品", java.awt.Dialog.ModalityType.DOCUMENT_MODAL)
        val search = Look.field(hint = "按名称或编号找")
        val rows = Look.column().pad(4, 8)
        fun fill() {
            rows.removeAll()
            for (item in items.filter { search.text in it.name || search.text in it.id }) rows.addBelow(RowPanel().apply {
                pad(5, 8)
                add(Look.label(item.name))
                add(Look.label("${item.id} · ${item.count} 个", Look.MUTED, 12f), java.awt.BorderLayout.EAST)
                addMouseListener(object : java.awt.event.MouseAdapter() {
                    override fun mousePressed(event: java.awt.event.MouseEvent) {
                        dialog.dispose()
                        onChosen("${item.id} ${item.name}")
                    }
                })
            })
            rows.revalidate()
            rows.repaint()
        }
        search.document.addDocumentListener(onEdit(::fill))
        fill()
        dialog.contentPane.add(Look.row(search).pad(10, 12), java.awt.BorderLayout.NORTH)
        dialog.contentPane.add(Look.scroll(rows))
        dialog.setSize(420, 520)
        dialog.setLocationRelativeTo(owner)
        dialog.isVisible = true
    }
}
