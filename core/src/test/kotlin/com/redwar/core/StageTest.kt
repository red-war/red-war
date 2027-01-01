package com.redwar.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StageTest {
    /** A window with a button and how often that can still be used, and what's in front of it. It only knows what a stage asks about that. */
    private class Scene(private val rest: Int, private val buttons: List<String> = listOf("button")) : Game() {
        override val width = 900
        override val height = 600
        override val hasMouse = true

        /** From the back to the front. What's only there as a picture can't be closed. */
        val windows = mutableListOf<String>()
        val pictures = mutableListOf<String>()
        var isBlocked = false
        var busyUntil = 0L
        var sendsListsOnly = false
        var descriptions = 0
        var lastKeys = ""

        /** Whether the game was busy each time there was an attempt to close something. */
        val attempts = mutableListOf<Boolean>()
        private val isBusy get() = uptime() < busyUntil

        override fun onMouse(action: MouseAction, x: Float, y: Float) = Unit
        override fun cancelClicks(through: Long) = Unit
        override fun selectorError(selector: String): String? = null

        override fun send(id: Long, question: Question): Boolean {
            onAnswer(id, when (question) {
                is Question.Find -> when {
                    question.selector == "#?" -> JSONObject.quote("?")
                    !sendsListsOnly && question.keys == "?" -> named(question.selector).isNotEmpty().toString()
                    else -> JSONArray(named(question.selector).map(::describe)).toString().also {
                        descriptions++
                        lastKeys = question.keys
                    }
                }
                is Question.Click -> close()?.let { "${describe(it)}" } ?: "null"
                else -> "null"
            })
            return true
        }

        private fun close(): String? {
            attempts += isBusy
            return if (isBusy) null else windows.removeLastOrNull()
        }

        private fun named(selector: String) = when {
            selector == "#rest" -> listOf("rest")
            selector == "#button" -> buttons
            selector == "#button:clickable" -> if (windows.isEmpty() && pictures.isEmpty() && !isBlocked && !isBusy) buttons else emptyList()
            selector == ".PLEASEWAITMC" -> if (isBusy) listOf("busy") else emptyList()
            // The window that the button is in, everything in the layers, and everything in there that looks like a window
            "*:has(#button)" in selector -> listOf("arena")
            selector.startsWith("#global_layerWindows > *,") -> listOf("arena") + windows + pictures
            selector.endsWith(", .popup_error") -> listOf("arena") + windows
            else -> windows.filter { selector == "#$it" }
        }

        private fun describe(name: String) = JSONObject().put("name", name).put("class", JSONArray(listOf("_-6dV", "${name}_CLIP", "MovieClip")))
            .put("label", if (name == "rest") "今日剩余挑战机会：${rest}次," else if (name == "advice") "提高\n战斗力" else "")
            .put("rect", JSONArray(if (name == "button") listOf(800, 100, 40, 20) else listOf(0, 0, 900, 600)))

        /** How that goes, and what the player gets to know. In a preview, nothing else happens with the button. */
        fun take(): Pair<String?, List<String>> {
            val notes = mutableListOf<String>()
            val problem = Stage(this, isTrial = true, notes::add).takeFree("进攻", "#rest", listOf("#button:clickable"), Regex("""机会\D*(\d+)次"""), 1, 0.0, null)
            return problem to notes
        }
    }

    @Test fun checkingForSomethingDoesNotDescribeIt() {
        val scene = Scene(3, listOf("a", "b"))
        val stage = Stage(scene, isTrial = true) {}
        for (old in listOf(false, true)) {
            scene.sendsListsOnly = old
            assertTrue(stage.has("#button"))
            assertFalse(stage.has("#absent"))
            val problem = org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { stage.has("#?") }
            assertEquals("选择器“#?”从“?”开始看不懂", problem.message)
            assertEquals(if (old) 2 else 0, scene.descriptions)
        }
        scene.sendsListsOnly = false
        assertEquals(listOf("a", "b"), stage.find("#button").map { it.name })
        assertEquals("!point", scene.lastKeys)
        stage.find("#button", "id", "data.name")
        assertEquals("!point,id,data.name", scene.lastKeys)
        scene.find("#button", "id").get()
        assertEquals("id", scene.lastKeys)
    }

    /** It has happened that the last chance was said to be gone because something was in front of the button. */
    @Test fun onlyTheGameSaysThatNothingIsLeft() {
        assertEquals(Stage.NOTHING to emptyList<String>(), Scene(0).apply { pictures += "map" }.take())
        assertEquals("There's nobody to attack", Stage.NOTHING to emptyList<String>(), Scene(3, buttons = emptyList()).take())
        assertEquals("还有 3 次，但是被挡住了：map_CLIP", Scene(3).apply { pictures += "map" }.take().first)
        assertEquals("还有 3 次，但是点不到", Scene(3).apply { isBlocked = true }.take().first)
    }

    /** As long as the game waits for its server, no click gets to anything. That's not the fault of a window, and there's time to close that afterwards. */
    @Test fun windowsGetClosedOnceTheGameIsNotBusy() {
        val scene = Scene(3).apply {
            windows += "advice"
            busyUntil = uptime() + 3_600
        }
        assertEquals(null to listOf("进攻：还能免费 3 次"), scene.take())
        assertEquals(listOf(false), scene.attempts)
    }

    /** It has happened that the game had put a 1 into the empty field before another one was typed, which has bought 11 of them. */
    @Test fun numbersNeverBecomeMore() {
        for ((text, result) in listOf("1" to "1", "20" to "5", "1000" to "1,000", "巴黎" to "巴", "" to "1")) assertTrue(text, Stage.isAsTyped(text, result))
        for ((text, result) in listOf("1" to "11", "20" to "120", "3" to "", "3" to "x")) assertFalse(text, Stage.isAsTyped(text, result))
    }

    /** These are what the game says. Only the others may be answered with the button that they have. */
    @Test fun messagesThatNeedTheirPlayer() {
        for (question in listOf(
            "行动力不足，是否消耗勋章或行动力恢复卡", "刷新将领需要消耗10【勋章】。您确定要刷新吗？", "需要魔多军团支援兵*1,是否兑换", "基地等级不够，无法购买",
            "购买成功，是否继续购买",
        )) assertTrue(question, Stage.isQuestion(question))
        for (other in listOf(
            "成功购买魔多军团支援兵*1，道具已放入背包 ！", "兑换成功！", "恭喜您成功兑换紫色参谋，请您在您的背包中查看。", "功勋不足", "奖励已领取,共计石油*5个,",
        )) assertFalse(other, Stage.isQuestion(other))
    }
}
