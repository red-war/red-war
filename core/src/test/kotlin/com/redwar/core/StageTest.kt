package com.redwar.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StageTest {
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
