package com.redwar.core

import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.api.lowlevel.Compose
import org.snakeyaml.engine.v2.api.lowlevel.Parse
import org.snakeyaml.engine.v2.comments.CommentLine
import org.snakeyaml.engine.v2.comments.CommentType
import org.snakeyaml.engine.v2.common.FlowStyle
import org.snakeyaml.engine.v2.common.ScalarStyle
import org.snakeyaml.engine.v2.events.AliasEvent
import org.snakeyaml.engine.v2.events.CollectionEndEvent
import org.snakeyaml.engine.v2.events.CollectionStartEvent
import org.snakeyaml.engine.v2.events.Event
import org.snakeyaml.engine.v2.events.NodeEvent
import org.snakeyaml.engine.v2.events.ScalarEvent
import org.snakeyaml.engine.v2.exceptions.MarkedYamlEngineException
import org.snakeyaml.engine.v2.exceptions.YamlEngineException
import org.snakeyaml.engine.v2.nodes.MappingNode
import org.snakeyaml.engine.v2.nodes.Node
import org.snakeyaml.engine.v2.nodes.NodeTuple
import org.snakeyaml.engine.v2.nodes.ScalarNode
import org.snakeyaml.engine.v2.nodes.SequenceNode

/**
 * Turns flows and presets into text and back. The text is YAML, so other programs can handle it as well. This is what a flow looks
 * like:
 *
 * ```yaml
 * 说明: 用完免费的将领抽奖
 * 起点: 基地
 * 参数:
 *   免费抽奖: 开
 *   坦克改装:
 *     默认: 关
 *     消耗: 改装文献
 *     参数:
 *       坦克:
 *         选项: {天启: 1, 猛犸: 2}
 * 步骤:
 *   - 说明: 打开将领中心
 *     打开: '#bAdmiral'
 *     出现: '#optPanel0 #explore_trBtn'
 *   - 如果: $免费抽奖
 *     那么:
 *       - 说明: 低级将领抽奖
 *         领取: '#optPanel0 > #lite0 > #explore_trBtn'
 *         剩余次数: '#optPanel0 > #lite0 > #leftCount_tf'
 * ```
 *
 * See [Action] for the steps, [Condition.Type] for the conditions and [GameFunction] for what is a part of the app. What was written by
 * hand gets the usual order and indentation once it's changed in the app, but comments stay with the step or parameter that they are
 * about.
 */
object FlowYaml {
    class Error(val line: Int, val reason: String) : Exception("第 $line 行：$reason")

    const val MAX_SIZE = 64 * 1024
    private const val MAX_STEPS = 500
    private const val MAX_DEPTH = 40
    private const val BASE = "基地"
    private const val ANYWHERE = "当前画面"
    private val SETTINGS = LoadSettings.builder().setParseComments(true).build()

    fun read(text: String): Flow = Reader().readFlow(parse(text))
    fun readPreset(text: String): Preset = Reader().readPreset(parse(text))
    fun write(flow: Flow): String = Writer().apply { write(flow) }.toString()
    fun write(preset: Preset): String = Writer().apply { write(preset) }.toString()

    /** Reading what has been written is the simplest way to copy a step with everything in it. */
    fun copyOf(step: Step) = read(write(Flow(steps = mutableListOf(step)))).steps.single()

    private val Node.line get() = startMark.map { it.line + 1 }.orElse(1)

    private fun parse(text: String): Node? {
        if (text.toByteArray().size > MAX_SIZE) throw Error(1, "文件不能超过 ${MAX_SIZE / 1024} KB")
        try {
            // Not recursive, unlike everything that comes after it
            var depth = 0
            for (event in Parse(SETTINGS).parseString(text)) {
                fun fail(reason: String): Nothing = throw Error(event.startMark.map { it.line + 1 }.orElse(1), reason)
                if (event is CollectionStartEvent && ++depth > MAX_DEPTH) fail("嵌套太深")
                if (event is CollectionEndEvent) depth--
                if (event is AliasEvent || hasExtras(event)) fail("以 *、& 或 ! 开头的内容要用单引号括起来")
            }
            return Compose(SETTINGS).composeString(text).orElse(null)
        } catch (e: MarkedYamlEngineException) {
            val isInQuotes = e.context?.contains("quoted scalar") == true
            val mark = if (isInQuotes && e.contextMark.isPresent) e.contextMark else e.problemMark
            throw Error(mark.map { it.line + 1 }.orElse(1), explain(e.problem.orEmpty(), isInQuotes))
        } catch (e: YamlEngineException) {
            throw Error(1, "不是能识别的文本：${e.message?.lineSequence()?.first()}")
        }
    }

    private fun hasExtras(event: Event) = event is NodeEvent && event.anchor.isPresent ||
        event is ScalarEvent && event.tag.isPresent || event is CollectionStartEvent && event.tag.isPresent

    private fun explain(problem: String, isInQuotes: Boolean) = when {
        "escape character" in problem -> "双引号里的 \\ 有特殊含义，请改用单引号"
        isInQuotes -> "引号没有成对"
        "TAB" in problem -> "缩进请用空格，不要用 Tab"
        "alias" in problem || "cannot start any token" in problem || "anchor" in problem || "tag" in problem -> QUOTES
        "mapping values are not allowed" in problem -> "冒号的位置不对。如果内容里有冒号，请用单引号括起来"
        "another document" in problem -> "一个文件里只能有一个流程，请去掉 ---"
        "expected '<document start>'" in problem -> "这一行或者上一行不是流程的内容。写给人看的话要以 # 开头"
        "expected <block end>" in problem || "could not find expected ':'" in problem -> "缩进没有对齐，或者少了冒号"
        "expected ',' or" in problem -> "括号没有成对。如果这是选择器，请用单引号括起来"
        else -> "格式不对（$problem）"
    }

    private const val QUOTES = "这里要用单引号括起来，例如 '[_id=task]'"

    private class Entry(val key: String, val keyNode: Node, val value: Node)

    private class Reader {
        private var stepCount = 0

        private fun fail(node: Node, reason: String): Nothing = throw Error(node.line, reason)

        private fun entries(node: Node, what: String): List<Entry> {
            if (node is ScalarNode && node.value.isEmpty()) return emptyList()
            if (node is ScalarNode && Regex("""^\S+[:：]""").containsMatchIn(node.value)) fail(node, "冒号要用英文的，后面还要有一个空格")
            if (node !is MappingNode) fail(node, "“$what”要写成“名称: 内容”的样子")
            val keys = mutableSetOf<String>()
            return node.value.map { (keyNode, value) ->
                val key = (keyNode as? ScalarNode)?.value ?: fail(keyNode, "冒号前面只能是名称")
                if (!keys.add(key)) fail(keyNode, "“$key”写了两次")
                Entry(key, keyNode, value)
            }
        }

        private operator fun NodeTuple.component1() = keyNode
        private operator fun NodeTuple.component2() = valueNode

        private fun items(node: Node, what: String): List<Node> {
            if (node is ScalarNode && node.value.isEmpty()) return emptyList()
            return (node as? SequenceNode ?: fail(node, "“$what”要写成列表，每一项以“- ”开头")).value
        }

        private fun text(node: Node): String {
            if (node is ScalarNode) {
                // The rest of the line is a comment then
                val hidden = node.inLineComments.orEmpty().firstOrNull()?.value
                if (node.value.isEmpty() && node.scalarStyle == ScalarStyle.PLAIN && hidden != null && !hidden.startsWith(" ")) {
                    fail(node, "以 # 开头的内容要用单引号括起来，例如 '#$hidden'")
                }
                return node.value
            }
            fail(node, QUOTES)
        }

        private fun notEmpty(node: Node, what: String) = text(node).trim().ifEmpty { fail(node, "“$what”后面缺少内容") }

        private fun textOf(lines: List<CommentLine>?) =
            lines.orEmpty().filter { it.commentType != CommentType.BLANK_LINE }.map { it.value.trimEnd() }

        /** What has been written next to a node and everything in it, apart from the steps in there. */
        private fun commentsOf(node: Node): List<String> {
            val inside = when (node) {
                is MappingNode -> node.value.flatMap { (key, value) ->
                    val hasSteps = key is ScalarNode && key.value in STEP_KEYS && value is SequenceNode && value.value.any(::isStep)
                    commentsOf(key) + if (hasSteps) ownComments(value) else commentsOf(value)
                }
                is SequenceNode -> node.value.flatMap(::commentsOf)
                else -> emptyList()
            }
            return textOf(node.blockComments) + inside + textOf(node.inLineComments) + textOf(node.endComments)
        }

        private fun ownComments(node: Node) = textOf(node.blockComments) + textOf(node.inLineComments) + textOf(node.endComments)

        private fun isStep(node: Node) = when (node) {
            is ScalarNode -> Action.of(node.value) != null
            is MappingNode -> node.value.any { (key) -> key is ScalarNode && Action.of(key.value) != null }
            else -> false
        }

        fun readFlow(root: Node?): Flow {
            if (root == null) return Flow()
            var about = ""
            var isForBase = false
            var maxTime = Flow.USUAL_TIME
            var params = mutableListOf<Param>()
            var steps = mutableListOf<Step>()
            val comments = mutableListOf<String>()
            comments += textOf(root.blockComments)
            for (entry in entries(root, "流程")) {
                comments += textOf(entry.keyNode.blockComments) + ownComments(entry.value)
                when (entry.key) {
                    "说明" -> about = text(entry.value)
                    "起点" -> isForBase = when (text(entry.value)) {
                        BASE -> true
                        ANYWHERE -> false
                        else -> fail(entry.value, "起点只能是“$BASE”或“$ANYWHERE”")
                    }
                    "时限" -> maxTime = text(entry.value).toIntOrNull()?.takeIf { it in 1..Flow.MAX_TIME }
                        ?: fail(entry.value, "“时限”要写 1 到 ${Flow.MAX_TIME} 之间的整数，单位是分钟")
                    "参数" -> params = readParams(entry.value)
                    "步骤" -> steps = readSteps(entry.value)
                    else -> fail(entry.keyNode, "不认识“${entry.key}”，最外层可以写：说明、起点、时限、参数、步骤")
                }
            }
            return Flow(about, isForBase, maxTime, params, steps, comments, textOf(root.endComments))
        }

        private fun readParams(node: Node): MutableList<Param> = entries(node, "参数").mapTo(mutableListOf()) { entry ->
            if (!Param.NAME.matches(entry.key)) fail(entry.keyNode, "参数名“${entry.key}”只能有文字、数字和下划线，最多 24 个字")
            readParam(entry.key, entry.value, commentsOf(entry.keyNode))
        }

        private fun readParam(name: String, node: Node, comments: List<String>): Param {
            if (node is SequenceNode) {
                val options = readOptions(node)
                return Param(name, Param.Type.CHOICE, options.keys.first(), options, comments = comments + commentsOf(node))
            }
            if (node is ScalarNode) {
                val (type, default) = readDefault(node)
                return Param(name, type, default, comments = comments + commentsOf(node))
            }
            val entries = entries(node, "参数").associateBy { it.key }
            entries.values.find { it.key !in PARAM_KEYS }?.let {
                fail(it.keyNode, "参数里没有“${it.key}”这一项，可以写：${PARAM_KEYS.joinToString("、")}")
            }
            fun number(key: String) = entries[key]?.let { text(it.value).toIntOrNull() ?: fail(it.value, "“$key”要写整数") }
            val min = number("最小")
            val max = number("最大")
            if (min != null && max != null && min > max) fail(node, "“最小”比“最大”还大")
            val several = entries["多选"]
            if (several != null && "选项" in entries) fail(several.keyNode, "“多选”和“选项”只能写一个")
            val options = (several ?: entries["选项"])?.let { readOptions(it.value) }
            val default = entries["默认"]?.value
            val item = entries["物品"]?.let { entry ->
                if (entries.keys.any { it in listOf("默认", "选项", "多选", "最小", "最大") }) fail(entry.keyNode, "写了“物品”，就不能再写默认、选项或大小")
                text(entry.value).trim().also {
                    if (it.isNotEmpty() && Param.itemNumber(it) == null) fail(entry.value, "“物品”要写编号，后面可以加名称，例如 110018 战略自选宝箱")
                }
            }
            if (several != null) {
                options!!.keys.find { Param.SEPARATOR in it }?.let { fail(several.value, "多选的选项“$it”里不能有“${Param.SEPARATOR}”") }
            }
            val (type, value) = when {
                several != null -> Param.Type.CHOICES to Param.join(default?.let(::readNames) ?: options!!.keys)
                options != null -> Param.Type.CHOICE to (default?.let(::text) ?: options.keys.first())
                item != null -> Param.Type.ITEM to item
                default != null -> readDefault(default)
                min != null || max != null -> Param.Type.NUMBER to "${min ?: max}"
                "参数" in entries -> Param.Type.GROUP to ""
                else -> fail(node, "参数“$name”缺少“默认”")
            }
            if (options != null) {
                val names = if (several != null) Param.namesIn(value) else listOf(value)
                names.find { it !in options }?.let { fail(default!!, "默认的“$it”不在选项里") }
            }
            val parts = entries["参数"]?.let { readParams(it.value) } ?: mutableListOf()
            // The parts have their own ones
            val own = entries.values.flatMap { commentsOf(it.keyNode) + if (it.key == "参数") emptyList() else commentsOf(it.value) }
            val param = Param(
                name, type, value, options.orEmpty(), min, max, entries["消耗"]?.let { text(it.value) }.orEmpty(),
                entries["说明"]?.let { text(it.value) }.orEmpty(), parts, comments + own,
            )
            val isOutside = value.toIntOrNull()?.let { it < (min ?: it) || it > (max ?: it) } == true
            if (type == Param.Type.NUMBER && param.accept(value) != value || isOutside) {
                fail(default ?: node, "默认值要在“最小”和“最大”之间")
            }
            return param
        }

        /** Either a list, or what [Param.join] makes of it. */
        private fun readNames(node: Node) = if (node is SequenceNode) node.value.map(::text) else Param.namesIn(text(node))

        /** The kind of a parameter follows from its default. With quotes, it's always a text. */
        private fun readDefault(node: Node): Pair<Param.Type, String> {
            val text = text(node)
            return when {
                (node as ScalarNode).scalarStyle != ScalarStyle.PLAIN -> Param.Type.TEXT to text
                Param.isOn(text) != null -> Param.Type.SWITCH to if (Param.isOn(text)!!) Param.ON else Param.OFF
                text.toIntOrNull() != null -> Param.Type.NUMBER to "${text.toInt()}"
                else -> Param.Type.TEXT to text
            }
        }

        /** Things to choose from, either with their names alone, or along with what stands for them in selectors. */
        private fun readOptions(node: Node): Map<String, String> {
            val options = if (node is SequenceNode) {
                node.value.map(::text).also { if (it.toSet().size < it.size) fail(node, "选项重复了") }.associateWith { it }
            } else {
                entries(node, "选项").associate { it.key to text(it.value) }
            }
            if (options.isEmpty() || options.keys.any(String::isBlank)) fail(node, "至少要有一个选项")
            return options
        }

        private fun readSteps(node: Node): MutableList<Step> = items(node, "步骤").mapTo(mutableListOf(), ::readStep)

        private fun readStep(node: Node): Step {
            if (++stepCount > MAX_STEPS) fail(node, "一个流程最多 $MAX_STEPS 步")
            if (node is ScalarNode) {
                val word = node.value.trim()
                val action = Action.of(word)
                if (action != null && !action.main.isRequired) return Step(action, line = node.line, comments = commentsOf(node))
                val start = Action.entries.find { word.startsWith(it.word) }?.word
                fail(node, when {
                    action != null -> "“$word”后面缺少内容"
                    start != null && word.drop(start.length).trimStart().firstOrNull() in listOf(':', '：') ->
                        "“$start”后面要用英文冒号，再加一个空格"
                    else -> "不认识这一步“${word.take(20)}”"
                })
            }
            val entries = entries(node, "步骤")
            val actions = entries.filter { Action.of(it.key) != null }
            val main = actions.singleOrNull() ?: fail(node, when {
                actions.isNotEmpty() -> "一步只能做一件事，这里有：${actions.joinToString("、") { it.key }}"
                else -> "不认识这一步，可以写：${Action.entries.joinToString("、") { it.word }}"
            })
            val action = Action.of(main.key)!!
            val values = mutableMapOf<String, Any>()
            for (entry in entries) {
                val field = action.field(entry.key)
                    ?: fail(entry.keyNode, "“${action.word}”没有“${entry.key}”这一项，可以写：${action.fields.joinToString("、") { it.key }}")
                read(field, entry.value)?.let { values[field.key] = it }
            }
            action.fields.find { it.isRequired && it.key !in values }?.let { fail(main.keyNode, "“${action.word}”还缺少“${it.key}”") }
            return Step(action, values, main.keyNode.line, commentsOf(node))
        }

        private fun read(field: Field, node: Node): Any? = when (field.kind) {
            Kind.NONE -> if (text(node).isEmpty()) null else fail(node, "“${field.key}”后面不用写内容")
            Kind.TEXT -> text(node).ifEmpty { if (field.isRequired) fail(node, "“${field.key}”后面缺少内容") else null }
            Kind.SELECTOR -> notEmpty(node, field.key)
            Kind.SELECTORS -> if (node is SequenceNode) readSelectors(node, field) else notEmpty(node, field.key)
            Kind.CONDITION -> readCondition(node)
            Kind.NUMBER -> readNumber(node, field)
            Kind.FLAG -> if (Param.isOn(text(node)) ?: fail(node, "“${field.key}”只能是“是”或“否”")) "是" else null
            Kind.PATTERN -> notEmpty(node, field.key).also {
                try {
                    Regex(it)
                } catch (e: IllegalArgumentException) {
                    fail(node, "“${field.key}”不是正确的正则表达式")
                }
            }
            Kind.NAME -> readName(node, field.key)
            Kind.LOOP -> readLoop(node)
            Kind.FLOW, Kind.FUNCTION -> notEmpty(node, field.key)
            Kind.ARGUMENTS -> readArguments(node)
            Kind.FAILURE -> text(node).also { word ->
                if (Failure.entries.none { it.word == word }) fail(node, "“${field.key}”只能是：${Failure.entries.joinToString("、") { it.word }}")
            }
            Kind.STEPS -> readSteps(node)
        }

        private fun readSelectors(node: SequenceNode, field: Field): Any {
            val isBare = node.flowStyle == FlowStyle.FLOW && node.value.any { it is ScalarNode && it.scalarStyle == ScalarStyle.PLAIN }
            if (isBare || node.value.isEmpty()) fail(node, QUOTES)
            return node.value.map { notEmpty(it, field.key) }.let { it.singleOrNull() ?: it }
        }

        private fun readNumber(node: Node, field: Field): String {
            val text = notEmpty(node, field.key)
            if ("\${" in text) return text
            val range = field.range
            if (text.toDoubleOrNull()?.let { it in range } != true) {
                fail(node, "“${field.key}”要写 ${range.start.short()} 到 ${range.endInclusive.short()} 之间的数字")
            }
            return text
        }

        private fun readName(node: Node, what: String) = text(node).also {
            if (!Param.NAME.matches(it)) fail(node, "“$what”的名字只能有文字、数字和下划线，最多 24 个字")
        }

        private fun readLoop(node: Node): Loop {
            val entry = entries(node, "遍历").singleOrNull() ?: fail(node, "“遍历”下面要写一个名字和它的内容，例如“位置: 0..3”")
            if (!Param.NAME.matches(entry.key)) fail(entry.keyNode, "名字只能有文字、数字和下划线，最多 24 个字")
            if (entry.value !is ScalarNode) return Loop(entry.key, readOptions(entry.value))
            val range = text(entry.value).trim()
            if (!Loop.isRange(range)) fail(entry.value, "这里要写范围（如 0..3）、列表（如 [甲, 乙]），或者多选的参数（如 \$名字）")
            return Loop(entry.key, range = range)
        }

        private fun readArguments(node: Node) = entries(node, "参数").associate { it.key to text(it.value) }

        private fun readCondition(node: Node): Condition {
            if (node is ScalarNode) {
                val text = notEmpty(node, "条件")
                Condition.Type.entries.find { it.kind == Kind.NONE && it.word == text }?.let { return Condition(it) }
                val isValue = Regex("""\$[\p{L}\p{N}_.]+""").matches(text) || Condition.COMPARISON.matches(text) && "$" in text
                if (!isValue) fail(node, "看不懂条件“${text.take(30)}”。要判断画面上有没有某样东西，请另起一行写“有: '选择器'”")
                return Condition(Condition.Type.VALUE, text)
            }
            val entries = entries(node, "条件")
            val main = entries.filter { it.key != Condition.KEY }.singleOrNull()
                ?: fail(node, "这里只能写一个条件，几个条件请放在“全部”或“任一”下面")
            val words = Condition.Type.entries.filter { it.kind != Kind.NONE && it != Condition.Type.VALUE }
            val type = words.find { it.word == main.key }
                ?: fail(main.keyNode, "没有“${main.key}”这种条件，可以写：${words.joinToString("、") { it.word }}")
            val key = entries.find { it.key == Condition.KEY }?.let {
                if (type != Condition.Type.CHANGED && type != Condition.Type.LESS) fail(it.keyNode, "“${type.word}”不能写“${it.key}”")
                notEmpty(it.value, it.key)
            }
            return when (type) {
                Condition.Type.ALL, Condition.Type.ANY -> {
                    val parts = items(main.value, type.word).map(::readCondition).ifEmpty { fail(main.value, "“${type.word}”下面还没有条件") }
                    Condition(type, parts = parts)
                }
                Condition.Type.NOT -> Condition(type, parts = listOf(readCondition(main.value)))
                else -> Condition(type, notEmpty(main.value, type.word), key.orEmpty())
            }
        }

        fun readPreset(root: Node?): Preset {
            val entries = root?.let { entries(it, "预设") }.orEmpty()
            entries.find { it.key != "流程" }?.let { fail(it.keyNode, "不认识“${it.key}”，预设里只有“流程”") }
            val items = entries.firstOrNull()?.let { items(it.value, "流程") }.orEmpty()
            return Preset(items.mapTo(mutableListOf()) { node ->
                if (node is ScalarNode) return@mapTo Preset.Item(notEmpty(node, "流程"))
                val item = entries(node, "流程").associateBy { it.key }
                item.values.find { it.key !in PRESET_KEYS }?.let {
                    fail(it.keyNode, "不认识“${it.key}”，可以写：${PRESET_KEYS.joinToString("、")}")
                }
                val flow = item["流程"] ?: fail(node, "缺少“流程”")
                val isOn = item["启用"]?.let { Param.isOn(text(it.value)) } ?: true
                Preset.Item(notEmpty(flow.value, "流程"), isOn, item["参数"]?.let { readArguments(it.value) }.orEmpty().toMutableMap())
            })
        }
    }

    private class Writer {
        private val out = StringBuilder()

        /** Whether the next line is the first one of an item in a list. */
        private var isItem = false

        override fun toString() = "$out"

        private fun line(indent: Int, text: String) {
            out.append(" ".repeat(if (isItem) indent - 2 else indent)).append(if (isItem) "- " else "").append(text).append('\n')
            isItem = false
        }

        private fun comments(lines: List<String>, indent: Int) = lines.forEach { line(indent, "#$it") }

        fun write(flow: Flow) {
            comments(flow.comments, 0)
            if (flow.about.isNotEmpty()) line(0, "说明: ${plain(flow.about)}")
            line(0, "起点: ${if (flow.isForBase) BASE else ANYWHERE}")
            if (flow.maxTime != Flow.USUAL_TIME) line(0, "时限: ${flow.maxTime}")
            if (flow.params.isNotEmpty()) {
                line(0, "参数:")
                write(flow.params, 2)
            }
            write("步骤", flow.steps, 0)
            comments(flow.lastComments, 0)
        }

        private fun write(params: List<Param>, indent: Int) {
            for (param in params) {
                comments(param.comments, indent)
                val isChoice = param.type == Param.Type.CHOICE
                val isChoices = param.type == Param.Type.CHOICES
                val isGroup = param.type == Param.Type.GROUP
                val isItem = param.type == Param.Type.ITEM
                val isUsual = isChoice && param.default == param.options.keys.first() || isChoices && param.default == Param.join(param.options.keys)
                val default = when (param.type) {
                    Param.Type.TEXT, Param.Type.ITEM -> quoted(param.default)
                    Param.Type.CHOICES -> list(Param.namesIn(param.default).associateWith { it })
                    else -> plain(param.default)
                }
                val hasOwnValues = param.options.any { (name, value) -> name != value }
                val isSimple = param.min == null && param.max == null && param.cost.isEmpty() && param.about.isEmpty() && param.parts.isEmpty()
                if (isSimple && !isGroup && !isItem && !isChoices && (!isChoice || isUsual && !hasOwnValues)) {
                    line(indent, "${param.name}: ${if (isChoice) list(param.options) else default}")
                    continue
                }
                line(indent, "${param.name}:")
                if (isChoice || isChoices) line(indent + 2, "${if (isChoices) "多选" else "选项"}: ${list(param.options)}")
                if (!isGroup && !isUsual) line(indent + 2, "${if (isItem) "物品" else "默认"}: $default")
                param.min?.let { line(indent + 2, "最小: $it") }
                param.max?.let { line(indent + 2, "最大: $it") }
                if (param.cost.isNotEmpty()) line(indent + 2, "消耗: ${plain(param.cost)}")
                if (param.about.isNotEmpty()) line(indent + 2, "说明: ${plain(param.about)}")
                if (param.parts.isNotEmpty()) {
                    line(indent + 2, "参数:")
                    write(param.parts, indent + 4)
                } else if (isGroup) {
                    line(indent + 2, "参数: {}")
                }
            }
        }

        private fun write(key: String, steps: List<Step>, indent: Int) {
            if (steps.isEmpty()) return line(indent, "$key: []")
            line(indent, "$key:")
            for (step in steps) {
                comments(step.comments, indent + 2)
                isItem = true
                write(step, indent + 4)
            }
        }

        private fun write(step: Step, indent: Int) {
            val action = step.action
            val others = action.fields.filter { isWorthWriting(it, step.values[it.key]) }
            if (action.word !in step.values && others.isEmpty()) return line(indent, action.word)
            // What it's about comes first, like a headline
            val (title, rest) = others.partition { it.key == Step.TITLE }
            for (field in title + action.main + rest) write(field, step.values[field.key], indent)
        }

        private fun isWorthWriting(field: Field, value: Any?) = value != null && (field.key == "那么" || value != emptyList<Step>())

        private fun write(field: Field, value: Any?, indent: Int) {
            val key = field.key
            when (value) {
                null -> line(indent, "$key:")
                is Condition -> write(key, value, indent)
                is Loop -> {
                    line(indent, "$key:")
                    line(indent + 2, "${value.name}: ${value.range.ifEmpty { list(value.items) }}")
                }
                is Map<*, *> -> writeArguments(value, indent)
                is List<*> -> if (field.kind == Kind.STEPS) {
                    write(key, value.filterIsInstance<Step>(), indent)
                } else {
                    line(indent, "$key:")
                    value.forEach { line(indent + 2, "- ${quoted("$it")}") }
                }
                else -> {
                    val isCode = field.kind in listOf(Kind.SELECTOR, Kind.SELECTORS, Kind.PATTERN)
                    line(indent, "$key: ${if (isCode) quoted("$value") else plain("$value")}")
                }
            }
        }

        private fun writeArguments(arguments: Map<*, *>, indent: Int) {
            line(indent, "参数:" + if (arguments.isEmpty()) " {}" else "")
            for ((name, value) in arguments) line(indent + 2, "$name: ${plain("$value")}")
        }

        private fun write(key: String, condition: Condition, indent: Int) {
            shortFor(condition)?.let { return line(indent, "$key: $it") }
            line(indent, "$key:")
            write(condition, indent + 2)
        }

        private fun shortFor(condition: Condition) = when {
            condition.type == Condition.Type.VALUE -> plain(condition.text)
            condition.type.kind == Kind.NONE -> condition.type.word
            else -> null
        }

        private fun write(condition: Condition, indent: Int) {
            val word = condition.type.word
            when (condition.type) {
                Condition.Type.ALL, Condition.Type.ANY -> {
                    line(indent, "$word:")
                    for (part in condition.parts) {
                        isItem = true
                        shortFor(part)?.let { line(indent + 4, it) } ?: write(part, indent + 4)
                    }
                }
                Condition.Type.NOT -> write(word, condition.parts.single(), indent)
                Condition.Type.SAID -> line(indent, "$word: ${plain(condition.text)}")
                else -> line(indent, "$word: ${quoted(condition.text)}")
            }
            if (condition.key.isNotEmpty()) line(indent, "${Condition.KEY}: ${plain(condition.key)}")
        }

        fun write(preset: Preset) {
            if (preset.items.isEmpty()) return line(0, "流程: []")
            line(0, "流程:")
            for (item in preset.items) {
                isItem = true
                line(4, "流程: ${plain(item.flow)}")
                if (!item.isOn) line(4, "启用: 否")
                if (item.args.isNotEmpty()) writeArguments(item.args, 4)
            }
        }

        private fun list(items: Map<String, String>) = if (items.all { (name, value) -> name == value }) {
            items.keys.joinToString(prefix = "[", postfix = "]", transform = ::short)
        } else {
            items.entries.joinToString(prefix = "{", postfix = "}") { (name, value) -> "${short(name)}: ${short(value)}" }
        }

        /** Within brackets, more would have a meaning. */
        private fun short(text: String) = if (Regex("""[\p{L}\p{N}_.-]*[\p{L}\p{N}]""").matches(text)) text else quoted(text)

        private fun plain(text: String): String {
            val isPlain = text.firstOrNull()?.let { it.isLetterOrDigit() || it in "_$" || it > '\u00FF' } == true &&
                ": " !in text && " #" !in text && !text.endsWith(":") && text == text.trim() && text.none(::isUnusual)
            return if (isPlain) text else quoted(text)
        }

        private fun quoted(text: String): String {
            if (text.none(::isUnusual)) return "'${text.replace("'", "''")}'"
            val escaped = text.map {
                when {
                    it == '\n' -> "\\n"
                    it == '"' || it == '\\' -> "\\$it"
                    isUnusual(it) -> "\\u%04x".format(it.code)
                    else -> "$it"
                }
            }
            return escaped.joinToString("", "\"", "\"")
        }

        /** Whether it could end a line, can't be seen, or doesn't always get through when somebody sends the text, see [FlowText.clean]. */
        private fun isUnusual(c: Char) = c.isISOControl() || c in "\u00A0\u2060\uFEFF" || c in '\u2000'..'\u200F' || c in '\u2028'..'\u202F'
    }

    private fun Double.short() = if (this % 1 == 0.0) "${toInt()}" else "$this"

    private val PARAM_KEYS = listOf("默认", "选项", "多选", "物品", "最小", "最大", "消耗", "说明", "参数")
    private val PRESET_KEYS = listOf("流程", "启用", "参数")
    private val STEP_KEYS = Action.entries.flatMap { it.fields }.filter { it.kind == Kind.STEPS }.map { it.key }.toSet()
}
