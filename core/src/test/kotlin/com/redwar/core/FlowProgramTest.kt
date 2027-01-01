package com.redwar.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

class FlowProgramTest {
    private val usualTime = FlowProgram.now

    /** Some flows do more in the evening. */
    @Before fun setTime() = startAt(12)
    @After fun resetTime() {
        FlowProgram.now = usualTime
    }

    private fun startAt(hour: Int) {
        FlowProgram.now = { usualTime().withHour(hour) }
    }

    /** Stands in for the game: what is on the screen, and what can't be done. */
    private class Game(val visible: MutableSet<String> = mutableSetOf(), override val isTrial: Boolean = false) : FlowProgram.Actor {
        val log = mutableListOf<String>()
        val problems = mutableMapOf<String, String>()

        /** What can be read where, what functions find out, and what the game has just said. */
        val texts = mutableMapOf<String, String>()
        val results = mutableMapOf<String, String>()
        var message = ""
        var react: (String) -> Unit = {}

        val details = mutableListOf<String>()
        override fun onStep(order: FlowProgram.Order) {
            details += order.logStep
        }
        override fun onCondition(order: FlowProgram.Order, matched: Boolean) {
            details += "${order.file}:${order.step.line} = $matched"
        }
        override fun note(text: String) {
            log += text
        }

        override fun perform(order: FlowProgram.Order): String? {
            val target = when (order.action.kind) {
                Kind.SELECTORS, Kind.SELECTOR -> order.selectors.joinToString("|")
                Kind.FUNCTION -> order.text()!!
                Kind.NUMBER -> order.text()!!
                else -> ""
            }
            if (order.action in listOf(Action.CLICK, Action.OPEN, Action.TAKE)) message = ""
            if (order.action == Action.READ) {
                val text = texts[target] ?: "0"
                val part = order.step.text("格式")?.let(::Regex)?.find(text)?.run { groupValues.getOrElse(1) { value } }
                order.remember(order.step.text("存为")!!, part ?: text)
            }
            if (order.action == Action.USE) {
                val result = results["$target ${order.step.arguments("参数").values.joinToString()}"] ?: results[target] ?: "1"
                order.step.text("存为")?.let { order.remember(it, result) }
            }
            if (order.action == Action.TYPE) log += "${order.text("内容")}"
            (problems["${order.action.word} $target"] ?: problems[target])?.let { return it }
            log += listOf(order.action.word, target).filter { it.isNotEmpty() }.joinToString(" ")
            react(target)
            return null
        }

        override fun test(condition: Condition) = when (condition.type) {
            Condition.Type.FOUND -> condition.text in visible
            Condition.Type.MISSING -> condition.text !in visible
            Condition.Type.SAID -> condition.text in message
            else -> false
        }
    }

    private fun compile(source: String, others: Map<String, String> = emptyMap()) =
        FlowProgram.compile("main", { name ->
            val text = (others + ("main" to source.trimIndent()))[name] ?: FlowLibrary.BUILT_IN_FILES[FlowLibrary.nameOf(name)]?.let(::builtIn)
            text?.let(FlowYaml::read)
        }) { selector ->
            selector.indexOf('?').takeIf { it >= 0 }?.let(selector::substring)
        }

    private fun run(source: String, args: Map<String, String> = emptyMap(), others: Map<String, String> = emptyMap(), game: Game = Game()): List<String> {
        compile(source, others).run(args, game)
        return game.log
    }

    @Test fun detailsIdentifyTheStepAndBranchWithoutTheFieldContents() {
        val flow = """
            步骤:
              - 如果: 预览
                那么: [停止]
              - 说明: 填写数量
                输入: '#amount'
                内容: '12345678'
        """
        for (trial in listOf(false, true)) {
            val game = Game(isTrial = trial)
            run(flow, game = game)
            assertTrue("main:2 = $trial" in game.details)
            assertEquals(game.details.toString(), !trial, "flow: main:5 输入 填写数量" in game.details)
            assertTrue(game.details.none { "12345678" in it || "#amount" in it })
        }
    }

    @Test fun parametersAreFilledIn() {
        val flow = """
            参数:
              改装:
                默认: 关
                参数:
                  坦克:
                    选项: {天启: 1, 猛犸: 2}
              名字: 'a"b'
              次数: 2
            步骤:
              - 如果: ${'$'}改装
                那么:
                  - 说明: 选择${'$'}{改装.坦克}
                    点击: '#tank${'$'}{改装.坦克}'
                  - 提示: ${'$'}{改装.坦克}
              - 如果: ${'$'}改装.坦克 = 天启
                那么:
                  - 提示: 是天启
              - 重复: ${'$'}{次数}
                步骤:
                  - 等待: '[text="${'$'}{名字}"]'
        """
        val waits = List(2) { "等待 [text=\"a\\\"b\"]" }
        assertEquals(listOf("是天启") + waits, run(flow))
        assertEquals(listOf("点击 #tank2", "猛犸") + waits, run(flow, mapOf("改装" to "开", "改装.坦克" to "猛犸")))
        assertEquals("What isn't possible any more", listOf("点击 #tank1", "天启", "是天启") + waits, run(flow, mapOf("改装" to "开", "改装.坦克" to "帝王")))
        assertEquals(listOf("是天启"), run(flow, mapOf("次数" to "0")))
    }

    /** In selectors, only their numbers count. The function gets everything. */
    @Test fun itemsHaveANumberAndAName() {
        val flow = """
            参数:
              东西:
                物品: 110018 战略自选宝箱
            步骤:
              - 说明: 用${'$'}{东西}
                点击: '.Grid[configData.id=${'$'}{东西}]'
              - 功能: 使用物品
                参数:
                  物品: ${'$'}{东西}
              - 功能: 使用物品
                参数:
                  物品: 20012 30万金属卡
                  数量: 5
        """
        val game = Game().apply { results += mapOf("使用物品 110018 战略自选宝箱" to "1", "使用物品 20012 30万金属卡, 5" to "5") }
        assertEquals(listOf("点击 .Grid[configData.id=110018]", "功能 使用物品", "功能 使用物品"), run(flow, game = game))
        assertEquals("点击 .Grid[configData.id=5]", run(flow, mapOf("东西" to "5")).first())
        assertEquals("That isn't an item", "点击 .Grid[configData.id=110018]", run(flow, mapOf("东西" to "战略自选宝箱")).first())
        val error = assertThrows(FlowProgram.Error::class.java) { compile("步骤:\n  - 功能: 使用物品\n    参数:\n      物品: 战略自选宝箱") }
        assertTrue(error.message!!, "“物品”不能是" in error.message!!)
    }

    @Test fun switchesWithinOthersNeedBoth() {
        val flow = """
            参数:
              外:
                默认: 关
                参数:
                  里: 开
              组:
                参数:
                  成员: 开
            步骤:
              - 如果: ${'$'}外.里
                那么: [{提示: 外里}]
              - 如果: ${'$'}组.成员
                那么: [{提示: 成员}]
              - 如果:
                  不是:
                    任一: [${'$'}外, ${'$'}外.里]
                那么: [{提示: 都不是}]
        """
        assertEquals(listOf("成员", "都不是"), run(flow))
        assertEquals(listOf("外里", "成员"), run(flow, mapOf("外" to "开")))
        assertTrue(run(flow, mapOf("外" to "开", "外.里" to "关", "组.成员" to "关")).isEmpty())
    }

    @Test fun loops() {
        val flow = """
            步骤:
              - 遍历:
                  级别: {初级: 0, 高级: 2}
                步骤:
                  - 遍历:
                      位置: 1..2
                    步骤:
                      - 说明: ${'$'}{级别}
                        点击: '#a${'$'}{级别}-${'$'}{位置}'
                  - 提示: ${'$'}{级别}
              - 当:
                  有: '#more'
                步骤:
                  - 点击: '#more'
              - 重复: 5
                步骤:
                  - 点击: '#once'
                  - 跳出
                  - 点击: '#never'
              - 遍历:
                  没有: 3..1
                步骤:
                  - 点击: '#never'
        """
        val game = Game(mutableSetOf("#more"))
        var rounds = 0
        game.react = { if (it == "#more" && ++rounds == 3) game.visible -= it }
        val expected = listOf("点击 #a0-1", "点击 #a0-2", "初级", "点击 #a2-1", "点击 #a2-2", "高级") + List(3) { "点击 #more" } + "点击 #once"
        assertEquals(expected, run(flow, game = game))
    }

    @Test fun whatFailsEndsAsMuchAsItSays() {
        fun flow(failure: String) = """
            步骤:
              - 遍历:
                  i: 0..1
                步骤:
                  - 如果:
                      有: '#yes'
                    那么:
                      - 说明: 坏的
                        点击: '#bad'
                        失败: $failure
                      - 点击: '#next'
                  - 点击: '#rest'
              - 如果: 上一步成功
                那么: [{提示: 完}]
        """
        fun play(failure: String, problem: String) = Game(mutableSetOf("#yes")).run {
            problems["#bad"] = problem
            val message = try {
                compile(flow(failure)).run(emptyMap(), this)
                null
            } catch (e: FlowProgram.Stopped) {
                e.message
            }
            log to message
        }
        val (skipped, reason) = play("跳过", "没有找到")
        assertEquals(List(2) { listOf("坏的：没有找到", "点击 #rest") }.flatten() + "完", skipped)
        assertEquals(null, reason)
        assertEquals(List(2) { listOf("坏的：没有找到", "点击 #next", "点击 #rest") }.flatten() + "完", play("继续", "没有找到").first)
        assertEquals(emptyList<String>() to "坏的：没有找到", play("停止", "没有找到"))
        assertEquals("Nothing to get isn't a problem", emptyList<String>() to null, play("停止", ""))
    }

    @Test fun takingIsAllowedToFail() {
        val flow = """
            步骤:
              - 领取: '#a'
              - 如果: 上一步失败
                那么:
                  - 领取: ['#b', '#c']
              - 提示: 完
        """
        val game = Game().apply { problems["#a"] = "" }
        assertEquals(listOf("领取 #b|#c", "完"), run(flow, game = game))
    }

    @Test fun readingAndComparing() {
        val flow = """
            步骤:
              - 如果: ${'$'}数 >= 1
                那么: [{提示: 还没有读}]
        """
        assertThrows(FlowProgram.Error::class.java) { compile(flow) }
        val comparisons = listOf("> 9" to true, ">= 10" to true, "< 9" to false, "= 10.0" to true, "!= 10" to false, "≤ 10" to true, "= 十" to false, "> 九" to false)
        for ((comparison, expected) in comparisons) {
            val log = run("""
                步骤:
                  - 读取: '#n'
                    存为: 数
                  - 如果: ${'$'}数 $comparison
                    那么: [{提示: '${'$'}{数}'}]
            """, game = Game().apply { texts["#n"] = "10" })
            assertEquals(comparison, if (expected) listOf("读取 #n", "10") else listOf("读取 #n"), log)
        }
    }

    @Test fun reasonsForGettingNoResources() {
        val stored = "[_buildingProps.type=resource][_countdownUpgrade=0]"

        /** The rest is what's still in the buildings after that. They had 900 of both. */
        fun collect(metal: String, oil: String, prepare: Game.() -> Unit = {}): List<String> {
            val game = Game(mutableSetOf("$stored[_stored>0]"))
            game.texts += mapOf("$stored[_type=1]" to "900", "$stored[_type=2]" to "900")
            game.results += mapOf("看仓库 金属" to "0", "看仓库 石油" to "5000")
            game.react = { if ("全部收取" in it) game.texts += mapOf("$stored[_type=1]" to metal, "$stored[_type=2]" to oil) }
            game.prepare()
            return run(builtIn("resources"), game = game).filter { "没有增加" in it || "没有收到" in it || "看仓库" in it }
        }
        val (full, few) = listOf("金属没有增加，金属仓库已经满了", "石油没有增加，只攒了 900，太少了还收不了")
        assertEquals(emptyList<String>(), collect("0", "0"))
        assertEquals("Only a part of it had to stay", emptyList<String>(), collect("100", "0"))
        assertEquals(listOf("功能 看仓库", full), collect("900", "0"))
        assertEquals("It goes on in the meantime", listOf("功能 看仓库", few), collect("0", "905"))
        assertEquals(listOf("功能 看仓库", full, "功能 看仓库", few), collect("900", "900"))
        val button = Selectors.resolve("建筑菜单(全部收取)")
        assertEquals(listOf("没有收到资源。建筑受损太多时要先修好才能收"), collect("900", "900") { problems[button] = "游戏没有反应" })
        assertEquals("There are only buildings for metal", emptyList<String>(), collect("0", "0") { texts -= "$stored[_type=2]" })
        val trial = Game(mutableSetOf("$stored[_stored>0]"), isTrial = true)
        assertEquals("Nothing has been clicked on then", 0, run(builtIn("resources"), game = trial).count { "看仓库" in it })
    }

    @Test fun severalOptionsCanBeChosen() {
        val flow = """
            参数:
              坦克:
                多选: {天启: 1, 猛犸: 2, 帝王: 3}
                默认: [天启, 帝王]
              数: 3
            步骤:
              - 遍历:
                  种类: ${'$'}坦克
                步骤:
                  - 说明: ${'$'}{种类}
                    点击: '#tank${'$'}{种类}'
                  - 提示: ${'$'}{种类}
              - 如果: ${'$'}坦克 = 猛犸
                那么: [{提示: 有猛犸}]
              - 如果: ${'$'}坦克
                否则: [{提示: 一个都没选}]
              - 点击: '#n${'$'}{数+1}-${'$'}{数 - 3}'
        """
        assertEquals(listOf("点击 #tank1", "天启", "点击 #tank3", "帝王", "点击 #n4-0"), run(flow))
        assertEquals(listOf("点击 #tank2", "猛犸", "有猛犸", "点击 #n4-0"), run(flow, mapOf("坦克" to "猛犸、没有的")))
        assertEquals(listOf("一个都没选", "点击 #n4-0"), run(flow, mapOf("坦克" to "")))
        assertEquals("The order is that of the options", "天启、帝王", FlowYaml.read(flow.trimIndent()).paths.getValue("坦克").accept("帝王、天启"))
    }

    @Test fun functionsAreASingleStep() {
        val flow = """
            步骤:
              - 功能: 找相邻城市
                参数: {城市: 巴黎}
                存为: 目标
              - 点击: '#city${'$'}{目标}'
              - 输入: '#n'
                内容: ${'$'}{目标}0
        """
        val game = Game().apply { results["找相邻城市"] = "62010" }
        assertEquals(listOf("功能 找相邻城市", "点击 #city62010", "620100", "输入 #n"), run(flow, game = game))
        for ((step, reason) in listOf(
            "功能: 不存在" to "打完战斗", "功能: 打完战斗\n    参数: {x: 1}" to "没有参数“x”", "功能: 打完战斗\n    参数: {最多等: 一}" to "不能是“一”",
        )) {
            val error = assertThrows(step, FlowProgram.Error::class.java) { compile("步骤:\n  - $step") }
            assertTrue(error.message, reason in error.message!!)
        }
    }

    @Test fun timeIsKnown() {
        val flow = "步骤:\n  - 如果:\n      全部: [\$小时 >= 0, \$小时 < 24, \$分钟 < 60, \$星期 >= 1, \$星期 <= 7]\n    那么: [{提示: 对}]"
        assertEquals(listOf("对"), run(flow))
    }

    private fun builtIn(file: String) = File("src/main/resources/flows/$file.yaml").readText()
    private fun List<String>.count(action: String, part: String) = count { it.startsWith("$action ") && part in it }

    /** Has the player run out of action points each time after as many battles. */
    private fun war(args: Map<String, String>, battles: Int, prepare: Game.() -> Unit = {}): List<String> {
        val game = Game(mutableSetOf("#selectBtn1", "#selectBtn2", GARRISON)).apply {
            results["找相邻城市"] = "62010"
            prepare()
        }
        var remaining = battles
        val react = game.react
        game.react = {
            if ("#attack1_trBtn:clickable:first" in it && --remaining < 0) game.message = "行动力不足，是否消耗勋章或行动力恢复卡"
            if ("> #ok_trBtn" in it) remaining = battles
            react(it)
        }
        return run(builtIn("country_war"), args, game = game)
    }

    @Test fun warOnlyTakesWhatThePlayerAllows() {
        val usual = war(emptyMap(), battles = 4)
        assertEquals("The last attempt shows that there's nothing left", 5, usual.count("领取", "#attack1_trBtn"))
        assertEquals(listOf(0, 0, 0), listOf("#ok_trBtn", "#transfer_trBtn", "#buy_trBtn").map { button -> usual.count { button in it } })
        assertTrue("It ends in the base", "CountryButtom_CLIP" in usual.last())

        val cards = war(mapOf("用恢复卡" to "开", "用恢复卡.最多张数" to "2", "用恢复卡.恢复卡" to "国战恢复卡"), battles = 3)
        assertEquals(2, cards.count("领取", "#selectBtn2) > #ok_trBtn"))
        assertEquals("Only the ones that were chosen", 0, cards.count { "#selectBtn1" in it })
        assertEquals(3 * 4, cards.count("领取", "#attack1_trBtn"))
    }

    /** They pile up with every attack of the day. Wars don't only end because of the action points. */
    @Test fun blueprintsAreClaimedAfterTheLastAttack() {
        fun List<String>.hasClaimed() = lastIndexOf("领取 #workmanshipChest > #brightChest") > indexOfLast { "#attack1_trBtn:clickable:first" in it }
        val usual = war(emptyMap(), battles = 4)
        assertTrue("$usual", usual.hasClaimed())
        val stopped = war(mapOf("召唤支援兵" to "关"), battles = 4) {
            react = { if ("#attack1_trBtn:clickable:first" in it) visible -= GARRISON }
        }
        assertTrue("$stopped", stopped.last().startsWith("魔多军团里没有可以打的") && stopped.hasClaimed())
    }

    /** The same button is also for medals. It's gray as long as nothing has been chosen, so whatever is clicked on after that is the choice. */
    @Test fun onlyTheCardItselfIsChosen() {
        val opening = FlowYaml.read(builtIn("country_war")).allSteps.single { it.text() == "#currentInfoPanel #thewBtn" }
        assertEquals("*:has(> #content_tf1) > #ok_trBtn:gray", opening.text("出现"))
        val log = war(mapOf("用恢复卡" to "开", "用恢复卡.恢复卡" to "国战恢复卡"), battles = 1)
        val end = log.indexOf("领取 *:has(> #selectBtn2) > #ok_trBtn:not(:gray)")
        assertEquals(listOf("打开 #currentInfoPanel #thewBtn", "切换 #selectBtn2"), log.subList(end - 2, end))
    }

    @Test fun reinforcementsAreOnlyCalledIfThatIsWanted() {
        val prepare: Game.() -> Unit = {
            visible -= GARRISON
            react = { if (it == "#buy_trBtn:has([text=召唤]):not(:gray)") visible += GARRISON }
        }
        val without = war(mapOf("召唤支援兵" to "关"), 2, prepare)
        assertTrue("$without", without.none { "#transfer_trBtn" in it || "#attack1_trBtn" in it } && without.last().startsWith("魔多军团里没有可以打的"))
        val called = war(mapOf("召唤支援兵.每次数量" to "20"), 2, prepare)
        assertEquals(1, called.count("领取", "#buy_trBtn:has([text=召唤])"))
        assertEquals("After that, they are fought", 3, called.count("领取", "#attack1_trBtn"))
        assertTrue("20" in called && called.none { "[text=兑换]" in it })
        assertEquals("They are still there", 0, war(emptyMap(), 2).count { "#transfer_trBtn" in it })
        val noItems: Game.() -> Unit = {
            prepare()
            visible += ".MESSAGE_CLIP #tMessage[text*=支援兵不足]"
        }
        val poor = war(mapOf("召唤支援兵.用功勋兑换" to "关"), 2, noItems)
        assertTrue("$poor", poor.none { "[text=兑换]" in it } && poor.last() == "没有支援兵道具了")
        val bought = war(emptyMap(), 2, noItems)
        assertEquals(listOf(1, 1, 3), listOf(bought.count("领取", "[text=兑换]"), bought.count("领取", "[text=召唤]"), bought.count("领取", "#attack1_trBtn")))
        assertTrue("Only the ones for merits", bought.first { it.startsWith("领取") && "[text=兑换]" in it }.startsWith("领取 *:has(> #price_tf[text*=功勋])"))
    }

    /** Has the army be in the capital with as much morale, until the player gets to the town next to the enemy. */
    private fun warFromCapital(morale: Int, args: Map<String, String> = emptyMap(), isTrial: Boolean = false, points: Int = 100): List<String> {
        val capital = "#city*[data.dataBase.cityLevel=0][data.dataBase.canAddMorale=1][data.dataBase.cityName=\"巴黎\"]"
        val game = Game(mutableSetOf(GARRISON, capital), isTrial).apply {
            problems["找相邻城市"] = "当前在巴黎，旁边没有魔多军团"
            texts += mapOf("#currentInfoPanel > #currentName_tf[text^=当前所在]" to "当前所在：巴黎", "#tMorale" to "$morale/1000")
            if (points == 0) problems["*:has(> #input_tf:not([text=0])) > #ok_trBtn:not(:gray)"] = ""
            react = {
                if ("#ok_trBtn" in it) texts["#tMorale"] = "${morale + 100}/1000"
                if ("#goto_trBtn" in it) {
                    problems -= "找相邻城市"
                    results["找相邻城市"] = "62010"
                }
                if ("#attack1_trBtn:clickable:first" in it) message = "行动力不足"
            }
        }
        return run(builtIn("country_war"), args, game = game)
    }

    /** The game says "士气小于100不能离开首都" otherwise. */
    @Test fun armiesLeaveTheCapitalWithEnoughMorale() {
        fun List<String>.restores() = count { "#ok_trBtn" in it }
        fun List<String>.moves() = count("领取", "#goto_trBtn")
        val low = warFromCapital(30)
        assertEquals(listOf(1, 1), listOf(low.restores(), low.moves()))
        assertTrue("$low", low.indexOf("4") < low.indexOfFirst { "#ok_trBtn" in it } && low.indexOfFirst { "#ok_trBtn" in it } < low.indexOfFirst { "#goto_trBtn" in it })
        assertEquals("After that, there's a battle", 1, low.count("领取", "#attack1_trBtn"))
        for (enough in listOf(100, 1000)) warFromCapital(enough).let { assertEquals("$enough", listOf(0, 1), listOf(it.restores(), it.moves())) }

        val without = warFromCapital(30, mapOf("士气不够时先恢复" to "关"))
        assertTrue("$without", without.restores() + without.moves() == 0 && without.last().startsWith("士气只有 30，低于 100 不能离开首都"))
        val poor = warFromCapital(30, points = 0)
        assertEquals("There's nothing left to go there with", 0, poor.moves())
    }

    @Test fun actionPointsAreClaimedInTheEvening() {
        fun start(hour: Int, args: Map<String, String> = emptyMap(), isOpen: Boolean = false): List<String> {
            startAt(hour)
            val game = Game(mutableSetOf(GARRISON)).apply {
                results["找相邻城市"] = "62010"
                if (isOpen) visible += "[_id=qianggou]"
                react = { if ("#attack1_trBtn:clickable:first" in it) message = "行动力不足" }
            }
            return run(builtIn("country_war"), args, game = game).takeWhile { it != "打开 #bCountry" }
        }
        assertEquals("They are for the evening", emptyList<String>(), start(19))
        val evening = start(20)
        assertEquals(listOf(1, 1, 1), listOf("#module_day #btn_get", "#module_week #btn_item_0", "b_getblue").map { button -> evening.count("领取", button) })
        assertEquals(0, evening.count { "qianggou" in it })
        assertEquals(1, start(23, isOpen = true).count("领取", "b_get.*"))
        assertEquals(emptyList<String>(), start(23, mapOf("晚上8点后先领体力" to "关")))
    }

    /** The game would offer to fill up the storages for medals otherwise. */
    @Test fun fundingNeverAsksForMoreThanThereIs() {
        val cost = 10_000_000
        fun fund(metal: Int, cards: Int = 0, args: Map<String, String> = emptyMap(), isTrial: Boolean = false, buildings: List<Int> = listOf(48)): List<String> {
            val window = listOf("#addCredit", "#showNum_txt")
            val game = Game(buildings.mapTo(mutableSetOf()) { "[_buildingProps.id=$it]" }, isTrial)
            var left = cards
            fun written(amount: Int) = "%,d".format(amount)
            game.texts += mapOf(
                "*:has(> #addCredit) > #mcR1 > #tValue" to written(cost), "#tR1" to written(metal), "#tR2" to written(31_000_000), "#showNum_txt" to "0/20000",
            )
            game.react = { target ->
                val amount = game.texts.getValue("#tR1").replace(",", "").toInt()
                when (target) {
                    ".Button:has(> [text=\"拨款\"])" -> game.visible += window
                    // That's for closing all of them
                    "" -> game.visible -= window
                    "#addCredit" -> {
                        assertTrue("With $amount, there's a question about medals", amount >= cost)
                        game.texts["#tR1"] = written(amount % cost)
                    }
                    "补充资源" -> {
                        assertTrue("It takes the mouse to look at the storages", "#addCredit" !in game.visible)
                        game.texts["#tR1"] = written(30_000_000)
                        if (--left == 0) game.problems["补充资源"] = "金属只有 0，背包里的卡不够"
                    }
                }
            }
            if (cards == 0) game.problems["补充资源"] = "金属只有 $metal，背包里的卡不够"
            return run(builtIn("funding"), mapOf("建筑" to "埃菲尔铁塔") + args, game = game)
        }
        fun List<String>.counts() = count { it == "领取 #addCredit" } to count { it == "功能 补充资源" }
        assertEquals(3 to 2, fund(28_514_196, cards = 2).counts())
        assertEquals("Cards are for what's missing", 2 to 1, fund(28_514_196, cards = 1).counts())
        assertEquals(0 to 0, fund(5_000).counts())
        val without = fund(28_514_196, cards = 2, mapOf("用资源卡" to "关"))
        assertEquals(1 to 0, without.counts())
        assertTrue("$without", without.last().startsWith("金属或石油不够再拨一次了"))

        assertEquals(0 to 0, fund(28_514_196, cards = 2, isTrial = true).counts())
        val missing = fund(28_514_196, buildings = listOf(47))
        assertTrue("$missing", missing.single().startsWith("基地里还没有埃菲尔铁塔"))
    }

    @Test fun skillsCanBeChosen() {
        fun train(vararg args: Pair<String, String>) = run(builtIn("academy"), args.toMap()).filter { it.startsWith("领取") }
        fun button(skill: String) = listOf("领取 #strategyStudyPanel > #skill_$skill:has(> #btnTrain[buttonMode]):min(tf_lv.text) > #btnTrain")
        assertEquals("The one with the lowest level", button("*"), train())
        for ((name, place) in mapOf("等级最低" to "*", "稳固防御" to "0", "致命攻击" to "1", "战略奇策" to "2")) {
            assertEquals(button(place), train("战略技能训练.技能" to name))
        }
        assertEquals(emptyList<String>(), train("战略技能训练" to "关", "战略技能训练.技能" to "致命攻击"))
    }

    @Test fun flowsTellWhyTheyAreOver() {
        fun reason(source: String, others: Map<String, String> = emptyMap()) = compile(source, others).run(emptyMap(), Game())
        assertEquals("用完了", reason("步骤:\n  - 重复: 3\n    步骤:\n      - 停止: 用完了\n  - 点击: '#a'"))
        assertEquals(null, reason("步骤:\n  - 点击: '#a'"))
        assertEquals(null, reason("步骤:\n  - 停止"))
        assertEquals("It's not over if another flow is", null, reason("步骤:\n  - 调用: 组/b\n  - 点击: '#a'", mapOf("组/b" to "步骤:\n  - 停止: 用完了")))
    }

    @Test fun refreshingGeneralsNeverCostsMedals() {
        fun hunt(args: Map<String, String>, vararg visible: String): List<String> {
            val game = Game(visible.toMutableSet()).apply { problems["挑选将领"] = "三个都不是要打的将领" }
            return run(builtIn("general_hunt"), args, game = game).filter { "btn_refresh" in it || "消耗1个" in it }
        }
        val tokens = mapOf("用刷新令" to "开")
        val some = "#tf_refreshItemCount[text>0]"
        val question = ".popup_cc #tMessage[text*=需要消耗]"
        assertEquals(emptyList<String>(), hunt(emptyMap(), some, question))
        assertEquals("There are none", emptyList<String>(), hunt(tokens, question))
        val asked = hunt(tokens, some, question)
        assertTrue("$asked", asked.size >= 2 && asked[0] == "点击 #btn_refresh" && asked[1].startsWith("领取 .popup_cc:has(#tMessage[text*=需要消耗1个])"))
        assertEquals("The player can have told the game not to ask", setOf("点击 #btn_refresh"), hunt(tokens, some).toSet())

        val game = Game(mutableSetOf(some, question)).apply {
            problems["挑选将领"] = "三个都不是要打的将领"
            texts["#tf_refreshItemCount"] = "5"
            problems["#tf_refreshItemCount:not([text=5])"] = "一直没有出现"
        }
        assertThrows(FlowProgram.Stopped::class.java) { run(builtIn("general_hunt"), tokens, game = game) }
        assertEquals("It has cost something else if there are as many as before", 1, game.log.count { it == "点击 #btn_refresh" })
    }

    /** Tells which general is there, and when the game is ready for the next one. */
    @Test fun huntsWaitForTheGame() {
        var remaining = 3
        val left = "#tf_remainTimes[text=剩余次数：0次]"
        val game = Game().apply {
            results["挑选将领"] = "2"
            react = { if (it == "打完战斗" && --remaining == 0) visible += left }
        }
        val log = run(builtIn("general_hunt"), game = game)
        val attack = "领取 #btn_fight_2"
        assertEquals(3, log.count { it == attack })
        for ((i, line) in log.withIndex()) when (line) {
            attack -> assertEquals("The button has to be ready for a second", listOf("等待 #btn_fight_2:not(:gray)", "停顿 1"), log.subList(i - 2, i))
            "功能 打完战斗" -> assertEquals("The base has to load behind the window", listOf("等待 #btn_fight_1", "停顿 3"), log.subList(i + 1, i + 3))
        }
    }

    /** These have proven necessary over a long time. Without them, the game sometimes doesn't answer any more. */
    @Test fun delaysAreKept() {
        fun steps(file: String) = FlowYaml.read(builtIn(file)).allSteps
        fun gaps(file: String, button: String) = steps(file).filter { step -> step.action == Action.TAKE && step.selectors().any { button in it } }.map { it.text("间隔") }
        assertEquals(listOf("2", "2"), gaps("generals", "#explore_trBtn"))
        assertEquals(listOf("2"), gaps("advisers", "#btn_buy_"))
        assertEquals(listOf("3"), gaps("activities", "#btn_exchange"))
        fun pauseBefore(file: String, button: String) = steps(file).let { steps ->
            steps.takeWhile { step -> step.action != Action.TAKE || step.selectors().none { button in it } }.last { it.action == Action.PAUSE }.text()
        }
        assertEquals("1", pauseBefore("arena", "#btnAttack"))
        assertEquals("With half of that, the server still refuses some attacks", "1.2", pauseBefore("country_war", "#attack1_trBtn"))
        assertEquals("1", pauseBefore("general_hunt", "#btn_fight_"))
        assertEquals("1", steps("fragments").last { it.action == Action.PAUSE }.text())
    }

    /** The game shows the scroll bar of a list at the very end. There's no need to wait any longer than that. */
    @Test fun listsAreCompleteOnceTheyHaveAScrollBar() {
        for ((file, rows) in listOf("guild_campaign" to "#mUserListPanel", "country_war" to "#listPanel", "fragments" to "#plunderPane")) {
            val steps = FlowYaml.read(builtIn(file)).allSteps
            val waits = steps.filter { it.action in listOf(Action.OPEN, Action.SHOW, Action.WAIT) }.mapNotNull { it.text("出现") ?: it.text() }
            val lists = waits.filter { rows in it }
            assertTrue(file, lists.isNotEmpty() && lists.all(Selectors::isScrollBar))
        }
        val campaign = FlowYaml.read(builtIn("guild_campaign")).allSteps
        val attack = campaign.indexOfFirst { step -> step.selectors().any { "#attack1_trBtn" in it } }
        assertEquals("The game counts down by itself, so it's ready as soon as it says so", Action.WAIT, campaign[attack - 1].action)
    }

    /** Each battle takes one of the attempts. The numbers are of those where the player gets a fragment. */
    private fun fragments(attempts: Int, vararg finds: Int, prepare: Game.() -> Unit = {}): List<String> {
        val game = Game(mutableSetOf("#selectQ_tf[text=橙色品质]"))
        val fight = "#plunderPane #plunderBtn:clickable:first"
        var battles = 0
        fun update() {
            if (battles == attempts) game.problems[fight] = ""
            game.results["打完战斗"] = if (battles + 1 in finds) "找到" else "失败"
        }
        game.react = {
            when {
                it == "#tab_3" -> game.visible += "#armament_compound"
                "#plunderBtn*" in it -> game.visible += "#txt_num"
                "frame_button_close" in it -> game.visible -= "#txt_num"
                it == fight -> battles++
                it == "打完战斗" -> update()
            }
        }
        update()
        game.prepare()
        return run(builtIn("fragments"), mapOf("军备" to "碎甲弹"), game = game)
    }

    @Test fun fragmentsAreFoughtForInTheSameList() {
        val list = "#plunderBtn*:clickable:first"
        val usual = fragments(10)
        assertEquals(10, usual.count("领取", "#plunderPane"))
        assertEquals("The game opens the list again by itself", listOf(1, 1, 0), listOf("#bPVEBattle", list, "frame_button_close").map { usual.count("打开", it) })
        val lucky = fragments(10, 3, 10)
        assertEquals(10, lucky.count("领取", "#plunderPane"))
        assertEquals("What's missing can be something else then", listOf(1, 3, 2), listOf("#bPVEBattle", list, "frame_button_close").map { lucky.count("打开", it) })
        assertEquals("They are put together as soon as possible", 3, lucky.count("领取", "#btn_compound"))
        assertEquals(0, fragments(0).count("领取", "#plunderPane"))
        val complete = fragments(10) { problems["#armament_compound $list"] = "没有找到" }
        assertEquals("Nothing is missing", listOf(1, 0), listOf(complete.count("打开", "#bPVEBattle"), complete.count("领取", "#plunderPane")))
    }

    @Test fun fragmentsGoOnIfTheListDoesNotComeBack() {
        val log = fragments(2) {
            val usual = react
            react = {
                usual(it)
                if (it == "打完战斗") visible -= setOf("#txt_num", "#armament_compound")
            }
        }
        assertEquals(listOf(3, 2), listOf(log.count("打开", "#bPVEBattle"), log.count("领取", "#plunderPane")))
    }

    @Test fun theArmyGoesWhereItCanAttack() {
        val button = "#goto_trBtn:has([text=前往])"
        val prepare: Game.() -> Unit = {
            problems["找相邻城市"] = "当前在华盛顿，旁边没有魔多军团"
            results["找驻扎城市"] = "2201"
            texts["#city2201"] = "纽约"
            react = { if (it == button) problems -= "找相邻城市" }
        }
        val usual = war(emptyMap(), 3, prepare)
        assertEquals("Once is enough", 1, usual.count("领取", button))
        assertTrue("$usual", "打开 #city2201" in usual && "等待 #currentInfoPanel #currentName_tf[text*=纽约]" in usual)
        assertEquals(4, usual.count("领取", "#attack1_trBtn"))
        assertTrue("Cities of others would be conquered with the same button", usual.none { "goto_trBtn" in it && "前往" !in it })
        assertEquals("It's already there", 0, war(emptyMap(), 3).count { "goto_trBtn" in it })

        val staying = war(mapOf("自动移动" to "关"), 3, prepare)
        assertEquals(0, staying.count { "goto_trBtn" in it || "#attack1_trBtn" in it })
        assertTrue("$staying", "请先移动到魔多军团旁边，或者打开“自动移动”" in staying)

        val tired: Game.() -> Unit = {
            prepare()
            problems[button] = "行动力不足，是否消耗勋章或行动力恢复卡"
            message = "行动力不足"
        }
        assertEquals("There's no way to get closer", 0, war(emptyMap(), 3, tired).count("领取", "#attack1_trBtn"))

        val trial = Game(isTrial = true).apply(prepare)
        run(builtIn("country_war"), game = trial)
        assertEquals("会先移动到纽约，再从那里打魔多军团", trial.log.last())
        assertEquals(0, trial.log.count { "goto_trBtn" in it || "#attack1_trBtn" in it })
    }

    /**
     * The campaign of a guild, with the levels of the enemies in both strongholds, page by page. If there are none, the guild has got
     * through all of the main ones, and the last one can't be opened any more. Whoever is attacked is gone after that, and the player has
     * enough action points for as many battles.
     */
    private fun campaign(
        way: String?, highest: Int, main: List<List<Int>>, endless: List<List<Int>>, battles: Int = 100, isTrial: Boolean = false,
        answer: (Int) -> String? = { null },
    ): List<String> {
        val number = if (main.isEmpty()) 30 else 12
        val stronghold = "#value_$number"
        val endlessOne = ".GVEActivityCityPanelClip > [events*=click]"
        val levels = "#mUserListPanel .MemberListLite_CLIP > #tLevel[text<=$highest]"
        val game = Game(mutableSetOf("#mGVEFight > #Fight_trBtn:not(:gray)", ".GVEActivityCityPanelClip > [text^=据点关闭]"), isTrial)
        game.texts["#currentInfoPanel > #tGVEStep"] = "当前进度:$number/30"
        if (main.isEmpty()) {
            game.visible += "#currentInfoPanel > #tGVEStep[text\$=\":30/30\"]"
            game.problems["打开 $stronghold"] = "窗口没有打开"
        }
        val places = mapOf("主线" to main.map { it.toMutableList() }, "无限" to endless.map { it.toMutableList() })
        var place = places.getValue("主线")
        var page = 1
        var count = 0
        fun update() = game.run {
            fun show(selector: String, isThere: Boolean) = if (isThere) visible += selector else visible -= selector
            val possible = place.getOrNull(page - 1).orEmpty().filter { it <= highest }
            show("#tIndex[text^=1/]", page == 1)
            show(levels, possible.isNotEmpty())
            texts["#tIndex"] = "$page/${place.size}"
            texts["$levels:max(text)"] = "${possible.maxOrNull()}"
        }
        game.react = { target ->
            when {
                target == stronghold || target.startsWith("$endlessOne:clickable") -> {
                    place = places.getValue(if (target == stronghold) "主线" else "无限")
                    page = 1
                }
                target == "#rightMax_trBtn" -> page = place.size
                target == "#left_trBtn" -> page--
                "#attack1_trBtn" in target -> {
                    val problem = if (++count > battles) "行动力不足" else answer(count)
                    game.message = problem.orEmpty()
                    if (problem == null) game.problems -= "打完战斗" else game.problems["打完战斗"] = problem
                    if (problem == null) place[page - 1] -= Regex("""text=(\d+)""").find(target)!!.groupValues[1].toInt()
                }
            }
            update()
        }
        update()
        return run(builtIn("guild_campaign"), listOfNotNull(way?.let { "打法" to it }, "最高打等级" to "$highest").toMap(), game = game)
    }

    private fun List<String>.attacked() = filter { "#attack1_trBtn" in it }.map { Regex("""text=(\d+)""").find(it)!!.groupValues[1].toInt() }
    private val endless = listOf((10..24).toList(), (25..39).toList(), (40..51).toList())

    @Test fun campaignsPickTheStrongestThatIsAllowed() {
        val easy = campaign(null, 55, listOf(List(6) { 20 }), endless, battles = 3)
        assertEquals("The last attempt shows that there's nothing left", listOf(20, 20, 20, 20), easy.attacked())
        assertEquals("行动力用完了", easy.last())
        assertEquals(0, easy.count { "GVEActivityCityPanelClip" in it })

        val levels = campaign("只打无限", 45, listOf(listOf(20)), endless, battles = 3)
        assertEquals(listOf(45, 44, 43, 42), levels.attacked())
        assertEquals("There's no need to turn any page", 0, levels.count("切换", "#left_trBtn"))
        val low = campaign("只打无限", 11, listOf(listOf(20)), endless)
        assertEquals("Until nobody is left", listOf(11, 10), low.attacked())
        assertEquals("From the last page to the first one, three times", 6, low.count("切换", "#left_trBtn"))
        assertTrue("$low", "切换 #left_trBtn" in low && "无限据点里没有不超过 11 级的敌人" == low.last())
    }

    @Test fun campaignsGoOnWhereThePlayerWants() {
        val strong = listOf(listOf(60, 61))
        fun openedMain(log: List<String>) = log.count("打开", "#value_12")
        fun openedEndless(log: List<String>) = log.count("打开", "GVEActivityCityPanelClip")

        val usual = campaign(null, 55, strong, endless, battles = 2)
        assertEquals(listOf(51, 50, 49), usual.attacked())
        assertEquals("Once it's too hard, it stays that way", listOf(1, 3), listOf(openedMain(usual), openedEndless(usual)))
        assertEquals(listOf(51, 50, 49), campaign(null, 55, emptyList(), endless, battles = 2).attacked())

        val second = "主线通关后打无限"
        assertEquals(emptyList<Int>(), campaign(second, 55, strong, endless).attacked())
        assertEquals("主线据点里没有不超过 55 级的敌人", campaign(second, 55, strong, endless).last())
        assertEquals(listOf(51, 50, 49), campaign(second, 55, emptyList(), endless, battles = 2).attacked())

        val onlyMain = campaign("只打主线", 55, emptyList(), endless)
        assertEquals(listOf(0, 0, 0), listOf(onlyMain.attacked().size, openedMain(onlyMain), openedEndless(onlyMain)))
        assertEquals("主线据点已经全部通关", onlyMain.last())
        assertEquals(emptyList<Int>(), campaign("只打主线", 55, strong, endless).attacked())
        assertEquals(0, openedMain(campaign("只打无限", 55, listOf(listOf(20)), endless, battles = 2)))
    }

    @Test fun campaignsDoNotGoOnIfAStrongholdStaysClosed() {
        val game = Game(mutableSetOf("#mGVEFight > #Fight_trBtn:not(:gray)", "#value_7:clickable")).apply {
            texts["#currentInfoPanel > #tGVEStep"] = "当前进度:7/30"
            problems["打开 #value_7"] = "窗口没有打开"
        }
        val log = run(builtIn("guild_campaign"), game = game)
        assertEquals("打开第 7 个据点：窗口没有打开", log.last())
        assertEquals("It can be seen already", 0, log.count("点击", "#bGoto"))
        assertEquals(listOf(1, 0), listOf(log.count("移到画面", "#value_7"), log.count { "GVEActivityCityPanelClip" in it }))
    }

    @Test fun campaignsOnlyTryAgainIfThatHelps() {
        val enemies = listOf(List(20) { 20 })
        val taken = campaign(null, 55, enemies, endless, battles = 6) { if (it % 2 == 0) "NPC已经死亡" else null }
        assertEquals("Somebody else has been faster", 7, taken.attacked().size)
        assertEquals("行动力用完了", taken.last())
        val early = campaign(null, 55, enemies, endless, battles = 3) { if (it == 1) "战斗CD中，请稍候…" else null }
        assertEquals(4, early.attacked().size)
        val tired = campaign(null, 55, enemies, endless) { if (it > 2) "士气不足" else null }
        assertEquals(3, tired.attacked().size)
        assertEquals("士气用完了，这一期不能再打了", tired.last())
        assertEquals("It wouldn't get any better", 1, campaign(null, 55, enemies, endless) { "没有打起来" }.attacked().size)
    }

    @Test fun trialsOfCampaignsTakeNothing() {
        val usual = campaign(null, 55, listOf(List(6) { 20 }), endless, isTrial = true)
        assertEquals("会在主线据点扫荡 20 级的敌人", usual.last())
        val other = campaign(null, 15, listOf(List(6) { 20 }), endless, isTrial = true)
        assertEquals("会在无限据点扫荡 15 级的敌人", other.last())
        for (log in listOf(usual, other)) {
            assertEquals("$log", 0, log.count { it.startsWith("领取 ") })
            // The game only asks whether the player has seen what they get, so closing that would take it
            assertEquals("$log", 0, log.count("打开", "GVEBottomPanelClip"))
        }
        assertEquals(1, campaign(null, 55, listOf(List(6) { 20 }), endless, battles = 1).count("打开", "GVEBottomPanelClip"))
        assertEquals("公会战役还没开放，每周五 10:00 到周六 22:00 可以打", run(builtIn("guild_campaign")).last())
    }

    @Test fun expeditionsOnlyStartAgainForFree() {
        val none = "#resetTimes_tf[text*=\"免费重新征战次数0/\"]"
        fun play(args: Map<String, String>, vararg visible: String) = run(builtIn("expedition"), args, game = Game(visible.toMutableSet()))
        val usual = play(mapOf("打到第几关" to "60"))
        assertEquals(5, usual.count("领取", "#bVip"))
        assertEquals(5, usual.count { it == "60" })
        assertEquals(0, play(emptyMap(), none).count { "#fresh_trBtn" in it || "#bVip" in it })
        assertEquals(0, play(mapOf("免费重新征战" to "关")).count { "#fresh_trBtn" in it || "#bVip" in it })
        assertEquals("Healing stays the way it is", 0, usual.count("点击", "#checkBox"))
        assertEquals(1, play(mapOf("自动治疗" to "关闭"), none, "#checkBox #select_mc").count("点击", "#checkBox"))
        assertEquals(0, play(mapOf("自动治疗" to "关闭"), none).count("点击", "#checkBox"))
        assertEquals("There's nothing to heal with", 0, play(emptyMap(), "#tMessage[text*=不足]").count("领取", "#bVip"))
    }

    @Test fun expeditionsWithoutAttemptsStartAgainAtOnce() {
        val worn = "#autoFight_trBtn:gray"
        val game = Game(mutableSetOf(worn)).apply { react = { if ("#bVip" in it) visible -= worn } }
        val log = run(builtIn("expedition"), game = game)
        assertTrue("$log", log.indexOfFirst { "#bVip" in it } < log.indexOfFirst { "#autoCustom_tf" in it })
        assertEquals(5, log.count("领取", "#bVip"))
    }

    @Test fun cooldownsAreOnlyLeftOutIfThatIsOn() {
        for (file in listOf("arena", "expedition")) for ((choice, count) in listOf(null to 1, "开" to 1, "关" to 0)) {
            val log = run(builtIn(file), choice?.let { mapOf("战斗加速" to it) }.orEmpty())
            assertEquals("$file: $choice", count, log.count { it == "功能 战斗加速" })
        }
        val game = Game().apply { problems["战斗加速"] = "没有找到" }
        assertTrue("It still goes on", run(builtIn("expedition"), game = game).count("领取", "#bVip") == 5)
    }

    /** There's one after the other. Why the battles have ended only comes after them, and they would also be in front of the settings for the next ones. */
    @Test fun rewardsOfExpeditionsAreClosedFirst() {
        val reward = ".popup_cc:has(> #tTitle[text^=恭喜您通过])"
        fun play(rewards: Int, reason: String?): List<String> {
            var rest = 0
            val game = Game()
            game.react = {
                if ("#confirm_trBtn" in it) {
                    rest = rewards
                    game.visible += reward
                }
                if (it == "$reward > #bAction" && --rest == 0) {
                    game.visible -= reward
                    reason?.let(game.visible::add)
                }
            }
            return run(builtIn("expedition"), game = game)
        }
        val usual = play(10, null)
        assertEquals(5 * 10, usual.count("点击", "$reward > #bAction"))
        assertEquals(5, usual.count("领取", "#bVip"))
        val poor = play(3, "#tMessage[text*=不足]")
        assertEquals(3 to 0, poor.count("点击", "$reward > #bAction") to poor.count("领取", "#bVip"))
    }

    /** After a defeat, the game explains in front of everything how to become stronger. MultiWar closes that as well. */
    @Test fun arenaGoesOnAfterDefeats() {
        val attack = ".clsPvpCanAtk > #btnAttack:clickable:nth(1)|.clsPvpCanAtk > #btnAttack:clickable:first"
        val (advice, close, empty) = listOf("#btnDisbaled", "*:has(> #btnDisbaled) > #btn1_trBtn", "#mcRank #rTimes[text*=：0次]")
        /** The reasons are why there can't be an attack, each time after the window came up. */
        fun play(rest: Int, vararg reasons: String?): List<String> {
            var (left, count) = rest to 0
            val game = Game()
            fun prepare() {
                val reason = if (left == 0) "" else reasons.getOrNull(count++)
                if (reason == null) game.problems -= attack else game.problems[attack] = reason
                if (left == 0) game.visible += empty
            }
            game.react = {
                when (it) {
                    attack -> left--
                    "打完战斗" -> {
                        game.visible += advice
                        prepare()
                    }
                    close -> game.visible -= advice
                    "[_id=PVP0]" -> prepare()
                }
            }
            return run(builtIn("arena"), mapOf("争霸战" to "国家争霸战"), game = game)
        }
        val usual = play(4)
        assertEquals("$usual", listOf(4, 4, 1), listOf(usual.count("领取", "#btnAttack"), usual.count("点击", close), usual.count("打开", "[_id=PVP0]")))
        assertTrue("$usual", usual.indexOfFirst { close in it } < usual.withIndex().filter { it.value == "领取 $attack" }[1].index)

        // It's only over if the game says so. Until then, opening everything again helps against whatever is in the way.
        val covered = "还有 3 次，但是被挡住了：别的窗口"
        val blocked = play(4, null, covered, covered, null)
        assertEquals("$blocked", listOf(4, 2, 3), listOf(blocked.count("领取", "#btnAttack"), blocked.count { it == "国家争霸战进攻：$covered" }, blocked.count("打开", "[_id=PVP0]")))
        val hopeless = play(4, null, covered, covered, covered, covered)
        assertEquals("$hopeless", listOf(1, 3, 3), listOf(hopeless.count("领取", "#btnAttack"), hopeless.count { covered in it }, hopeless.count("打开", "[_id=PVP0]")))

        // Without the window or its list, nobody can be attacked. That doesn't say that it's over either.
        for ((selector, step) in mapOf("#mcRank #rTimes" to "等战斗冷却", ".clsPvpCanAtk > #btnAttack" to "等对手列表")) {
            val missing = run(builtIn("arena"), mapOf("争霸战" to "国家争霸战"), game = Game().apply { problems[selector] = "一直没有出现" })
            assertEquals("$missing", listOf(0, 3, 3), listOf(missing.count("领取", "#btnAttack"), missing.count { it == "$step：一直没有出现" }, missing.count("打开", "[_id=PVP0]")))
        }
    }

    @Test fun expeditionsThatDoNotStartAreNotReset() {
        val running = "#cancelAutoFight_trBtn"
        fun play(answer: String) = Game().apply {
            problems[running] = "一直没有出现"
            react = { if ("#confirm_trBtn" in it) message = answer }
            try {
                run(builtIn("expedition"), game = this)
            } catch (e: FlowProgram.Stopped) {
                log += e.message!!
            }
        }.log
        val broken = play("")
        assertEquals("等自动战斗开始：一直没有出现", broken.last())
        assertEquals(0, broken.count("打开", "#fresh_trBtn"))
        assertEquals("The player has got that far already", 5, play("自动战斗设置关数不能小于或等于您已通过的关数。").count("领取", "#bVip"))
    }

    @Test fun trialsOfBattlesEnd() {
        for (file in listOf("country_war", "arena", "general_hunt", "fragments", "expedition")) {
            val game = Game(mutableSetOf("#selectBtn1", GARRISON), isTrial = true)
            run(builtIn(file), game = game)
            assertTrue("$file: ${game.log}", game.log.count { it.startsWith("领取 ") } in 1..4)
        }
    }

    @Test fun callsHaveTheirOwnNames() {
        val others = mapOf(
            "组/b" to "参数:\n  x: [甲, 乙]\n  y: 关\n步骤:\n  - 提示: \${x}\n  - 如果: \$y\n    那么: [停止]\n  - 提示: 没停",
            "组/c" to "步骤:\n  - 点击: '#bad'",
        )
        val flow = """
            参数:
              x: 丙
            步骤:
              - 调用: 组/b
              - 调用: 组/b
                参数: {x: 乙, y: 是}
              - 调用: 组/c
                失败: 继续
              - 提示: ${'$'}{x}
        """
        val game = Game().apply { problems["#bad"] = "没有找到" }
        assertEquals(listOf("甲", "没停", "乙", "调用 组/c：点击 #bad：没有找到", "丙"), run(flow, others = others, game = game))
    }

    @Test fun trialsCanBeToldApart() {
        val flow = "步骤:\n  - 如果: 预览\n    那么: [停止: 只看看]\n  - 点击: '#a'"
        assertEquals(listOf("点击 #a"), run(flow))
        assertEquals(listOf("只看看"), run(flow, game = Game(isTrial = true)))
    }

    @Test fun mistakesAreFoundBeforeAnythingIsDone() {
        val others = mapOf(
            "loop" to "步骤:\n  - 停止\n  - 调用: main", "broken" to "步骤:\n  - 点击: #a", "bad" to "步骤:\n  - 停止\n  - 点击: 'x?'",
            "good" to "参数:\n  a: [x, y]\n  b: 3\n步骤:\n  - 停止",
        )
        val cases = listOf(
            "- 点击: '#a?b'" to ("main" to "从“?b”开始"),
            "- 点击: '#a${'$'}{谁}'" to ("main" to "没有叫“谁”的参数"),
            "- 提示: ${'$'}{谁}" to ("main" to "没有叫“谁”"),
            "- 如果: ${'$'}谁\n    那么: []" to ("main" to "没有叫“谁”"),
            "- 点击: 'NPC攻击按钮(0)'" to ("main" to "NPC攻击按钮(34)"),
            "- 点击: '玩家攻击按钮(1)'" to ("main" to "没有“玩家攻击按钮"),
            "- 跳出" to ("main" to "循环"),
            "- 如果:\n      变化: '#a'\n    那么: []" to ("main" to "直到"),
            "- 领取: '#a'\n    直到: 上一步成功" to ("main" to "直到"),
            "- 领取: '#a'\n    剩余次数: '#b, #c'" to ("main" to "剩余次数"),
            "- 调用: nobody" to ("main" to "找不到流程“nobody”"),
            "- 调用: main" to ("main" to "main → main"),
            "- 调用: loop" to ("loop" to "main → loop → main"),
            "- 调用: broken" to ("broken" to "单引号"),
            "- 调用: bad" to ("bad" to "从“?”开始"),
            "- 调用: good\n    参数: {c: 1}" to ("main" to "没有参数“c”"),
            "- 调用: good\n    参数: {a: z}" to ("main" to "不能是“z”"),
            "- 调用: good\n    参数: {b: z}" to ("main" to "不能是“z”"),
        )
        for ((step, expected) in cases) {
            val error = assertThrows(step, FlowProgram.Error::class.java) { compile("步骤:\n  - 停止\n  $step", others) }
            assertEquals("$step → ${error.message}", expected.first, error.file)
            assertTrue("$step → ${error.message}", error.line >= 2 && expected.second in error.message!!)
        }
        assertThrows(FlowProgram.Error::class.java) { compile("步骤: []") }
    }

    @Test fun nothingGoesOnForever() {
        val flow = "时限: 3\n步骤:\n  - 重复: 100\n    步骤:\n      - 重复: 100\n        步骤:\n          - 点击: '#a'"
        val error = assertThrows(FlowProgram.Stopped::class.java) { run(flow) }
        assertTrue("900 步" in error.message!!)
    }

    private companion object {
        /** Somebody that can be attacked in the window of a city. */
        const val GARRISON = ".MemberListLite_CLIP > #attack1_trBtn:clickable"
    }
}
