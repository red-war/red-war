package com.redwar.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FlowYamlTest {
    private fun errorOf(text: String) = assertThrows(text, FlowYaml.Error::class.java) { FlowYaml.read(text) }

    @Test fun everyActionAndCondition() {
        val text = """
            # 给别人看的话
            说明: 各种步骤
            起点: 基地
            参数:
              开关一: 开
              次数: 3
              名字: '3'
              颜色: [红, 蓝]
              # 会花东西
              改装:
                默认: 关
                消耗: 文献
                说明: 每天一次
                参数:
                  坦克:
                    选项: {天启: 1, T系列: 3}
                    默认: T系列
                  数量:
                    默认: 2
                    最小: 1
                    最大: 9
              一组:
                参数:
                  里面: 关
              宝箱:
                物品: '110018 战略自选宝箱'
                说明: 要打开的
              别的:
                物品: ''
            步骤:
              - 说明: 打开中心
                打开: '#bHero'
                出现: '#optPanel0 > [text="a: 1 #2"]'
                重试: 2
                超时: 0.5
                失败: 跳过
              # 轮流
              - 领取:
                  - '#a'
                  - '#b:not(:gray)'
                剩余次数: '#n'
                次数格式: '次数\D*(\d+)'
                最多: ${'$'}{次数}
              - 领取: '#c'
                逐个: 是
                直到:
                  任一:
                    - 游戏提示: 成功
                    - 没有: '#c'
                    - 变化: '#n'
                    - 减少: '.Tank'
                      属性: _stored
                没有时: 今天没有了
              - 关闭窗口
              - 说明: 回到基地
                关闭窗口:
              - 如果:
                  全部:
                    - ${'$'}开关一
                    - 上一步成功
                    - 不是: 预览
                    - 不是:
                        有: '#it''s'
                    - ${'$'}次数 >= 2
                那么: []
                否则:
                  - 重复: 3
                    步骤:
                      - 停顿: 1.5
                      - 跳出
              - 当:
                  有: '#d'
                最多: 5
                步骤:
                  - 点击: '#d'
              - 遍历:
                  级别: {初级: 0, 高级: 2}
                步骤:
                  - 说明: ${'$'}{级别}
                    点击: '#lite${'$'}{级别}'
              - 遍历:
                  位置: 0..${'$'}{次数}
                步骤:
                  - 等待: '#w${'$'}{位置}'
              - 移到画面: '.house'
              - 等消失: '#x'
              - 定位: 'NPC攻击按钮(34)'
              - 读取: '#t'
                存为: 数
                格式: '(\d+)'
              - 调用: 内置流程/每日签到
                参数:
                  改装.坦克: 天启
              - 提示: '读到: ${'$'}{数}'
              - 停止: 做完了
              - 停止
            # 结尾
        """.trimIndent() + "\n"
        assertEquals(text, FlowYaml.write(FlowYaml.read(text)))
    }

    @Test fun otherWaysToWriteTheSame() {
        val flow = FlowYaml.read("""
            步骤:
            - {点击: '#a', 说明: "先点\n再说"}
            - 领取: ['#a']   # 只有一个
              逐个: false
            参数: {a: true, b: Off, c: 是, d: [x], "e": "x"}
        """.trimIndent())
        assertEquals(listOf("开", "关", "开", "x", "x"), flow.params.map { it.default })
        assertEquals("先点\n再说", flow.steps[0].title)
        assertEquals("#a", flow.steps[1].text())
        assertNull(flow.steps[1].text("逐个"))
        assertEquals(listOf(" 只有一个"), flow.steps[1].comments)
        val text = FlowYaml.write(flow)
        assertTrue(text, "说明: \"先点\\n再说\"" in text && "起点: 当前画面" in text && "e: 'x'" in text)
        assertEquals(text, FlowYaml.write(FlowYaml.read(text)))
        assertEquals("起点: 当前画面\n步骤: []\n", FlowYaml.write(FlowYaml.read("")))
    }

    @Test fun commentsStayWithTheirStep() {
        val flow = FlowYaml.read("""
            步骤:
              # 一
              - 如果: ${'$'}a   # 二
                # 三
                那么:
                  # 四
                  - 点击: '#a'  # 五
                  # 六
                否则:
                  - 点击: '#b'
              # 七
              - 停止
        """.trimIndent())
        val (first, second) = flow.steps
        assertEquals(listOf(" 一", " 二", " 三", " 六"), first.comments)
        assertEquals(listOf(" 四", " 五"), first.blocks["那么"]!!.single().comments)
        assertEquals(listOf(" 七"), second.comments)
    }

    @Test fun textsThatNeedQuotes() {
        val texts = listOf("a: b", "a #b", "- a", "#a", "*a", "&a", "'a'", "\"a\"", "a'b", " a", "a ", "a:", "[a]", "{a}", "@a", "%", "!", "a\tb", "a\\b", "一：二", "是", "null", "\u2028", "~")
        for (text in texts) {
            val flow = Flow(about = text, params = mutableListOf(Param("p", Param.Type.TEXT, text)))
            flow.steps += Step(Action.CLICK, mutableMapOf("点击" to "[text=\"${text.trim()}\"]", "说明" to text))
            flow.steps += Step(Action.EACH, mutableMapOf("遍历" to Loop("n", mapOf("x$text" to text))))
            val copy = FlowYaml.read(FlowYaml.write(flow))
            assertEquals(text, copy.about)
            assertEquals(text, copy.params.single().default)
            assertEquals(Param.Type.TEXT, copy.params.single().type)
            assertEquals(flow.steps[0].values, copy.steps[0].values)
            assertEquals(mapOf("x$text" to text), copy.steps[1].loop()!!.items)
        }
    }

    @Test fun mistakesAreExplained() {
        val cases = listOf(
            "步骤:\n  - 点击: #bHero" to (2 to "'#bHero'"),
            "步骤:\n  - 点击: [_id=task]" to (2 to "单引号"),
            "步骤:\n  - 点击: [_id=task] #a" to (2 to "单引号"),
            "步骤:\n  - 领取: [_id=task]" to (2 to "单引号"),
            "步骤:\n  - 点击: *:has(#a)" to (2 to "单引号"),
            "步骤:\n  - 点击: '#a\n  - 停止" to (2 to "引号没有成对"),
            "步骤:\n  - 点击: \"a\\d\"" to (2 to "单引号"),
            "步骤:\n  - 点击: '#a'\n   超时: 1" to (3 to "缩进"),
            "步骤:\n\t- 停止" to (2 to "Tab"),
            "步骤:\n  - 点击：'#a'" to (2 to "英文冒号"),
            "步骤:\n  - 点击:'#a'" to (2 to "空格"),
            "步骤:\n  - 点一下: '#a'" to (2 to "不认识"),
            "步骤:\n  - 点击: '#a'\n    领取: '#b'" to (2 to "一件事"),
            "步骤:\n  - 点击" to (2 to "缺少内容"),
            "步骤:\n  - 打开: '#a'" to (2 to "出现"),
            "步骤:\n  - 点击: '#a'\n    最多: 3" to (3 to "没有“最多”"),
            "步骤:\n  - 停顿: 90" to (2 to "0.1 到 60"),
            "步骤:\n  - 重复: 三" to (2 to "数字"),
            "步骤:\n  - 点击: '#a'\n    失败: 算了" to (3 to "停止、跳过、继续"),
            "步骤:\n  - 如果: '#a'" to (2 to "有: '选择器'"),
            "步骤:\n  - 如果:\n      有: '#a'\n      没有: '#b'" to (3 to "全部"),
            "步骤:\n  - 如果:\n      存在: '#a'" to (3 to "没有“存在”"),
            "步骤:\n  - 读取: '#a'\n    存为: x y" to (3 to "名字"),
            "步骤:\n  - 读取: '#a'\n    存为: x\n    格式: '('" to (4 to "正则"),
            "步骤:\n  - 遍历: [1, 2]" to (2 to "名称"),
            "步骤:\n  - 遍历:\n      x: abc" to (3 to "0..3"),
            "步骤:\n  点击: '#a'" to (2 to "列表"),
            "步骤: []\n步骤: []" to (2 to "两次"),
            "步聚: []" to (1 to "不认识“步聚”"),
            "起点: 世界" to (1 to "基地"),
            "参数:\n  a b: 开" to (2 to "参数名"),
            "参数:\n  a:\n    选项: [x, y]\n    默认: z" to (4 to "不在选项里"),
            "参数:\n  a:\n    默认: 10\n    最大: 9" to (3 to "之间"),
            "参数:\n  a:\n    说明: x" to (3 to "默认"),
            "参数:\n  a:\n    缺省: x" to (3 to "没有“缺省”"),
            "a: &x 1\nb: *x" to (1 to "单引号"),
            "a: 1\n---\nb: 2" to (2 to "---"),
            "x".repeat(70_000) to (1 to "64 KB"),
            "[".repeat(5_000) to (1 to "嵌套"),
            "步骤:\n" + "  - 停止\n".repeat(501) to (502 to "500"),
        )
        for ((text, expected) in cases) {
            val error = errorOf(text)
            assertEquals("${text.take(80)} → ${error.message}", expected.first, error.line)
            assertTrue("${text.take(80)} → ${error.message}", expected.second in error.reason)
        }
    }

    @Test fun presets() {
        val text = """
            流程:
              - 流程: 内置流程/每日签到
              - 流程: 我的/挖矿
                启用: 否
                参数:
                  改装: 开
                  改装.坦克: 天启
        """.trimIndent() + "\n"
        val preset = FlowYaml.readPreset(text)
        assertEquals(listOf(true, false), preset.items.map { it.isOn })
        assertEquals("天启", preset.items[1].args["改装.坦克"])
        assertEquals(text, FlowYaml.write(preset))
        assertEquals("流程: []\n", FlowYaml.write(FlowYaml.readPreset("")))
        assertEquals("a/b", FlowYaml.readPreset("流程: [a/b]").items.single().flow)
    }
}
