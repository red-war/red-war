package com.redwar.flashbrowser

import android.widget.LinearLayout
import com.redwar.core.Clicker
import com.redwar.flashbrowser.SheetViews.Companion.addBelow
import com.redwar.flashbrowser.SheetViews.Companion.addWide
import com.redwar.flashbrowser.SheetViews.Companion.shortenTo

/** A sequence belongs to the current panel. Nothing starts when the panel is opened again. */
class ClickerPage(host: AutomationView) : SheetPage(host) {
    override val title = "连点器"
    override val place = PLACE
    private val targets = mutableListOf<Clicker.Target>()
    private var bySelector = false
    private var interval = Clicker.DEFAULT_INTERVAL
    private var rounds = Clicker.DEFAULT_ROUNDS
    private var result = ""
    private val repetitions get() = if (rounds == 0) "无限循环" else "$rounds 轮"
    override val note get() = "${targets.size} 个点 · $interval 毫秒 · $repetitions"

    override fun show(list: LinearLayout) {
        if (!host.isBusy) {
            list.addBelow(views.chips(listOf(
                views.chip("坐标", !bySelector) { bySelector = false; host.refresh() },
                views.chip("选择器", bySelector) { bySelector = true; host.refresh() },
            )))
            list.addBelow(views.row().apply {
                addWide(views.button("取一点", R.drawable.drawer_inspect, R.color.drawer_teal, onClick = ::pick))
                addWide(views.button("手动添加", R.drawable.sheet_add, onClick = ::manual), views.dp(5))
            }, views.dp(6))
            list.addBelow(views.row().apply {
                addWide(views.link("间隔 $interval 毫秒") {
                    host.dialogs.prompt("点击间隔（毫秒）", "$interval", "1～10000", isNumber = true) { value ->
                        interval = requireNotNull(value.toIntOrNull()?.takeIf { it in 1..10000 }) { "请输入 1～10000 的整数" }
                        host.refresh()
                    }
                })
                addWide(views.link("重复：$repetitions") {
                    host.dialogs.prompt("重复轮数（0 为无限）", "$rounds", "0～100000", isNumber = true) { value ->
                        rounds = requireNotNull(value.toIntOrNull()?.takeIf { it in 0..100000 }) { "请输入 0～100000 的整数" }
                        host.refresh()
                    }
                })
            })
            if (result.isNotEmpty()) list.addBelow(views.text(result, 12, R.color.drawer_gold))
            if (targets.isEmpty()) list.addBelow(views.hint("取一点不会实际点击。连续录制会把点击传给游戏。点完整个列表算一轮。"))
        }
        if (targets.isEmpty()) return
        list.addBelow(views.row().apply {
            addWide(views.caption("点击顺序"))
            if (!host.isBusy) addView(views.link("清空", tint = R.color.drawer_danger) {
                host.dialogs.confirm("清空点位", "删除全部 ${targets.size} 个点？", "清空") { targets.clear(); changed() }
            })
        })
        targets.forEachIndexed { i, target ->
            list.addBelow(views.row().apply {
                addView(views.tag("${i + 1}", R.color.drawer_teal))
                addWide(views.text(target.label, 12).shortenTo(3), views.dp(6))
                if (!host.isBusy) addView(views.iconButton(R.drawable.sheet_delete, "删除第 ${i + 1} 个点") {
                    targets.removeAt(i)
                    changed()
                })
            }, views.dp(3))
        }
    }

    override fun showActions(bar: LinearLayout) {
        bar.addWide(views.button("开始录制", R.drawable.sheet_record, onClick = ::record))
        bar.addWide(views.button("循环点击", R.drawable.sheet_play, R.color.drawer_teal, isMain = true, onClick = ::start), views.dp(5))
    }

    private fun changed() {
        result = ""
        host.refresh()
    }

    private fun append(target: Clicker.Target) {
        targets += target
        changed()
    }

    private fun pick() {
        val selector = bySelector
        host.pick(if (selector) "点一下要选的控件" else "点一下要记录的位置", acceptsPoint = !selector) picked@{ tap ->
            if (!selector) return@picked tap.point?.let(::append) ?: host.dialogs.message("请点在游戏画面内")
            val choices = tap.choices.distinctBy { it.selector }
            if (choices.size == 1) append(Clicker.Selector(choices.first().selector))
            else host.choose(null, "选择器", choices.map { it.selector }) { append(Clicker.Selector(choices[it].selector)) }
        }
    }

    private fun manual() {
        val player = host.game.player ?: return
        if (bySelector) {
            host.dialogs.prompt("添加选择器", "", "例如 #bHero", isCode = true) {
                val target = Clicker.Selector(it)
                Clicker.validate(listOf(target), interval, rounds, player::selectorError)
                append(target)
            }
        } else {
            val (width, height) = player.width to player.height
            host.dialogs.prompt("游戏内坐标（$width × $height）", "", "左上角为原点，例如 100, 200") { value ->
                val pair = value.split(Regex("""[,，\s]+""")).map { it.toIntOrNull() }
                require(pair.size == 2 && pair.all { it != null }) { "请输入 X, Y 两个整数" }
                val point = Clicker.Point(pair[0]!!, pair[1]!!, width, height)
                point.at(width, height)
                append(point)
            }
        }
    }

    private fun record() {
        val player = host.game.player ?: return
        val kind = if (bySelector) "选择器" else "坐标"
        val reset = if (targets.isEmpty()) "" else "原有点位会清空。"
        host.dialogs.confirm("按$kind 录制", "${reset}录制时会实际点击游戏，拖动不计入。", "开始录制") {
            if (host.game.player !== player || !host.isOpen || host.isBusy) return@confirm
            result = ""
            targets.clear()
            host.recordClicks(pointsOnly = !bySelector) { tap ->
                val target = if (bySelector) tap.choices.firstOrNull()?.let { Clicker.Selector(it.selector) } else tap.point
                if (target == null) "没有识别到目标，未记录" else {
                    targets += target
                    "第 ${targets.size} 点：${target.label}"
                }
            }
        }
    }

    private fun start() {
        val player = host.game.player ?: return
        if (!host.safely { Clicker.validate(targets, interval, rounds, player::selectorError) }) return
        val text = "$note。将实际点击，已发生的消耗无法撤回。关闭面板或切到后台会停止。"
        host.dialogs.confirm("循环点击", text, "开始") {
            if (host.game.player !== player || !host.isOpen || host.isBusy) return@confirm
            result = ""
            host.repeatClicks(targets.toList(), interval, rounds) { result = it ?: "已完成 $rounds 轮" }
        }
    }

    companion object {
        const val PLACE = "clicker"
    }
}
