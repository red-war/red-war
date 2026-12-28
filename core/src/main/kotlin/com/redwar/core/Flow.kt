package com.redwar.core

import com.redwar.core.Kind.*

/**
 * Something to do in the game, step by step. It's a text file, see [FlowYaml], that can be recorded, changed in the app or written by
 * hand.
 */
class Flow(
    var about: String = "",
    /** Whether it begins in the player's base with every window closed. Otherwise, it begins with whatever there is. */
    var isForBase: Boolean = false,
    /** After how many minutes to give up. */
    var maxTime: Int = USUAL_TIME,
    val params: MutableList<Param> = mutableListOf(),
    val steps: MutableList<Step> = mutableListOf(),
    /** What the file says to those who read it, at the beginning and at the end. */
    val comments: List<String> = emptyList(),
    val lastComments: List<String> = emptyList(),
) {
    /** All of the parameters with their paths, such as `坦克改装.坦克` for one within another, in the order that they are listed. */
    val paths: Map<String, Param>
        get() {
            val paths = LinkedHashMap<String, Param>()
            fun add(params: List<Param>, prefix: String) {
                for (param in params) {
                    paths[prefix + param.name] = param
                    add(param.parts, "$prefix${param.name}.")
                }
            }
            add(params, "")
            return paths
        }

    /** Every step, including those within others. */
    val allSteps: List<Step> get() = steps.flatMap(::flatten)

    private fun flatten(step: Step): List<Step> = listOf(step) + step.blocks.flatMap { (_, steps) -> steps.flatMap(::flatten) }

    /** Every list of steps: that of the flow itself, and those within others. */
    val blocks: List<MutableList<Step>> get() = listOf(steps) + allSteps.flatMap { it.blocks.values }
    fun blockOf(step: Step) = blocks.first { block -> block.any { it === step } }

    /** The step that a list is in, unless that's the flow itself. */
    fun ownerOf(block: List<Step>) = allSteps.find { step -> step.blocks.values.any { it === block } }

    /**
     * Whether a step can go into a list, before the one that is at this index now. It can't be within itself, and to be where it is already
     * isn't worth it.
     */
    fun canMove(step: Step, target: List<Step>, index: Int): Boolean {
        if (flatten(step).any { inner -> inner.blocks.values.any { it === target } }) return false
        val place = target.indexOfFirst { it === step }
        return place < 0 || index != place && index != place + 1
    }

    fun move(step: Step, target: MutableList<Step>, index: Int) {
        if (!canMove(step, target, index)) return
        val source = blockOf(step)
        val place = source.indexOfFirst { it === step }
        source.removeAt(place)
        target.add(if (source === target && place < index) index - 1 else index, step)
    }

    fun remove(step: Step) {
        blockOf(step).removeAll { it === step }
    }

    /** Finds a parameter in a text, either as `$name` or as `${name}`. It also finds those within it. */
    private fun useOf(path: String) = Regex("""(\$\{?\s*)${Regex.escape(path)}(?![\p{L}\p{N}_])""")

    /** The steps that depend on a parameter, or on one within it. */
    fun usesOf(path: String) = useOf(path).let { use -> allSteps.filter { step -> step.texts.any(use::containsMatchIn) } }

    /** Has the steps use the new path of a parameter. */
    fun renameUses(path: String, newPath: String) = useOf(path).let { use ->
        allSteps.forEach { step -> step.replaceTexts { text -> use.replace(text) { it.groupValues[1] + newPath } } }
    }

    companion object {
        const val USUAL_TIME = 10
        const val MAX_TIME = 300
    }
}

/** Something that can be chosen before a flow runs. */
class Param(
    var name: String,
    var type: Type,
    /** [ON] or [OFF] for a switch, and the name of an option for a choice. If there can be several of them, see [namesIn]. */
    var default: String = "",
    /** What there is to choose from, along with what that is called in selectors. */
    var options: Map<String, String> = emptyMap(),
    var min: Int? = null,
    var max: Int? = null,
    /** What it takes of the player's things. */
    var cost: String = "",
    var about: String = "",
    /** These have no effect as long as this one is off. */
    val parts: MutableList<Param> = mutableListOf(),
    val comments: List<String> = emptyList(),
) {
    enum class Type(val word: String) {
        SWITCH("开关"), CHOICE("多选一"), CHOICES("多选"), NUMBER("数字"), TEXT("文字"),

        /** Something that can be in the player's bag, see [itemNumber]. */
        ITEM("物品"),
        GROUP("分组"),
    }

    /** Returns the default if this isn't a possible value, for example because the flow has changed since it was chosen. */
    fun accept(value: String?): String = when (type) {
        Type.SWITCH -> value?.let(::isOn)?.let { if (it) ON else OFF }
        Type.CHOICE -> value?.takeIf { it in options }
        Type.CHOICES -> value?.let { names -> join(options.keys.intersect(namesIn(names).toSet())) }
        Type.NUMBER -> value?.replace(",", "")?.toIntOrNull()?.takeIf { it >= (min ?: it) && it <= (max ?: it) }?.toString()
        Type.TEXT -> value
        Type.ITEM -> value?.takeIf { it.isEmpty() || itemNumber(it) != null }
        Type.GROUP -> null
    } ?: default

    /** What could stand for it in a selector. */
    val example get() = if (type == Type.ITEM) itemNumber(default) ?: "1" else options[default] ?: options.values.firstOrNull() ?: default

    companion object {
        const val ON = "开"
        const val OFF = "关"

        /** Also understands what other files use for that. Returns null for anything else. */
        fun isOn(text: String) = when (text.lowercase()) {
            ON, "是", "true", "yes", "on" -> true
            OFF, "否", "false", "no", "off" -> false
            else -> null
        }

        /** The names of several options in one text. */
        fun namesIn(value: String) = value.split(SEPARATOR).map(String::trim).filter(String::isNotEmpty)
        fun join(names: Iterable<String>) = names.joinToString(SEPARATOR)
        const val SEPARATOR = "、"

        /** Such as `110018 战略自选宝箱`. The number is all that counts, and what comes after it only tells the player what that is. */
        private val ITEM = Regex("""(\d+)(?:\D.*)?""")
        fun itemNumber(text: String) = ITEM.matchEntire(text.trim())?.groupValues?.get(1)
        fun itemName(text: String) = itemNumber(text)?.let { text.trim().removePrefix(it).trim() }?.ifEmpty { null } ?: text

        /** Also for the other names in a flow. Between those of a [Flow.paths], there are dots. */
        val NAME = Regex("""[\p{L}\p{N}_]{1,24}""")
    }
}

/** What was chosen for the parameters of a flow. */
class Choices(flow: Flow, private val args: Map<String, String>) {
    private val params = flow.paths

    operator fun contains(path: String) = path in params

    /** For a choice, this is the name of the option. */
    operator fun get(path: String) = params.getValue(path).accept(args[path])

    /** The options that were chosen, along with what they are called in selectors. */
    fun optionsOf(path: String) = Param.namesIn(get(path)).associateWith { params.getValue(path).options.getValue(it) }
    fun canHaveSeveral(path: String) = params[path]?.type == Param.Type.CHOICES

    /** Whether everything that the parameter is within is on, so that it has an effect. */
    fun isActive(path: String): Boolean {
        val outer = path.substringBeforeLast('.', "")
        return outer.isEmpty() || isActive(outer) && (params.getValue(outer).type != Param.Type.SWITCH || get(outer) == Param.ON)
    }

    /** What stands for it in a selector. */
    fun valueOf(path: String) = when (params[path]?.type) {
        Param.Type.CHOICES -> optionsOf(path).values.joinToString(",")
        Param.Type.ITEM -> Param.itemNumber(get(path)).orEmpty()
        else -> get(path).let { params.getValue(path).options[it] ?: it }
    }
}

/** A part of a [Flow]. */
class Step(
    val action: Action,
    /** For the keys of the [Action]. What the values are depends on their [Kind]. */
    val values: MutableMap<String, Any> = mutableMapOf(),
    /** Where it is in the file, counted from 1. */
    val line: Int = 0,
    val comments: List<String> = emptyList(),
) {
    fun text(key: String = action.word) = values[key] as? String
    fun condition(key: String = action.word) = values[key] as? Condition
    fun loop() = values[action.word] as? Loop

    @Suppress("UNCHECKED_CAST")
    fun arguments(key: String) = values[key] as? Map<String, String> ?: emptyMap()

    /** One or more, for a [Kind.SELECTORS]. */
    fun selectors(): List<String> = when (val value = values[action.word]) {
        is List<*> -> value.filterIsInstance<String>()
        is String -> listOf(value)
        else -> emptyList()
    }

    /** The steps within this one, by the key that they are for. There's a list for each of them, even if that isn't in the file. */
    @Suppress("UNCHECKED_CAST")
    val blocks: Map<String, MutableList<Step>>
        get() = action.fields.filter { it.kind == STEPS }
            .associate { it.key to values.getOrPut(it.key) { mutableListOf<Step>() } as MutableList<Step> }

    /** Everything that's written in it, apart from the steps within. */
    val texts: List<String> get() = buildList { Step(action, values.toMutableMap()).replaceTexts { it.also(::add) } }

    fun replaceTexts(change: (String) -> String) {
        for (field in listOf(action.main) + action.fields) {
            if (field.kind == STEPS) continue
            values[field.key] = when (val value = values[field.key] ?: continue) {
                is String -> change(value)
                is Condition -> value.replaceTexts(change)
                is Loop -> Loop(value.name, value.items, change(value.range))
                is Map<*, *> -> value.mapValues { change("${it.value}") }
                is List<*> -> value.map { change("$it") }
                else -> value
            }
        }
    }

    /** What to do if it doesn't work. */
    val failure get() = Failure.entries.find { it.word == text(FAILED) } ?: action.failure

    /** What it's about, in the player's words if there are any. */
    val title get() = text(TITLE) ?: listOfNotNull(action.word, describe()).joinToString(" ")

    /** What the title says that it's about, if it was made by [nameAfter] or could just as well have been. */
    val target: String?
        get() {
            val title = text(TITLE) ?: return null
            val (before, after) = Action.entries.mapNotNull { it.naming }.find { (before, after) ->
                title.length >= before.length + after.length && title.startsWith(before) && title.endsWith(after)
            } ?: return null
            return title.removeSurrounding(before, after).ifEmpty { before }
        }

    /** Has the title say what it's about now, unless the player has found their own words. */
    fun nameAfter(target: String) {
        val (before, after) = action.naming ?: return
        if (TITLE in values && this.target == null) return
        values[TITLE] = before + target.removePrefix(before) + after
    }

    /** What the action itself is about. */
    fun describe(): String? = when (val value = values[action.word]) {
        is List<*> -> value.joinToString("，")
        is String -> if (action == Action.PAUSE) "$value 秒" else if (action == Action.REPEAT) "$value 次" else value
        else -> value?.toString()
    }

    companion object {
        /** These keys are for almost every action. */
        const val TITLE = "说明"
        const val FAILED = "失败"
    }
}

enum class Failure(val word: String, val about: String) {
    STOP("停止", "这个流程到此为止"),
    LEAVE("跳过", "跳过同一组里剩下的步骤"),
    GO_ON("继续", "当作没事，接着做下一步"),
}

/** What a value in a flow stands for. */
enum class Kind { NONE, SELECTOR, SELECTORS, CONDITION, TEXT, NUMBER, FLAG, PATTERN, NAME, LOOP, FLOW, FUNCTION, ARGUMENTS, FAILURE, STEPS }

/** Something that can be said about a step. */
class Field(
    val key: String,
    val kind: Kind,
    /** Explains it to the player. */
    val about: String,
    val isRequired: Boolean = false,
    val range: ClosedFloatingPointRange<Double> = 1.0..100.0,
)

private val TIMES = 0.1..60.0
private val PART = Field("出现", SELECTOR, "点了之后会出现的东西，用来确认已经打开", isRequired = true)
private val TIMEOUT = Field("超时", NUMBER, "最多等几秒", range = TIMES)
private val ATTEMPTS = Field("重试", NUMBER, "没有出现时，最多点几次", range = 1.0..5.0)
private val PATTERN_HINT = "正则表达式，括号里的是要取的数字"
private val LEFT = Field("剩余次数", SELECTOR, "写着“免费 1/3”这类文字的地方。每次点之前都会核对，用完就停")
private val STEPS_WITHIN = Field("步骤", STEPS, "每一轮要做的事")
private val ARGS = Field("参数", ARGUMENTS, "它的参数，不写就用默认值")

/** What a step does. The first value of a step is for the action itself, and the others are for its [fields]. */
enum class Action(
    val word: String,
    val kind: Kind,
    val about: String,
    vararg fields: Field,
    /** What to do if it doesn't work, unless the step has something to say about that. Null if that can't happen. */
    private val usualFailure: Failure? = Failure.STOP,
) {
    CLICK("点击", SELECTOR, "点一下。目标必须只有一个，被窗口挡住时会先关掉那个窗口", TIMEOUT),
    OPEN("打开", SELECTOR, "点一下，等新窗口打开", PART, ATTEMPTS, TIMEOUT),
    SHOW("切换", SELECTOR, "点一下，切到窗口的另一页。已经在那一页时不点", PART, ATTEMPTS, TIMEOUT),
    TAKE(
        "领取", SELECTORS, "点领取、免费抽奖这类按钮。预览时只报告不点，勋章变少会立即停止",
        LEFT,
        Field("次数格式", PATTERN, "剩余次数不是“免费 1/3”这种写法时用。$PATTERN_HINT"),
        Field("逐个", FLAG, "有几个就领几个，直到领完"),
        Field("最多", NUMBER, "最多领几次"),
        Field("间隔", NUMBER, "每次点过之后再等几秒，不写就是 1 秒。游戏来不及处理时会卡住", range = TIMES),
        Field("直到", CONDITION, "怎样算领到了。不写就是等按钮变得不符合条件"),
        Field("没有时", TEXT, "没有可以领的时，在记录里写这句话"),
        usualFailure = Failure.GO_ON,
    ),
    CLOSE("关闭窗口", NONE, "关掉所有窗口，不会同意任何询问", usualFailure = null),
    CENTER("移到画面", SELECTOR, "等它出现，再拖动基地、世界地图或列表，直到能点到它", TIMEOUT),
    WAIT("等待", SELECTOR, "等它出现", TIMEOUT),
    VANISH("等消失", SELECTOR, "等它消失", TIMEOUT),
    PAUSE("停顿", NUMBER, "什么都不做，等几秒", usualFailure = null),
    TYPE("输入", SELECTOR, "在游戏的输入框里填内容，原来的内容会被换掉", Field("内容", TEXT, "要填的文字或数字", isRequired = true)),
    LOCATE("定位", SELECTOR, "只在画面上框出来，不点", TIMEOUT),
    READ(
        "读取", SELECTOR, "把画面上的文字或数字记下来，后面的步骤可以用",
        Field("存为", NAME, "起个名字，后面写 \${名字} 就是读到的内容", isRequired = true),
        Field("格式", PATTERN, "只取文字里的一部分。$PATTERN_HINT"),
        Field("属性", TEXT, "不读文字，读这个属性"),
        Field("合计", FLAG, "有几个时，把数字加起来。不写就只读第一个"),
    ),
    IF("如果", CONDITION, "条件成立才做", Field("那么", STEPS, "条件成立时"), Field("否则", STEPS, "条件不成立时"), usualFailure = null),
    REPEAT("重复", NUMBER, "把几步重复做几次", STEPS_WITHIN, usualFailure = null),
    WHILE("当", CONDITION, "条件一直成立就一直做", Field("最多", NUMBER, "最多做几轮，不写就是 100 轮"), STEPS_WITHIN, usualFailure = null),
    EACH("遍历", LOOP, "对列出的每一项各做一遍", STEPS_WITHIN, usualFailure = null),
    LEAVE("跳出", NONE, "不再重复，接着做循环后面的步骤", usualFailure = null),
    STOP("停止", TEXT, "流程到此结束，可以写明原因", usualFailure = null),
    CALL("调用", FLOW, "执行另一个流程", ARGS),
    USE(
        "功能", FUNCTION, "用应用自带的功能，一步做完比较复杂的事，例如打完一场战斗",
        ARGS,
        Field("存为", NAME, "把结果记下来，后面写 \${名字} 就是结果"),
    ),
    NOTE("提示", TEXT, "在记录里写一句话", usualFailure = null);

    val failure get() = usualFailure ?: Failure.STOP

    /** What goes before and after the name of something to tell what a step does with it, see [Step.nameAfter]. */
    val naming: Pair<String, String>?
        get() = when (this) {
            CLICK -> "点“" to "”"
            OPEN, SHOW, TAKE -> word to ""
            CENTER -> "把“" to "”移到画面里"
            WAIT -> "等“" to "”出现"
            VANISH -> "等“" to "”消失"
            else -> null
        }

    /** Everything that can do so has to do with the game. */
    val canFail get() = usualFailure != null

    /** Everything that can be written about a step of this kind, apart from the action itself. */
    val fields = listOf(Field(Step.TITLE, TEXT, "这一步是做什么的，会显示在步骤和记录里")) + fields +
        if (usualFailure == null) emptyList() else listOf(Field(Step.FAILED, FAILURE, "没成功时怎么办"))

    /** What the first value is for. */
    val main = Field(
        word, kind, about,
        isRequired = kind != NONE && word != "停止",
        range = when (word) {
            "停顿" -> TIMES
            "重复" -> 0.0..100.0
            else -> 1.0..100.0
        },
    )

    fun field(key: String) = if (key == word) main else fields.find { it.key == key }

    companion object {
        fun of(word: String) = entries.find { it.word == word }
    }
}

/** What a loop is for, one after another. In selectors, a value stands for the item, and in other texts its name does. */
class Loop(
    val name: String,
    val items: Map<String, String> = emptyMap(),
    /** Such as `0..4`, or `$name` for what was chosen for a parameter, if that's all that there is to say. */
    val range: String = "",
) {
    /** The parameter that has the items. */
    val source get() = SOURCE.matchEntire(range)?.groupValues?.get(1)

    override fun toString() = "$name：" + range.ifEmpty { items.keys.joinToString("、") }

    companion object {
        val RANGE = Regex("""\s*(\d+|\$\{[^}]+\})\s*\.\.\s*(\d+|\$\{[^}]+\})\s*""")
        private val SOURCE = Regex("""\s*\$([\p{L}\p{N}_.]+)\s*""")
        fun isRange(text: String) = RANGE.matches(text) || SOURCE.matches(text)
    }
}

/** Something that can be the case or not. */
data class Condition(
    val type: Type,
    /** A selector, some text or a comparison such as `$次数 > 3`. */
    val text: String = "",
    /** Counts the values of this property instead of what can be read. */
    val key: String = "",
    /** The conditions that this one is about. */
    val parts: List<Condition> = emptyList(),
) {
    enum class Type(val word: String, val kind: Kind, val about: String) {
        /** The only one without a word for it. It begins with the name of something. */
        VALUE("参数", TEXT, "看参数的值"),
        FOUND("有", SELECTOR, "画面上有这样东西"),
        MISSING("没有", SELECTOR, "画面上没有这样东西"),
        SAID("游戏提示", TEXT, "游戏弹出过的提示里有这些字"),
        CHANGED("变化", SELECTOR, "和点之前相比，文字变了"),
        LESS("减少", SELECTOR, "和点之前相比，数字变小了"),
        DONE("上一步成功", NONE, "上一步成功了"),
        FAILED("上一步失败", NONE, "上一步没成功"),
        TRIAL("预览", NONE, "正在预览"),
        ALL("全部", STEPS, "这些条件都成立"),
        ANY("任一", STEPS, "这些条件里至少有一个成立"),
        NOT("不是", CONDITION, "这个条件不成立"),
    }

    val all: List<Condition> get() = listOf(this) + parts.flatMap { it.all }

    /** Whether everything is there that has to be said about it. */
    val isComplete: Boolean
        get() = parts.all { it.isComplete } && when (type) {
            Type.ALL, Type.ANY -> parts.isNotEmpty()
            Type.NOT -> parts.size == 1
            else -> type.kind == NONE || text.isNotBlank()
        }

    fun replaceTexts(change: (String) -> String): Condition = copy(text = change(text), parts = parts.map { it.replaceTexts(change) })

    /** Explains it to the player. */
    override fun toString(): String = when (type) {
        Type.VALUE -> text.replace("$", "").let { if (COMPARISON.matches(text)) it else "$it 打开" }
        Type.FOUND -> "有 $text"
        Type.MISSING -> "没有 $text"
        Type.SAID -> "游戏提示“$text”"
        Type.CHANGED -> "变化 $text"
        Type.LESS -> "减少 $text"
        Type.ALL -> parts.joinToString(" 并且 ") { it.within(Type.ANY) }
        Type.ANY -> parts.joinToString(" 或者 ") { it.within(Type.ALL) }
        Type.NOT -> parts.single().let {
            if (it.type == Type.VALUE && !COMPARISON.matches(it.text)) "${it.text.drop(1)} 关闭" else "不是（$it）"
        }
        else -> type.word
    }

    private fun within(other: Type) = if (type == other) "（$this）" else "$this"

    companion object {
        /** The property to count, for [Type.CHANGED] and [Type.LESS]. */
        const val KEY = "属性"
        val COMPARISON = Regex("""(.+?)\s*(>=|<=|!=|=|>|<|≥|≤|≠)\s*(.*)""")
    }
}
