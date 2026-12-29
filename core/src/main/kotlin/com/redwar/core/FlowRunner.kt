package com.redwar.core

import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread

/**
 * Does flows one after another, in the background. With [isTrial], it only finds out what there is to get.
 *
 * The listener is called from another thread.
 */
class FlowRunner(
    private val game: Game,
    private val tasks: List<Task>,
    private val isTrial: Boolean,
    /** How long to wait before it begins, in milliseconds. */
    private val delay: Long,
    /** Adds a line to what is kept for error reports. */
    private val journal: (String) -> Unit,
    private val listener: Listener,
) {
    /** A flow along with what was chosen for its parameters. */
    class Task(val program: FlowProgram, val args: Map<String, String> = emptyMap(), val waitAfterMillis: Long = 0L)

    interface Listener {
        /** This one is next. They are counted from 0. */
        fun onTask(number: Int)
        fun onStep(order: FlowProgram.Order)
        fun onCondition(order: FlowProgram.Order, matched: Boolean) {}

        /** Something for the player to know. */
        fun onNote(text: String)

        /** The flow has come to its end here on purpose, and this is what it says about that. */
        fun onReason(text: String)

        /** The rest of a flow couldn't be done, because of the step at this line. The file isn't known if it's about the game itself. */
        fun onProblem(text: String, file: String?, line: Int)

        /** Something was found here, given by its left and upper edge, width and height in pixels of the surface. */
        fun onFound(rect: List<Int>)

        /** The message tells why it has ended before everything was done. */
        fun onEnd(message: String?)
    }

    private val worker = thread(name = "flow", start = false, block = ::work)

    /** When the current flow has to be done, and how many minutes that takes at most. */
    private var end = 0L
    private var maxTime = 0

    fun start() = worker.start()
    fun stop() {
        worker.interrupt()
        game.cancelClicks()
    }

    private fun work() {
        val message = try {
            Thread.sleep(delay)
            workThroughTasks()
            null
        } catch (_: InterruptedException) {
            "已停止"
        } catch (e: Stage.StopException) {
            e.message
        } catch (_: TimeoutException) {
            "游戏没有响应"
        } catch (e: Exception) {
            // There's a mistake in how flows are run
            e.printStackTrace()
            "执行出错：${e.message ?: e.javaClass.simpleName}"
        } finally {
            game.cancelClicks()
        }
        message?.let { tellProblem(it) }
        listener.onEnd(message)
    }

    private fun workThroughTasks() {
        var notes = 0
        val stage = Stage(game, isTrial) {
            notes++
            note(it)
        }
        stage.watchMedals()
        tasks.forEachIndexed { i, task ->
            listener.onTask(i)
            notes = 0
            maxTime = task.program.maxTime
            end = uptime() + maxTime * 60_000L
            val isForBase = task.program.flow.isForBase
            if (isForBase) stage.begin()
            val isDone = try {
                task.program.run(task.args, Actor(stage))?.let(listener::onReason)
                true
            } catch (e: FlowProgram.Stopped) {
                tellProblem(e.message!!, e.file, e.line)
                false
            } catch (e: IllegalArgumentException) {
                tellProblem(e.message ?: "执行出错")
                false
            }
            stage.endHurry()
            if (isDone && notes == 0 && (isForBase || tasks.size > 1)) note(if (isForBase) "没有可以领取的" else "完成")
            // It's easier to see what has gone wrong with a flow on its own if its windows are still there
            if (tasks.size == 1 && !(isDone && isForBase)) return
            stage.closeAll()
            // MultiWar gives the game half a second after each preset item to apply its results.
            if (task.waitAfterMillis > 0) Thread.sleep(task.waitAfterMillis)
        }
        if (tasks.any { it.program.flow.isForBase }) stage.end()
    }

    private fun note(text: String) {
        journal("flow: $text")
        listener.onNote(text)
    }

    private fun tellProblem(text: String, file: String? = null, line: Int = 0) {
        journal("flow stopped: $text" + if (file == null) "" else " ($file:$line)")
        listener.onProblem(text, file, line)
    }

    private inner class Actor(private val stage: Stage) : FlowProgram.Actor {
        override val isTrial get() = this@FlowRunner.isTrial

        override fun onStep(order: FlowProgram.Order) {
            if (uptime() > end) {
                throw FlowProgram.Stopped(order.file, order.step.line, "已经超过 $maxTime 分钟，不再继续")
            }
            listener.onStep(order)
        }

        override fun onCondition(order: FlowProgram.Order, matched: Boolean) = listener.onCondition(order, matched)

        override fun note(text: String) = stage.note(text)

        override fun test(condition: Condition) = when (condition.type) {
            Condition.Type.FOUND -> stage.appears(condition.text)
            Condition.Type.MISSING -> !stage.appears(condition.text)
            Condition.Type.SAID -> stage.hasSaid(condition.text)
            else -> error("“${condition.type.word}” isn't about the game")
        }

        override fun perform(order: FlowProgram.Order): String? {
            val seconds = order.number("超时")
            val attempts = order.number("重试")?.toInt() ?: 1
            return when (order.action) {
                Action.CLICK -> stage.click(order.selector, seconds ?: WAITING_TIME)
                Action.OPEN -> stage.open(order.selector, order.selector("出现")!!, attempts, seconds)
                Action.SHOW -> stage.show(order.selector, order.selector("出现")!!, attempts, seconds)
                Action.TAKE -> take(order)
                Action.CLOSE -> stage.closeAll().let { null }
                Action.CENTER -> stage.center(order.selector, seconds ?: WAITING_TIME)
                Action.WAIT -> stage.waitFor(order.selector, seconds ?: WAITING_TIME).orElse("一直没有出现")
                Action.VANISH -> stage.waitCalmly(seconds ?: WAITING_TIME) { !stage.has(order.selector) }.orElse("一直没有消失")
                Action.PAUSE -> stage.pause(order.number()!!).let { null }
                Action.TYPE -> stage.type(order.selector, order.text("内容")!!)
                Action.USE -> use(order, GameFunction.of(order.text()!!)!!)
                Action.LOCATE -> locate(order, seconds ?: 1.0)
                Action.READ -> read(order)
                else -> error("“${order.action.word}” isn't about the game")
            }.also {
                if (order.action in CLICKS) stage.watchMedals()
                if (order.action != Action.CLICK) stage.hasSettled()
            }
        }

        private fun Boolean.orElse(problem: String) = if (this) null else problem

        private fun use(order: FlowProgram.Order, function: GameFunction): String? {
            val choices = order.choicesFor(function)
            fun remember(result: String) {
                order.step.text("存为")?.let { order.remember(it, result) }
            }
            return when (function) {
                // Nothing has been attacked then
                GameFunction.FIGHT -> if (isTrial) null.also { remember("") } else {
                    stage.fight(choices["跳过"] == Param.ON, choices["最多等"].toDouble(), choices["留意"].trim()) {
                        note("${order.title}：$it")
                        remember(it)
                    }
                }
                GameFunction.NEIGHBOR -> stage.findNeighbor(choices["城市"], ::remember)
                GameFunction.GARRISON -> stage.findGarrison(choices["城市"], ::remember)
                GameFunction.STORAGE -> {
                    val storage = stage.findStorage(Resource.entries.first { it.word == choices["资源"] })
                    storage?.let { remember("${maxOf(0, it.capacity - it.current)}") }
                    if (storage == null) "没有看到仓库容量" else null
                }
                GameFunction.USE_ITEM -> withItem(choices["物品"]) { id, name ->
                    val choice = Param.itemNumber(choices["自选"]).orEmpty()
                    stage.useItem(id, name, choices["数量"].toInt(), choice) { remember("$it") }
                }
                GameFunction.COUNT_ITEM -> withItem(choices["物品"]) { id, _ -> stage.countItem(id) { remember("$it") } }
                GameFunction.REFILL -> {
                    val words = Param.namesIn(choices["资源"])
                    val resources = Resource.entries.filterTo(mutableSetOf()) { it.word in words }
                    if (resources.isEmpty()) "还没有选资源" else {
                        stage.refill(resources, choices["至少"].toLong(), choices["多备几份"] == Param.ON, choices["打开组合包"] == Param.ON) { remember("$it") }
                    }
                }
                GameFunction.GENERAL -> stage.findGeneral(choices.optionsOf("将领").values.toList(), ::remember)
                GameFunction.HURRY -> if (isTrial) null else stage.hurry(choices.optionsOf("战斗"))
                GameFunction.RANDOM -> {
                    val (first, last) = listOf("从", "到").map { choices[it].toInt() }.sorted()
                    remember("${(first..last).random()}")
                    null
                }
            }
        }

        private fun withItem(item: String, action: (String, String) -> String?): String? {
            val id = Param.itemNumber(item) ?: return "还没有选物品"
            return action(id, Param.itemName(item))
        }

        private fun take(order: FlowProgram.Order): String? {
            val watch = order.step.condition("直到")?.let { { watch(order) } }
            val most = order.number("最多")?.toInt() ?: Int.MAX_VALUE
            val counter = order.selector("剩余次数")
            val selectors = order.selectors
            val free = order.step.text("次数格式")?.let(::Regex) ?: Stage.FREE
            val rest = order.number("间隔") ?: 1.0
            val problem = when {
                counter != null -> stage.takeFree(order.title, counter, selectors, free, most, rest, watch)
                order.text("逐个") != null -> stage.takeEach(order.title, selectors.joinToString(), most, rest, watch)
                else -> selectors.map { stage.take(order.title, it, rest, watch) }.let { results ->
                    if (null in results) null else results.filterNotNull().max()
                }
            }
            if (problem == Stage.NOTHING) order.text("没有时")?.let(::note)
            return problem
        }

        /** Notes how things are now, and returns what tells whether the game has reacted since then. */
        private fun watch(order: FlowProgram.Order): () -> Boolean {
            val comparisons = listOf(Condition.Type.CHANGED, Condition.Type.LESS)
            fun measure(condition: Condition) = stage.measure(condition.text, condition.key, condition.type == Condition.Type.LESS)
            val before = order.conditions("直到").filter { it.type in comparisons }.associateWith(::measure)
            fun hasChanged(condition: Condition) = when (condition.type) {
                Condition.Type.CHANGED -> measure(condition) != before[condition]
                Condition.Type.LESS -> (measure(condition) as Double) < (before[condition] as Double)
                else -> test(condition)
            }
            return { order.isMet("直到", ::hasChanged) != false }
        }

        private fun locate(order: FlowProgram.Order, seconds: Double): String? {
            var found = emptyList<Stage.Element>()
            stage.waitCalmly(seconds) {
                found = stage.find(order.selector)
                found.isNotEmpty()
            }
            if (found.size != 1) return if (found.isEmpty()) "没有找到" else "有 ${found.size} 个符合"
            listener.onFound(found.single().rect)
            note("${order.title}：找到了")
            return null
        }

        private fun read(order: FlowProgram.Order): String? {
            val key = order.text("属性")
            stage.appears(order.selector)
            val found = when {
                order.text("合计") != null -> stage.sum(order.selector, key.orEmpty())
                key == null -> stage.text(order.selector)
                else -> stage.find(order.selector, key).firstOrNull()?.get(key)
            }
            if (found == null) return "没有找到"
            val format = order.step.text("格式")?.let(::Regex)
            val text = if (format == null) found.trim() else format.find(found)?.run { groupValues.getOrElse(1) { value } }
            order.remember(order.step.text("存为")!!, text ?: return "“${found.take(40)}”不符合格式")
            return null
        }
    }

    private companion object {
        /** In seconds. */
        const val WAITING_TIME = 8.0
        val CLICKS = listOf(Action.CLICK, Action.OPEN, Action.SHOW)
    }
}
