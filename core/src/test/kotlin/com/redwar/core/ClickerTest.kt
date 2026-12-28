package com.redwar.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ClickerTest {
    private class Window(override var width: Int, override var height: Int) : Game() {
        override val hasMouse = false
        val presses = CopyOnWriteArrayList<String>()
        val first = CountDownLatch(1)
        var selectorAttempts = 0
        var misses = 0
        var wait = false
        var spent = false
        @Volatile var cancelled = 0L
        val delayed = mutableListOf<Long>()

        override fun onMouse(action: MouseAction, x: Float, y: Float) = assertEquals(MouseAction.LEAVE, action)
        override fun selectorError(selector: String) = if (selector == "#bad!") "!" else null
        override fun cancelClicks(through: Long) { cancelled = through }
        override fun send(id: Long, question: Question): Boolean {
            when (question) {
                is Question.Find -> {
                    val balance = if (spent && presses.isNotEmpty()) 97 else 100
                    onAnswer(id, """[{"label":"$balance","rect":[1,2,3,4]}]""")
                    return true
                }
                is Question.Tap -> {
                    assertEquals(width, question.width)
                    assertEquals(height, question.height)
                    presses += "${question.x},${question.y}"
                }
                is Question.Press -> {
                    if (selectorAttempts++ < misses) {
                        onAnswer(id, "false")
                        return true
                    }
                    presses += question.selector
                }
                is Question.Record, is Question.At -> { delayed += id; return true }
                else -> error("unexpected question")
            }
            first.countDown()
            if (!wait) onAnswer(id, "true")
            return true
        }

        fun answer(id: Long) = onAnswer(id, null)
    }

    private val point = Clicker.Point(20, 45, 200, 150)
    private val selector = Clicker.Selector("关闭按钮()")
    private val mixed = listOf(point, selector, point)

    @Test fun oneBusyWindowCannotHoldUpTheOthers() {
        val stalled = Window(200, 150).apply { wait = true }
        val running = Window(800, 300).apply { misses = 1 }
        val stopped = CompletableFuture<String?>()
        val done = CompletableFuture<String?>()
        val slow = Clicker(stalled, mixed, 1, 0, { _, _ -> }, { stopped.complete(it) })
        slow.start()
        try {
            assertTrue(stalled.first.await(2, TimeUnit.SECONDS))
            Clicker(running, mixed, 1, 2, { _, _ -> }, { done.complete(it) }).start()
            assertNull(done.get(3, TimeUnit.SECONDS))
            val one = listOf("80,90", Selectors.resolve(selector.text), "80,90")
            assertEquals(one + one, running.presses)
            assertEquals(3, running.selectorAttempts)
        } finally {
            slow.stop()
        }
        assertEquals("已停止", stopped.get(2, TimeUnit.SECONDS))
        assertTrue(stalled.cancelled >= 2)
        assertEquals(listOf("20,45"), stalled.presses)
    }

    @Test fun cancellationWakesTheIntervalAndDoesNotLeavePendingClicks() {
        val window = Window(200, 150)
        val done = CompletableFuture<String?>()
        val run = Clicker(window, listOf(point), 10000, 0, { _, _ -> }, { done.complete(it) })
        run.start()
        assertTrue(window.first.await(2, TimeUnit.SECONDS))
        run.stop()
        assertEquals("已停止", done.get(2, TimeUnit.SECONDS))
        assertEquals(listOf("20,45"), window.presses)
    }

    @Test fun stopsOnMedalLoss() {
        val window = Window(200, 150).apply { spent = true }
        val done = CompletableFuture<String?>()
        Clicker(window, mixed, 1, 1, { _, _ -> }, { done.complete(it) }).start()
        assertTrue(done.get(2, TimeUnit.SECONDS).orEmpty().contains("勋章"))
        assertEquals(listOf("20,45"), window.presses)
    }

    @Test fun validatesTheEntireRunBeforeTheFirstClick() {
        val window = Window(200, 150)
        fun invalid(steps: List<Clicker.Target>, delay: Int = 1, rounds: Int = 1) {
            assertThrows(IllegalArgumentException::class.java) { Clicker.validate(steps, delay, rounds, window::selectorError) }
        }
        invalid(emptyList())
        invalid(mixed, 0)
        invalid(mixed, 10001)
        invalid(mixed, rounds = -1)
        invalid(mixed, rounds = 100001)
        invalid(listOf(Clicker.Point(5, 0, 5, 3)))
        invalid(listOf(Clicker.Selector(" ")))
        val done = CompletableFuture<String?>()
        Clicker(window, mixed + Clicker.Selector("#bad!"), 1, 3, { _, _ -> }, { done.complete(it) }).start()
        assertTrue(done.get(2, TimeUnit.SECONDS).orEmpty().contains("选择器"))
        assertTrue(window.presses.isEmpty())
    }

    @Test fun coordinateRecordingKeepsRepeatedPointsAndDoesNotInspectOrClick() {
        val window = Window(400, 300)
        val points = mutableListOf<Clicker.Point?>()
        val recorder = FlowRecorder(true, { it() }, pointsOnly = true) { points += it.point }
        repeat(2) { recorder.down(window, 30.5f, 48f)() }
        recorder.down(window, 400f, 20f)()
        recorder.down(window, 25f, 50f) // Dragged instead of tapped.
        recorder.finish {}
        recorder.down(window, 30f, 48f)()
        assertEquals(List(2) { Clicker.Point(30, 48, 400, 300) }, points)
        assertTrue(window.delayed.isEmpty() && window.presses.isEmpty())
    }

    @Test fun recordingUsesTheOriginalSizeAndTapOrderEvenWithoutSelectors() {
        val window = Window(200, 150)
        val points = mutableListOf<Clicker.Point?>()
        val recorder = FlowRecorder(true, { it() }) { points += it.point }
        recorder.down(window, 20f, 45f)()
        recorder.down(window, 2f, 3f)()
        window.width = 1000
        var finished = 0
        recorder.finish { finished++ }
        window.delayed.reversed().dropLast(1).forEach(window::answer)
        assertTrue(points.isEmpty())
        assertEquals(0, finished)
        window.answer(window.delayed.first())
        assertEquals(listOf(point, Clicker.Point(2, 3, 200, 150)), points)
        assertEquals(1, finished)
    }
}
