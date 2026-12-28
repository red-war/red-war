package com.redwar.core

import com.redwar.core.FlowLibrary.Companion.BUILT_IN
import com.redwar.core.FlowLibrary.Companion.DEFAULT
import com.redwar.core.FlowLibrary.Companion.OTHERS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FlowLibraryTest {
    @get:Rule val folder = TemporaryFolder()

    /** The ones that come with the app. */
    private val builtIn = FlowLibrary.BUILT_IN_FILES.mapValues { (_, file) -> FlowText.decode(File("src/main/resources/flows/$file.yaml").inputStream()) }
    private val library by lazy { FlowLibrary(folder.root, builtIn) }
    private val click = "起点: 当前画面\n步骤:\n  - 点击: '#a'\n"

    @Test fun builtInFlowsAreReady() {
        assertEquals(25, builtIn.size)
        assertEquals("Every file is in use", File("src/main/resources/flows").list()!!.toSet(), FlowLibrary.BUILT_IN_FILES.values.map { "$it.yaml" }.toSet())
        for ((name, text) in builtIn) {
            val flow = FlowYaml.read(text)
            assertEquals("$name isn't written the way the app does it", text, FlowYaml.write(flow))
            assertTrue(name, flow.isForBase && flow.about.isNotEmpty())
            // These numbers change along with the drawings, and nobody can tell what they are about
            assertTrue("$name goes by the number of a picture", flow.allSteps.none { step -> step.texts.any { "[frame" in it } })
            FlowProgram.compile("$BUILT_IN/$name", library::load) { null }
            for ((path, param) in flow.paths) {
                if (param.cost.isNotEmpty() && "$name/$path" !in NEEDED) assertEquals("$name/$path costs something", Param.OFF, param.default)
            }
            // What's got must never be mistaken for the way there
            for (step in flow.allSteps.filter { it.action in listOf(Action.CLICK, Action.OPEN, Action.SHOW) }) {
                assertTrue("$name: ${step.title}", COSTLY.none { isTarget(it, step.text()!!) })
            }
        }
    }

    @Test fun buttonsThatCanCostMedalsAreCounted() {
        val steps = builtIn.values.flatMap { FlowYaml.read(it).allSteps }
        for (button in COUNTED) {
            val uses = steps.filter { step -> step.action == Action.TAKE && step.selectors().any { button in it } }
            assertTrue(button, uses.isNotEmpty() && uses.all { it.text("剩余次数") != null })
        }
        val clicks = steps.filter { it.action in listOf(Action.CLICK, Action.OPEN, Action.SHOW, Action.TAKE) }.flatMap { it.selectors() }
        for (button in FORBIDDEN) {
            val uses = clicks.filter { isTarget(button, it) }
            assertTrue(button, uses.all { selector -> HARMLESS_IF.any { (name, proofs) -> name == button && proofs.all { it in selector } } })
        }
    }

    /** Whether it's what a click gets to, and not only a part of what makes sure that it's the right thing. */
    private fun isTarget(button: String, selector: String): Boolean {
        var rest = selector
        while (true) rest = rest.replace(Regex("""\([^()]*\)"""), "").also { if (it == rest) return Regex(Regex.escape(button) + "(?!\\w)").containsMatchIn(rest) }
    }

    @Test fun changesOfBuiltInFlowsAreCopies() {
        val path = "$BUILT_IN/每日签到"
        val original = library.read(path)!!
        assertFalse(library.isChanged(path))
        library.save(path, click)
        assertTrue(library.isChanged(path))
        assertEquals(click, library.read(path))
        assertEquals("The preset uses the copy", "点击", FlowProgram.compile(path, library::load) { null }.flow.steps.single().action.word)
        library.restore(path)
        assertFalse(library.isChanged(path))
        assertEquals(original, library.read(path))
        library.save(path, click)
        library.save(path, original)
        assertFalse("Changing it back is the same", library.isChanged(path))
        assertThrows(IllegalArgumentException::class.java) { library.move(path, "$OTHERS/x") }
        assertThrows(FlowYaml.Error::class.java) { library.save(path, "步骤:\n  - 点击") }
        assertEquals(original, library.read(path))
    }

    @Test fun groups() {
        assertEquals(listOf(BUILT_IN, OTHERS), library.groups)
        library.addGroup("我的")
        assertEquals(listOf(BUILT_IN, OTHERS, "我的"), library.groups)
        for (name in listOf("我的", BUILT_IN, "a/b", "", " a", "..")) {
            assertThrows(name, IllegalArgumentException::class.java) { library.addGroup(name) }
        }
        library.save("我的/a", click)
        library.save("$OTHERS/a", click)
        library.save("$OTHERS/b", "步骤:\n  - 调用: 我的/a\n")
        library.savePreset("早上", Preset(mutableListOf(Preset.Item("我的/a", args = mutableMapOf("x" to "1")))))
        library.renameGroup("我的", "常用")
        assertEquals("常用/a", library.loadPreset("早上").items.single().flow)
        assertEquals("常用/a", library.load("$OTHERS/b")!!.steps.single().text())
        library.deleteGroup("常用")
        assertEquals(listOf(BUILT_IN, OTHERS), library.groups)
        assertEquals("Flows aren't lost along with their group", listOf("a", "a 2", "b"), library.namesIn(OTHERS))
        assertEquals("$OTHERS/a 2", library.loadPreset("早上").items.single().flow)
        assertEquals(listOf("$OTHERS/b"), library.callersOf("$OTHERS/a 2"))
        for (name in listOf(BUILT_IN, OTHERS)) {
            assertThrows(IllegalArgumentException::class.java) { library.deleteGroup(name) }
            assertThrows(IllegalArgumentException::class.java) { library.renameGroup(name, "x") }
        }
    }

    @Test fun movingAndDeleting() {
        library.save("$OTHERS/a", click)
        library.save("$OTHERS/b", click)
        library.savePreset("p", Preset(mutableListOf(Preset.Item("$OTHERS/a"), Preset.Item("$OTHERS/b"))))
        assertThrows(IllegalArgumentException::class.java) { library.move("$OTHERS/a", "$OTHERS/b") }
        assertThrows(IllegalArgumentException::class.java) { library.move("$OTHERS/a", "$BUILT_IN/新的") }
        library.move("$OTHERS/a", "$OTHERS/c")
        assertEquals(listOf("$OTHERS/c", "$OTHERS/b"), library.loadPreset("p").items.map { it.flow })
        library.delete("$OTHERS/c")
        assertEquals(listOf("$OTHERS/b"), library.loadPreset("p").items.map { it.flow })
        assertFalse("$OTHERS/c" in library)
        assertEquals("$OTHERS/b 2", library.freePath(OTHERS, "b"))
        assertEquals("$OTHERS/新流程", library.freePath(OTHERS, " /:"))
    }

    @Test fun whatBattlesEarnIsClaimedAfterThem() {
        val order = builtIn.keys.toList()
        for ((battle, reward) in listOf("公会战役" to "公会领奖", "国家战争" to "国家宝箱")) assertTrue(reward, order.indexOf(battle) in 0 until order.indexOf(reward))
    }

    /** That's what the player's own program for computers does by default. It has two entries for the arena. */
    @Test fun theDefaultPresetIsTheFirstOneOfMultiWar() {
        val expected = "争霸战 剿灭将领 军备合成 国家战争 征战 英雄中心 战争学院 国家宝箱 将领抽奖 参谋抽奖 火炮抽奖 配件抽奖 军备抽奖 每日签到 矿区争夺 月卡领取 " +
            "其它活动 每日任务 周任务 公会领奖 公会建筑"
        val items = library.loadPreset(DEFAULT).items
        assertEquals(expected.split(" "), items.filter { it.isOn }.map { FlowLibrary.nameOf(it.flow) })
        assertEquals(FlowLibrary.EXTRAS, items.filter { !it.isOn }.map { FlowLibrary.nameOf(it.flow) }.toSet())
        assertEquals("The others are all there", builtIn.keys - FlowLibrary.NOT_HARVESTED, items.map { FlowLibrary.nameOf(it.flow) }.toSet())
        for (item in items) {
            val flow = library.load(item.flow)!!
            val choices = Choices(flow, item.args)
            for ((path, value) in item.args) {
                val param = flow.paths.getValue(path)
                assertEquals("${item.flow}/$path", value, param.accept(value))
                assertTrue("${item.flow}/$path is the default anyway", value != param.default && choices.isActive(path))
            }
        }
        val arena = items.single { it.flow == "$BUILT_IN/争霸战" }.let { Choices(library.load(it.flow)!!, it.args) }
        assertEquals(listOf("PVP0", "WPVP"), arena.optionsOf("争霸战").values.toList())
        val academy = items.single { it.flow == "$BUILT_IN/战争学院" }.let { Choices(library.load(it.flow)!!, it.args) }
        assertEquals(listOf("天启", "履带"), listOf("坦克改装.坦克", "坦克干扰.项目").map { academy[it] })
    }

    @Test fun anExistingDefaultCollectsResourcesBeforeClaimingDailyRewards() {
        val oldOrder = listOf("每日任务", "周任务", "公会领奖", "公会建筑", "收取资源", "VIP礼包")
        val saved = library.usualDefault()
        saved.items.forEach { it.isOn = FlowLibrary.nameOf(it.flow) in oldOrder }
        saved.items.sortBy { oldOrder.indexOf(FlowLibrary.nameOf(it.flow)) }
        saved.items.single { it.flow == "$BUILT_IN/VIP礼包" }.args["每日礼包"] = Param.OFF
        library.savePreset(DEFAULT, saved)

        val reopened = FlowLibrary(folder.root, builtIn).loadPreset(DEFAULT)
        val enabled = reopened.items.filter { it.isOn }
        assertEquals(listOf("收取资源", "VIP礼包", "每日任务", "周任务", "公会领奖", "公会建筑"), enabled.map { FlowLibrary.nameOf(it.flow) })
        assertEquals(Param.OFF, enabled.single { it.flow == "$BUILT_IN/VIP礼包" }.args["每日礼包"])
        assertEquals(library.usualDefault().items.map { it.flow }, reopened.items.map { it.flow })
        val tasks = reopened.tasks { FlowProgram.compile(it, library::load) { null } }
        assertEquals(enabled.map { it.flow }, tasks.map { it.program.name })
        assertTrue(tasks.all { it.waitAfterMillis == 500L })
        enabled.single { it.flow == "$BUILT_IN/VIP礼包" }.args.clear()
        assertEquals(Param.OFF, tasks.single { it.program.name == "$BUILT_IN/VIP礼包" }.args["每日礼包"])
    }

    @Test fun customPresetsKeepThePlayersOrderAndTiming() {
        val paths = listOf("每日任务", "收取资源", "每日任务").map { "$BUILT_IN/$it" }
        library.addPreset("自己的", Preset(paths.mapTo(mutableListOf()) { Preset.Item(it) }))
        val tasks = library.loadPreset("自己的").tasks { FlowProgram.compile(it, library::load) { null } }
        assertEquals(paths, tasks.map { it.program.name })
        assertTrue(tasks.all { it.waitAfterMillis == 0L })
    }

    /** Version 2.4 still had it in the default preset. */
    @Test fun fundingIsOnlyDoneOnItsOwn() {
        val funding = "$BUILT_IN/拨款成就建筑"
        assertTrue("It still comes with the app", funding in library.paths)
        library.savePreset(DEFAULT, Preset(mutableListOf(Preset.Item(funding), Preset.Item("$BUILT_IN/VIP礼包"))))
        val items = library.loadPreset(DEFAULT).items
        assertTrue(items.none { it.flow == funding } && library.usualDefault().items.none { it.flow == funding })
        assertTrue("What was chosen for the others isn't lost", items.single { it.flow == "$BUILT_IN/VIP礼包" }.isOn)
        library.addPreset("自己的", Preset(mutableListOf(Preset.Item(funding))))
        assertEquals("The player can still have it in a preset of their own", listOf(funding), library.loadPreset("自己的").items.map { it.flow })
    }

    @Test fun theOldDefaultPresetIsKept() {
        val presets = File(folder.root, "presets").apply { mkdirs() }
        val old = Preset(mutableListOf(Preset.Item("$BUILT_IN/收取资源"), Preset.Item("$BUILT_IN/国家战争", isOn = false)))
        File(presets, "默认预设.yaml").writeText(FlowYaml.write(old))
        assertEquals(listOf(DEFAULT, FlowLibrary.OLD_DEFAULT), library.presets)
        assertEquals(listOf(true, false), library.loadPreset(FlowLibrary.OLD_DEFAULT).items.map { it.isOn })
        assertTrue("The new one isn't touched by that", library.loadPreset(DEFAULT).items.single { it.flow == "$BUILT_IN/国家战争" }.isOn)
        library.savePreset(DEFAULT, library.loadPreset(DEFAULT).apply { items[0].isOn = false })
        val again = FlowLibrary(folder.root, builtIn)
        assertEquals("That's only done once", listOf(DEFAULT, FlowLibrary.OLD_DEFAULT), again.presets)
        assertFalse(again.loadPreset(DEFAULT).items[0].isOn)
        assertTrue(again.usualDefault().items[0].isOn)
    }

    @Test fun presets() {
        assertEquals(listOf(DEFAULT), library.presets)
        val preset = library.loadPreset(DEFAULT)
        val all = "争霸战 剿灭将领 军备合成 公会战役 国家战争 征战 英雄中心 战争学院 国家宝箱 将领抽奖 参谋抽奖 火炮抽奖 配件抽奖 军备抽奖 " +
            "每日签到 矿区争夺 月卡领取 其它活动 收取资源 VIP礼包 每日任务 周任务 公会领奖 公会建筑"
        val harvested = all.split(' ').map { "$BUILT_IN/$it" }
        assertEquals(harvested, preset.items.map { it.flow })
        preset.items[1].isOn = false
        preset.items[4].args["用恢复卡"] = "开"
        preset.items.removeAt(0)
        library.savePreset(DEFAULT, preset)
        val copy = library.loadPreset(DEFAULT)
        assertEquals("It always has all of them", harvested, copy.items.map { it.flow })
        assertEquals(listOf(true, false, true), copy.items.take(3).map { it.isOn })
        assertEquals("开", copy.items[4].args["用恢复卡"])
        assertThrows(IllegalArgumentException::class.java) { library.deletePreset(DEFAULT) }
        assertThrows(IllegalArgumentException::class.java) { library.renamePreset(DEFAULT, "x") }

        library.addPreset("早上", copy)
        assertThrows(IllegalArgumentException::class.java) { library.addPreset("早上", copy) }
        library.renamePreset("早上", "晚上")
        assertEquals(listOf(DEFAULT, "晚上"), library.presets)
        assertEquals(24, library.loadPreset("晚上").items.size)
        library.deletePreset("晚上")
        assertEquals(listOf(DEFAULT), library.presets)
    }

    @Test fun flowsOfTheFirstTestVersionAreKept() {
        val old = """
            // 说明
            点击 3500 [_id=task]
            选项 要 签到
              如果 NPC攻击按钮 34:top
                日常 英雄中心 免费抽奖
              否则
                日常 战争学院 坦克改装 改装坦克=猛犸
              结束
            结束
            当 3 #a
              停顿 500
            结束
            调用 别的
            停止
        """.trimIndent()
        File(folder.root, "flows").mkdirs()
        File(folder.root, "flows/新流程.rflow").writeText(old)
        File(folder.root, "flows/$BUILT_IN").mkdirs()
        File(folder.root, "flows/$BUILT_IN/以前的.yaml").writeText(click)
        assertEquals(listOf("新流程", "以前的").toSet(), library.namesIn(OTHERS).toSet())
        assertEquals(click, library.read("$OTHERS/以前的"))
        val expected = """
            起点: 当前画面
            参数:
              要_签到: 关
            步骤:
              # 说明
              - 点击: '[_id=task]'
                超时: 3.5
              - 如果: ${'$'}要_签到
                那么:
                  - 如果:
                      有: 'NPC攻击按钮(34):top'
                    那么:
                      - 调用: 内置流程/英雄中心
                        参数:
                          免费抽奖: 开
                          英雄训练: 关
                    否则:
                      - 调用: 内置流程/战争学院
                        参数:
                          战略技能训练: 关
                          占领空演习场: 关
                          坦克改装: 开
                          坦克干扰: 关
                          坦克改装.坦克: 猛犸
              - 当:
                  有: '#a'
                最多: 3
                步骤:
                  - 停顿: 0.5
              - 调用: 未分类流程/别的
              - 停止
        """.trimIndent() + "\n"
        assertEquals(expected, library.read("$OTHERS/新流程"))
        library.save("$OTHERS/别的", click)
        FlowProgram.compile("$OTHERS/新流程", library::load) { null }
    }

    @Test fun whatIsNeededInAnyCaseIsKnownBefore() {
        for (path in NEEDED) {
            val (name, param) = path.split("/")
            assertEquals(path, Param.ON, FlowYaml.read(builtIn.getValue(name)).paths.getValue(param).default)
        }
    }

    private companion object {
        /**
         * Without this, there would usually be nobody to fight. The player's own program for the computer has always done the same. Funding
         * a building is all about using up resources and the cards for them.
         */
        val NEEDED = listOf("国家战争/召唤支援兵", "国家战争/召唤支援兵.用功勋兑换", "拨款成就建筑/用资源卡")

        /** These do something else once nothing is free any more. */
        val COUNTED = listOf(
            "#explore_trBtn", "#btn_buy_", "#btn_send", "#wine_trBtn", "#search_btn", "#btn_manufacture1", "#searchNormal_trBtn", "#takeBtn1",
            "#btnAttack", "#btn_fight_", "#plunderBtn:",
        )
        val COSTLY = COUNTED + listOf(
            "#train_trBtn", "#refit_btn", "#interfere_Btn", "#getPGBtn", "#attack_trBtn", "#open_trBtn", "#btn_exchange", "#join_trBtn", "#attack1_trBtn",
            "#btn_combine", "#btn_compound", "#confirm_trBtn", "#buy_trBtn", "#ok_trBtn", "#btn_get", "#btn_item_0", "#bVip", "#addCredit",
        )

        /** These always cost something. */
        val FORBIDDEN = listOf(
            "#explore_trBtn2", "#collectHalf_trBtn", "#collect10Times_trBtn", "#btn_buy_adv_ten", "#btn_halfFare", "#btn_gatherTen", "#search1", "#search2",
            "#btn_manufacture2", "#btn_manufacture3", "#searchHigh_trBtn", "#open10_trBtn", "#btnBuy", "#btnUpgrade", "#btnActivate", "#accelerate_btn",
            "#btn_itemAcc", "#reset_Btn", "#b_buy", "#buyBtn", "#btn_signIn1", "#btn_signIn2", "#btnGiftList", "#constraintBtn", "#mcInstant", "#bVip", "#ok_trBtn",
            "#selectBtn0", "#speedUpBtn", "#moraleBtn", "#attack2_trBtn", "#change_btn", "#btnAdd_trBtn", "#btn_buyFightTimes", "#btn_letterShop", "#btn_medal",
            "#btn_integral", "#privilege_trBtn", "#itemFresh_trBtn", "#yiJian_btn", "#oneClickBattle_trBtn", "#healAll_trBtn", "#btn_recharge", "#btn_item_1",
            "#btn_item_2", "#btn_item_3", "#btn_item_4", "#btn_item_5", "#btn_item_6", "#buy_trBtn", "#btn_combine:gray",
            "#onePass_trBtn", "#btn_oneKey", "#normalSearch_trBtn", "#highlSearch_trBtn", "#bAddMobility", "#bHonor", "#bAssault",
        )

        /** Some of these are for several things. All of this has to be in the selector then. */
        val HARMLESS_IF = listOf(
            "#bVip" to listOf(":has(#tMessage[text^=您是否要重置本次征战世界的进度])"),
            // What has to happen before that is up to another test
            "#ok_trBtn" to listOf(":has(> #selectBtn\${卡})", ":not(:gray)"),
            // With a number, it only takes action points
            "#ok_trBtn" to listOf(":has(> #input_tf:not([text=0]))", ":not(:gray)"),
            "#buy_trBtn" to listOf("#buy_trBtn:has([text="),
        )
    }
}
