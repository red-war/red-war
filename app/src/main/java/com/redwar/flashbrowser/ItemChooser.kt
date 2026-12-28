package com.redwar.flashbrowser

import android.util.Log
import com.redwar.core.Param
import com.redwar.core.Stage
import kotlin.concurrent.thread

/**
 * Has the player choose something from their bag by its name, so that nobody has to know any numbers. The game only knows what's in there
 * while the bag is open, so this opens it for a moment. That doesn't use anything.
 */
class ItemChooser(private val host: AutomationView) {
    private var isLooking = false

    /** The lambda gets the number and the name, such as `110018 战略自选宝箱`. */
    fun choose(current: String, onChosen: (String) -> Unit) = look("正在看背包里有什么…", Stage::findItems) { items ->
        val sorted = items.orEmpty().sortedByDescending { it.count }
        show("背包里的物品", sorted, current, "没能打开背包。先在游戏里回到基地，或者直接写编号", onChosen) { "编号 ${it.id}，有 ${it.count} 个" }
    }

    /** The same for what's in something that has several things to choose from. */
    fun chooseContents(pack: String, current: String, onChosen: (String) -> Unit) {
        val id = Param.itemNumber(pack) ?: return host.dialogs.message("请先选好物品")
        look("正在看“${Param.itemName(pack)}”里有什么…", { it.findContents(id) }) { items ->
            val problem = "“${Param.itemName(pack)}”不是自选包，或者背包里没有它，不用填这一项"
            if (items.isNullOrEmpty()) return@look host.dialogs.message(problem)
            show("“${Param.itemName(pack)}”里的物品", items, current, problem, onChosen) { "编号 ${it.id}" }
        }
    }

    private fun show(
        title: String, items: List<Stage.Item>, current: String, problem: String, onChosen: (String) -> Unit, describe: (Stage.Item) -> String,
    ) {
        val write = {
            host.dialogs.prompt("物品编号", current, "例如 110018，后面可以加名称") { text ->
                val id = requireNotNull(Param.itemNumber(text)) { "以数字编号开头，例如 110018" }
                // The player only has to know the number
                onChosen(items.find { it.id == id && Param.itemName(text) == text }?.let { "$id ${it.name}" } ?: text)
            }
        }
        if (items.isEmpty()) {
            host.dialogs.message(problem)
            return write()
        }
        host.menu(null, title, items.map { "${it.name}　${describe(it)}" to { onChosen("${it.id} ${it.name}") } } + ("手动填写　写物品编号" to write))
    }

    private fun <T> look(message: String, action: (Stage) -> T, onDone: (T?) -> Unit) {
        if (isLooking) return
        if (host.isRunning) return host.dialogs.message("流程正在运行，请等它结束")
        val game = host.game.player ?: return host.dialogs.message("请先进入游戏")
        isLooking = true
        host.dialogs.message(message)
        thread(name = "items") {
            val result = try {
                action(Stage(game, isTrial = true) {})
            } catch (e: Exception) {
                Log.w("ItemChooser", "The bag can't be looked at", e)
                null
            }
            host.post {
                isLooking = false
                if (host.isOpen) onDone(result)
            }
        }
    }
}
