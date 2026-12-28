package com.redwar.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FlowTextTest {
    private val flow = "说明: 试试\n起点: 当前画面\n步骤:\n  - 点击: '#a'\n  - 重复: 3\n    步骤:\n      - 停顿: 1\n"

    /** What the player gets after somebody has sent them this text. */
    private fun receive(text: String) = FlowText.unpack(FlowText.clean(text)).let { (name, own) -> name to FlowYaml.write(FlowYaml.read(own)) }

    @Test fun theNameComesAlong() {
        assertEquals("每日 收菜" to flow, receive(FlowText.pack("每日 收菜", flow)))
        assertEquals("a", receive("#流程:a\n$flow").first)
        assertNull("Not every text tells it", receive(flow).first)
        val other = "# 流程很长，慢慢看\n$flow"
        assertEquals("Other comments stay", null to other, receive(other))
    }

    @Test fun everyFlowSurvivesTheTrip() {
        for ((name, file) in FlowLibrary.BUILT_IN_FILES) {
            val text = File("src/main/resources/flows/$file.yaml").readText().replace("\r\n", "\n")
            assertEquals(name to text, receive(FlowText.pack(name, text)))
        }
        // The game has some of these in its own texts
        val unusual = Flow(steps = mutableListOf(Step(Action.CLICK, mutableMapOf(Action.CLICK.word to "[text=\"a\u00A0b\u200Bc\u3000d\"]"))))
        val text = FlowYaml.write(unusual)
        assertEquals(text, receive(FlowText.pack("a", text)).second)
        assertEquals("[text=\"a\u00A0b\u200Bc\u3000d\"]", FlowYaml.read(text).steps.single().text())
    }

    @Test fun messengersMayChangeIt() {
        val message = FlowText.pack("收菜", flow)
        assertEquals("收菜" to flow, receive("\n\n" + message.replace("\n", "\r\n") + "\n \n"))
        assertEquals("收菜" to flow, receive("\uFEFF" + message.replace(" ", "\u00A0")))
        assertEquals("收菜" to flow, receive(message.replace("- ", "- \u200B")))
        assertEquals("Two of them are as wide as one of these", "收菜" to flow, receive(message.replace("  ", "\u3000")))
        assertEquals("收菜" to flow, receive("这是你要的流程：\n\n```yaml\n$message```\n\n复制后导入就行"))
        assertEquals("收菜" to flow, receive("```\n$message"))
    }

    @Test fun mistakesAreAboutTheLinesThatCanBeSeen() {
        val message = FlowText.pack("收菜", flow)
        fun errorOf(text: String) = assertThrows(text, FlowYaml.Error::class.java) { FlowText.read(FlowText.clean(text)) }
        assertEquals("The name counts as a line", 5, errorOf(message.replace("点击", "点一下")).line)
        errorOf("发给你了\n$message").let { assertTrue(it.message, it.line in 1..3 && "#" in it.reason) }
        assertEquals("收菜", FlowText.read(FlowText.clean(message)).first)
    }

    @Test fun otherTextsAreNoFlows() {
        assertTrue(FlowText.isLikely(FlowText.pack("a", flow)))
        for (text in listOf("", "今天的步骤: 先签到", "https://example.com/步骤", "说明: 只有这个")) assertFalse(text, FlowText.isLikely(text))
    }
}
