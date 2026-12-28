package com.redwar.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectorsTest {
    @Test fun listsWithScrollBarsCanBeAnywhereOnTheWay() {
        val bar = ":has(> .ScrollSet_CLIP)"
        assertEquals(listOf("*$bar:has(.Row[a=\"x y\"])"), Selectors.scrollLists(".Row[a=\"x y\"]:first"))
        val expected = listOf(
            "#list .Row:has(> #t) *$bar:has(#b)", "#list .Row:has(> #t)$bar:has(#b)", "#list *$bar:has(.Row:has(> #t) > #b)",
            "#list$bar:has(.Row:has(> #t) > #b)", "*$bar:has(#list .Row:has(> #t) > #b)",
        )
        assertEquals("What's selected can be a part of a row", expected, Selectors.scrollLists("#list .Row:has(> #t) > #b:last"))
        assertEquals(2, Selectors.scrollLists(".A, .B").size)
        val first = listOf(".Row:first *$bar:has(#b)", ".Row$bar:has(#b):first", "*$bar:has(.Row:first > #b)")
        assertEquals("What chooses one of several has to be the last", first, Selectors.scrollLists(".Row:first > #b"))
    }

    @Test fun windowsCanBeTheBeginningOfTheWay() {
        fun check(selector: String, vararg expected: String) = assertEquals(expected.toList(), Selectors.windows(selector, listOf("#w")))
        check("#btn:clickable:first", "#w > *:has(#btn:clickable:first)", "#w > #btn:clickable:first")
        // That's what a button looks like as long as there's something left at its counter
        check("*:has(#n[text=\"1 次\"]) #list #btn:first", "#w > *:has(*:has(#n[text=\"1 次\"]) #list #btn:first)", "#w > *:has(#n[text=\"1 次\"]):has(#list #btn:first)")
        check("*:not(:has(> #wait)) > #list", "#w > *:has(*:not(:has(> #wait)) > #list)", "#w > *:not(:has(> #wait)):has(> #list)")
        check(".Window:last > #a", "#w > *:has(.Window:last > #a)", "#w > .Window:has(> #a):last")
        check("#w > .Window #a", "#w > *:has(> .Window #a)", "#w > .Window:has(#a)")
        check("#w #a", "#w > *:has(#a)", "#w > #a")
        check("#a ~ #b", "#w > *:has(#a ~ #b)")
        assertEquals(8, Selectors.windows("#a, #b > #c", listOf("#w", "#m")).size)
    }

    @Test fun unreadableNamesCanBeUsedForTheMoment() {
        for ((name, expected) in listOf("plunderPane" to "#plunderPane", "_-7qc" to "#_*7qc", "instance12" to "#instance12", "\$a_1" to "#\$a_1", "a b.c" to "#a*b*c")) {
            assertEquals(expected, Selectors.named(name))
        }
    }

    @Test fun scrollBarsShowThatAListIsComplete() {
        for (bar in listOf("#list > .ScrollSet_CLIP", "*:not(:has(> #wait)) > #list>.ScrollSet_CLIP:clickable", "#list:has(> .ScrollSet_CLIP)")) {
            assertTrue(bar, Selectors.isScrollBar(bar))
        }
        for (other in listOf("#list", "#list:has(> .ScrollSet_CLIP) .Row", ".ScrollSet_CLIP, #list")) assertFalse(other, Selectors.isScrollBar(other))
    }

    @Test fun whatIsOutOfViewCanBeFoundToo() {
        fun check(selector: String, expected: String) = assertEquals(expected, Selectors.anywhere(selector))
        check("[picture=*/icon/zhanluebaoxiang1.png]:direct", "[picture=*/icon/zhanluebaoxiang1.png]")
        check("#list > .Item:clickable:has(#a:direct)", "#list > .Item:has(#a:direct)")
        check("#a:not(:clickable):direct:gray, [text=\":direct\"]", "#a:not(:clickable):gray, [text=\":direct\"]")
        check("#list > :direct:clickable, :clickable", "#list > *, *")
        check("#a:directly", "#a:directly")
    }

    @Test fun buttonsThatTurnPages() {
        val pairs = listOf(
            "btnL" to "btnR", "left_trBtn" to "right_trBtn", "previousPage_btn" to "nextPage_btn", "previousPageBtn" to "nextPageBtn",
            "lastBtn" to "nextBtn", "leftBtn" to "rightBtn", "left_btn" to "right_btn", "prevBtn" to "nextBtn", "btn_pagePrev" to "btn_pageNext",
            "btn_pageUp" to "btn_pageDown", "btn_pageLeft" to "btn_pageRight", "btnPrev_Page" to "btnNext_Page", "btn_tabPrev" to "btn_tabNext",
            "bPrevious" to "bNext",
        )
        for ((names, isNext) in listOf(pairs.map { it.first } to false, pairs.map { it.second } to true)) {
            val prefixes = Selectors.alternatives(Selectors.pageButtons(isNext)).map { it.substringBefore("*").drop(1) }
            for (name in names) {
                assertTrue(name, Selectors.turnsPage(name, "", isNext) && prefixes.any(name::startsWith))
                assertFalse("It's in the other direction", Selectors.turnsPage(name, "", !isNext))
            }
        }
        val others = listOf(
            "nextRoundBtn", "previewBtn", "up_btn", "btnUp", "upBtn", "down_btn", "btnLevelUp", "btnLogin", "leftCount_tf", "rewardPreviewBtn", "mcR",
            "lastTime_txt", "nextLvMC", "btnRefresh", "bRecharge",
        )
        for (name in others) assertFalse(name, Selectors.turnsPage(name, "", true) || Selectors.turnsPage(name, "", false))
        assertFalse("That's an answer to a question", Selectors.turnsPage("right_btn", "购买", true))
        assertTrue(Selectors.turnsPage("right_btn", ">", true) && Selectors.turnsPage("right_btn", "下一页", true))
    }

    @Test fun itemsInTheBagHaveNumbers() {
        assertEquals(".Grid[configData.id=110018]:has(#num_tf):first", Selectors.resolve("背包物品(110018)"))
        assertEquals("Any of them will do then", ".Grid[configData.id=110018]:has(#num_tf):last", Selectors.resolve("背包物品(110018):last"))
        for (name in listOf("战略自选宝箱", "以前的名字", "月卡(新)", "6级强化石 x2")) {
            assertEquals("Only the number counts", ".Grid[configData.id=110018]:has(#num_tf):first", Selectors.resolve(Selectors.bagItem("110018", name)))
        }
        for (wrong in listOf("", "战略自选宝箱")) assertThrows(wrong, IllegalArgumentException::class.java) { Selectors.resolve("背包物品($wrong)") }
    }

    @Test fun shortcuts() {
        val npc = ".WMListViewItem_CLIP[level=34] > #attackBtn:not(:gray, [_enabled=false])"
        assertEquals(npc, Selectors.resolve("NPC攻击按钮(34)"))
        assertEquals("$npc:top", Selectors.resolve(" NPC攻击按钮( 34 ):top"))
        assertEquals("$npc:nth(2)", Selectors.resolve("NPC攻击按钮(34):nth(2)"))
        assertEquals("NPC攻击按钮(34)", Selectors.describe(".WMListViewItem_CLIP[level=34] > #attackBtn"))
        // It's never for the button of a player
        val player = ".ListViewItem_CLIP[level=34] > #attackBtn"
        assertEquals(player, Selectors.describe(player))
        assertEquals(player, Selectors.resolve(player))
        assertEquals(".Button:has(> [text=\"领取(1)\"])", Selectors.resolve("建筑菜单(领取(1))"))
        assertEquals("[picture=frame_button_close]:direct:first", Selectors.resolve("关闭按钮():first"))
        for (wrong in listOf("NPC攻击按钮(0)", "NPC攻击按钮(abc)", "NPC攻击按钮()", "建筑菜单()", "关闭按钮(1)", "没有的(1)")) {
            assertThrows(wrong, IllegalArgumentException::class.java) { Selectors.resolve(wrong) }
        }
    }

    @Test fun alternatives() {
        assertEquals(listOf("#a", "#b:has(#c, #d)", "[text=\"x, (y\"] > .E"), Selectors.alternatives("#a, #b:has(#c, #d),[text=\"x, (y\"] > .E"))
    }

    @Test fun buttonsWithTheirCounters() {
        fun check(counter: String, button: String, expected: String) = assertEquals(expected, Selectors.whileText(counter, "免费 \"1\"/3", button))
        val text = "[text=\"免费 \\\"1\\\"/3\"]"
        check("#p > #lite0 > #count", "#p > #lite0 > #btn", "#p > #lite0:has(> #count$text) > #btn")
        check("#p #count", "#p  #skill_0   #btn:not(:gray)", "#p:has(#count$text) #skill_0 #btn:not(:gray)")
        check("#p>#count", "#p > #btn", "#p:has(> #count$text) > #btn")
        check("#count", "#btn", "*:has(#count$text) #btn")
        check("#p:first > #count", "#p:first > #btn", "*:has(#p:first > #count$text) #p:first > #btn")
        check("#p:has(> #a[n>=2]) > #count", "#p:has(> #a[n>=2]) > #x, #q", "#p:has(> #a[n>=2]):has(> #count$text) > #x, *:has(#p:has(> #a[n>=2]) > #count$text) #q")
        // The spaces in a text belong to it
        check("[a=\"x  y\"] > #count", "[a=\"x  y\"] > #btn", "[a=\"x  y\"]:has(> #count$text) > #btn")
    }
}
