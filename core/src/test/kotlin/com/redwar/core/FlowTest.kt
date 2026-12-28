package com.redwar.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the editor does with the steps of a flow. */
class FlowTest {
    private val flow = FlowYaml.read(
        """
            步骤:
              - 点击: '#a'
              - 重复: 3
                步骤:
                  - 点击: '#b'
                  - 如果:
                      有: '#c'
                    那么:
                      - 点击: '#d'
              - 点击: '#e'
        """.trimIndent(),
    )

    private fun click(name: String) = flow.allSteps.first { it.text() == "#$name" }
    private val loop get() = flow.allSteps.first { it.action == Action.REPEAT }
    private val inLoop get() = loop.blocks.getValue("步骤")
    private val check get() = flow.allSteps.first { it.action == Action.IF }

    /** The whole flow in a line. */
    private fun outline(steps: List<Step> = flow.steps): String = steps.joinToString(" ") { step ->
        val inner = step.blocks.values.filter { it.isNotEmpty() }.joinToString(" | ") { outline(it) }
        (step.text() ?: step.action.word).removePrefix("#") + if (step.blocks.isEmpty()) "" else "[$inner]"
    }

    @Test fun stepsMoveWithinAList() {
        assertEquals("a 3[b 如果[d]] e", outline())
        flow.move(click("a"), flow.steps, 2)
        assertEquals("3[b 如果[d]] a e", outline())
        flow.move(click("a"), flow.steps, 3)
        assertEquals("3[b 如果[d]] e a", outline())
        flow.move(click("a"), flow.steps, 0)
        assertEquals("a 3[b 如果[d]] e", outline())
    }

    @Test fun stepsMoveIntoOthersAndOutOfThem() {
        flow.move(click("a"), inLoop, 1)
        assertEquals("3[b a 如果[d]] e", outline())
        flow.move(click("e"), check.blocks.getValue("否则"), 0)
        assertEquals("3[b a 如果[d | e]]", outline())
        flow.move(check, flow.steps, 0)
        assertEquals("如果[d | e] 3[b a]", outline())
        flow.move(click("d"), flow.steps, 2)
        assertEquals("如果[e] 3[b a] d", outline())
    }

    @Test fun someMovesMakeNoSense() {
        val a = click("a")
        assertFalse("It's there already", flow.canMove(a, flow.steps, 0))
        assertFalse("It would only take its own place", flow.canMove(a, flow.steps, 1))
        assertTrue(flow.canMove(a, flow.steps, 2))
        assertFalse("It can't be within itself", flow.canMove(loop, inLoop, 0))
        assertFalse(flow.canMove(loop, check.blocks.getValue("那么"), 1))
        assertTrue(flow.canMove(check, flow.steps, 0))
        flow.move(loop, inLoop, 0)
        assertEquals("a 3[b 如果[d]] e", outline())
    }

    /** Two steps can say the same, so what's in them doesn't tell which one it is. */
    @Test fun copiesAreStepsOfTheirOwn() {
        val copy = FlowYaml.copyOf(loop)
        flow.steps.add(2, copy)
        assertEquals("a 3[b 如果[d]] 3[b 如果[d]] e", outline())
        assertNotSame(loop.blocks.getValue("步骤")[0], copy.blocks.getValue("步骤")[0])
        flow.remove(copy.blocks.getValue("步骤")[1])
        assertEquals("a 3[b 如果[d]] 3[b] e", outline())
        copy.values[Action.REPEAT.word] = "5"
        flow.move(copy, flow.steps, 0)
        assertEquals("5[b] a 3[b 如果[d]] e", outline())
        flow.remove(copy)
        assertEquals("a 3[b 如果[d]] e", outline())
    }

    @Test fun titlesFollowWhatAStepIsAbout() {
        fun titleOf(action: Action, vararg targets: String, old: String? = null): String? {
            val step = Step(action)
            old?.let { step.values[Step.TITLE] = it }
            targets.forEach(step::nameAfter)
            return step.text(Step.TITLE)
        }
        assertEquals("点“背包”", titleOf(Action.CLICK, "背包"))
        assertEquals("点“将领”", titleOf(Action.CLICK, "背包", "将领"))
        assertEquals("把“兵工厂”移到画面里", titleOf(Action.CENTER, "兵工厂"))
        assertEquals("打开将领", titleOf(Action.OPEN, "背包", "将领"))
        assertEquals("Without saying it twice", "领取每日奖励", titleOf(Action.TAKE, "领取", "领取每日奖励"))
        assertEquals("领取", titleOf(Action.TAKE, "每日奖励", "领取"))
        assertEquals("The player's own words stay", "先看看有没有", titleOf(Action.WAIT, "背包", old = "先看看有没有"))
        assertNull("A step that isn't about a single thing", titleOf(Action.PAUSE, "背包"))
        // After the action has been changed, the title is still from the last one
        assertEquals("等“背包”出现", titleOf(Action.WAIT, "背包", old = "点“背包”"))
        assertEquals("背包", Step(Action.CLICK, mutableMapOf(Step.TITLE to "点“背包”")).target)
        assertNull(Step(Action.CLICK, mutableMapOf(Step.TITLE to "先看看有没有")).target)
        assertNull(Step(Action.CLICK).target)
    }

    @Test fun conditionsCanBeIncomplete() {
        val found = Condition(Condition.Type.FOUND, "#a")
        assertTrue(found.isComplete)
        assertFalse(Condition(Condition.Type.FOUND).isComplete)
        assertTrue(Condition(Condition.Type.TRIAL).isComplete)
        assertFalse("There's nothing in it", Condition(Condition.Type.ALL).isComplete)
        assertTrue(Condition(Condition.Type.ALL, parts = listOf(found)).isComplete)
        assertFalse(Condition(Condition.Type.ANY, parts = listOf(found, Condition(Condition.Type.SAID))).isComplete)
        assertFalse(Condition(Condition.Type.NOT).isComplete)
        assertTrue(Condition(Condition.Type.NOT, parts = listOf(found)).isComplete)
    }
}
