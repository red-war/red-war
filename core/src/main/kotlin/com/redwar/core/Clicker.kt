package com.redwar.core

import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread

/** One run in one game. Each window has its own clock and waits for its own answers, never for another window. */
class Clicker(
    private val game: Game,
    targets: List<Target>,
    private val interval: Int,
    private val rounds: Int,
    private val onProgress: (Long, Int) -> Unit,
    private val onEnd: (String?) -> Unit,
) {
    sealed interface Target {
        val label: String
    }

    /** Pixels of the client area where this was picked, without window borders or the title bar. */
    data class Point(val x: Int, val y: Int, val width: Int, val height: Int) : Target {
        override val label get() = "坐标 ($x, $y) · $width×$height"

        fun at(w: Int, h: Int): Question.Tap {
            require(width > 0 && height > 0 && x in 0 until width && y in 0 until height) { "坐标不在游戏画面内" }
            require(w > 0 && h > 0) { "游戏画面还没准备好" }
            return Question.Tap((x.toLong() * w / width).toInt(), (y.toLong() * h / height).toInt(), w, h)
        }
    }

    data class Selector(val text: String) : Target {
        override val label get() = "选择器 $text"
    }

    private val targets = targets.toList()
    private val worker = thread(name = "clicker", isDaemon = true, start = false, block = ::work)
    @Volatile var isStopped = false
        private set

    fun start() = worker.start()

    fun stop() {
        if (isStopped) return
        isStopped = true
        worker.interrupt()
        game.cancelClicks()
    }

    private fun work() {
        val reason = try {
            val steps = prepare(targets, interval, rounds, game::selectorError)
            val stage = Stage(game, false) {}
            var round = 0L
            var nextUpdate = 0L
            while (rounds == 0 || round < rounds) {
                round++
                for ((index, target) in steps.withIndex()) {
                    if (isStopped) throw InterruptedException()
                    val now = uptime()
                    if (now >= nextUpdate) {
                        onProgress(round, index + 1)
                        nextUpdate = now + PROGRESS_INTERVAL
                    }
                    stage.watchMedals()
                    when (target) {
                        is Point -> if (!press(target.at(game.width, game.height))) {
                            throw Stage.StopException("第 ${index + 1} 个坐标的画面大小已改变")
                        }
                        is Selector -> {
                            val question = Question.Press(target.text)
                            val until = uptime() + FIND_TIME
                            while (!press(question)) {
                                if (uptime() >= until) throw Stage.StopException("第 ${index + 1} 个目标没有唯一可点击的匹配：${target.text}")
                                Thread.sleep(100)
                            }
                        }
                    }
                    if (!game.hasMouse) game.onMouse(MouseAction.LEAVE)
                    // As in MultiWar the interval starts after each click, including the last one of the round.
                    Thread.sleep(interval.toLong())
                }
            }
            stage.watchMedals()
            null
        } catch (_: InterruptedException) {
            "已停止"
        } catch (_: TimeoutException) {
            "游戏没有响应"
        } catch (e: Exception) {
            e.message ?: "连点出错"
        } finally {
            isStopped = true
            game.cancelClicks()
        }
        onEnd(reason)
    }

    private fun press(question: Question): Boolean {
        val answer = game.askWhile(question) { !isStopped }
        return when (answer.get(5, TimeUnit.SECONDS)) {
            "true" -> true
            "false" -> false
            else -> throw Stage.StopException(if (isStopped) "已停止" else "游戏已关闭、刷新或暂时不能点击")
        }
    }

    companion object {
        const val DEFAULT_INTERVAL = 200
        const val DEFAULT_ROUNDS = 0
        private const val FIND_TIME = 5_000L
        private const val PROGRESS_INTERVAL = 200L

        fun validate(targets: List<Target>, interval: Int, rounds: Int, selectorError: (String) -> String?) {
            prepare(targets, interval, rounds, selectorError)
        }

        private fun prepare(targets: List<Target>, interval: Int, rounds: Int, selectorError: (String) -> String?): List<Target> {
            require(targets.isNotEmpty()) { "请先添加点击目标" }
            require(interval in 1..10_000) { "间隔应为 1～10000 毫秒" }
            require(rounds in 0..100_000) { "重复轮数应为 0～100000，0 表示无限循环" }
            return targets.mapIndexed { index, target ->
                when (target) {
                    is Point -> target.also { it.at(it.width, it.height) }
                    is Selector -> {
                        val selector = Selectors.resolve(target.text)
                        require(selector.isNotBlank()) { "第 ${index + 1} 个选择器不能为空" }
                        val problem = selectorError(selector)
                        require(problem == null) { "第 ${index + 1} 个选择器有误：$problem" }
                        Selector(selector)
                    }
                }
            }
        }
    }
}
