package com.redwar.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class HarvestTest {
    @get:Rule val folder = TemporaryFolder()

    /** A stage without windows. Only the order and timing of the tasks are under test. */
    private class EmptyGame : Game() {
        override val width = 950
        override val height = 730
        override val hasMouse = false
        override fun onMouse(action: MouseAction, x: Float, y: Float) = error("unexpected mouse event")
        override fun cancelClicks(through: Long) {}
        override fun selectorError(selector: String): String? = null
        override fun send(id: Long, question: Question): Boolean {
            check(question is Question.Find)
            onAnswer(id, "[]")
            return true
        }
    }

    @Test fun theRunnerFinishesActivitiesBeforeClaimsInBothModes() {
        // Keep the library in the old order. Even newly added activities must come before the claims.
        val names = listOf("每日任务", "周任务", "收取资源")
        val library = FlowLibrary(folder.root, names.associateWith { "起点: 当前画面\n步骤:\n  - 提示: $it\n" })
        val preset = library.loadPreset(FlowLibrary.DEFAULT)
        preset.items.forEach { it.isOn = true }
        val game = EmptyGame()
        val tasks = preset.tasks { FlowProgram.compile(it, library::load, game::selectorError) }
        for (trial in listOf(true, false)) {
            val events = mutableListOf<Pair<String, Long>>()
            val problems = mutableListOf<String>()
            val done = CompletableFuture<String?>()
            val listener = object : FlowRunner.Listener {
                override fun onTask(number: Int) {}
                override fun onStep(order: FlowProgram.Order) {}
                override fun onNote(text: String) { events += text to uptime() }
                override fun onReason(text: String) {}
                override fun onProblem(text: String, file: String?, line: Int) { problems += text }
                override fun onFound(rect: List<Int>) {}
                override fun onEnd(message: String?) { done.complete(message) }
            }
            FlowRunner(game, tasks, trial, 0, {}, listener).start()
            assertNull(done.get(8, TimeUnit.SECONDS))
            assertTrue(problems.toString(), problems.isEmpty())
            assertEquals(listOf("收取资源", "每日任务", "周任务"), events.map { it.first })
            assertTrue(events.zipWithNext().all { (first, second) -> second.second - first.second >= 490 })
        }
    }
}
