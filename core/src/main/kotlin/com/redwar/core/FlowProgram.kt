package com.redwar.core

import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoField

/** A [Flow] that is ready to run, along with those that it calls. Mistakes in them are found before anything is done. */
class FlowProgram private constructor(val name: String, private val flows: Map<String, Flow>) {
    class Error(val file: String, val line: Int, reason: String) : Exception("$file 第 $line 行：$reason")

    /** A step didn't work, and there's no point in going on with the flow. */
    class Stopped(val file: String, val line: Int, reason: String) : Exception(reason)

    /** Does things in the game. */
    interface Actor {
        val isTrial: Boolean

        fun onStep(order: Order)
        fun onCondition(order: Order, matched: Boolean) {}
        fun note(text: String)

        /** Does what a step is about. Returns why that didn't work, or null if it did. If there was just nothing to do, that's empty. */
        fun perform(order: Order): String?

        /** Whether something is the case in the game. The selector in the condition is complete. */
        fun test(condition: Condition): Boolean
    }

    /** What a name stands for, in texts and in selectors. */
    class Value(val label: String, val code: String = label)

    /** The names at some place in a flow. */
    class Scope(val file: String, private val choices: Choices) {
        val names = mutableMapOf<String, Value>()

        private fun find(name: String): Value = names[name] ?: when (name) {
            in choices -> Value(choices[name], choices.valueOf(name))
            else -> Value(CLOCK[name]?.let { now().get(it).toString() }.orEmpty())
        }

        private fun evaluate(expression: String): Value {
            val (name, sign, number) = SUM.matchEntire(expression)?.destructured ?: return find(expression)
            val value = find(name).code.toIntOrNull() ?: return Value("")
            return Value("${value + "$sign$number".toInt()}")
        }

        fun fill(text: String) = PLACEHOLDER.replace(text) { evaluate(it.groupValues[1].trim()).label }
        fun fillWithCodes(text: String) = PLACEHOLDER.replace(text) { Selectors.escape(evaluate(it.groupValues[1].trim()).code) }
        fun select(text: String) = Selectors.resolve(fillWithCodes(text))

        /** The lambda only gets conditions about the game. */
        fun check(condition: Condition, test: (Condition) -> Boolean): Boolean = when (condition.type) {
            Condition.Type.ALL -> condition.parts.all { check(it, test) }
            Condition.Type.ANY -> condition.parts.any { check(it, test) }
            Condition.Type.NOT -> !check(condition.parts.single(), test)
            Condition.Type.VALUE -> isTrue(condition.text)
            else -> test(complete(condition))
        }

        /** What was chosen for a parameter that can have several values. */
        fun itemsOf(path: String) = choices.optionsOf(path).map { (label, code) -> Value(label, code) }

        fun complete(condition: Condition) = when (condition.type.kind) {
            Kind.SELECTOR -> condition.copy(text = select(condition.text))
            Kind.TEXT -> condition.copy(text = fill(condition.text))
            else -> condition
        }

        private fun isTrue(text: String): Boolean {
            val (left, sign, right) = Condition.COMPARISON.matchEntire(text)?.destructured ?: return isOn(text.drop(1))
            val (a, b) = listOf(left, right).map(::operand)
            val order = compare(a.code, b.code)
            // The name of an option is as good as what it stands for
            val isSame = order == 0 || a.label == b.label || a.label == b.code || a.code == b.label ||
                choices.canHaveSeveral(left.trim().drop(1)) && b.label in Param.namesIn(a.label)
            return when (sign) {
                "=" -> isSame
                "!=", "≠" -> !isSame
                ">" -> order != null && order > 0
                "<" -> order != null && order < 0
                ">=", "≥" -> order != null && order >= 0
                else -> order != null && order <= 0
            }
        }

        private fun operand(text: String) = text.trim().let { if (it.startsWith("$")) find(it.drop(1)) else Value(fill(it)) }

        /** Returns null unless both of them are numbers. */
        private fun compare(a: String, b: String) = a.toDoubleOrNull()?.let { number -> b.toDoubleOrNull()?.let(number::compareTo) }

        private fun isOn(name: String) = (name in names || choices.isActive(name)) && find(name).code !in listOf("", "0", Param.OFF)
    }

    /** A step along with everything that it needs to know. */
    class Order(val step: Step, private val scope: Scope) {
        val file get() = scope.file
        val action get() = step.action
        val title = step.text(Step.TITLE)?.let(scope::fill) ?: scope.fillWithCodes(step.title)

        /** Don't include a field's contents, arguments or the value read by a step. */
        val logStep get() = "flow: $file:${step.line} ${action.word}" + when {
            step.text(Step.TITLE) != null -> " ${step.text(Step.TITLE)}"
            action == Action.USE || action == Action.PAUSE -> " ${step.describe()}"
            else -> ""
        }
        val selector get() = selector(action.word)!!
        val selectors get() = step.selectors().map(scope::select)

        fun selector(key: String) = step.text(key)?.let(scope::select)
        fun text(key: String = action.word) = step.text(key)?.let(scope::fill)

        fun number(key: String = action.word): Double? {
            val text = text(key) ?: return null
            val range = action.field(key)!!.range
            return text.toDoubleOrNull()?.coerceIn(range) ?: throw Stopped(file, step.line, "“$key”不是数字：$text")
        }

        /** Whether the condition is met, if there is one. */
        fun isMet(key: String, test: (Condition) -> Boolean) = step.condition(key)?.let { scope.check(it, test) }

        /** What was chosen for the parameters of the function. */
        fun choicesFor(function: GameFunction) = Choices(function.signature, step.arguments("参数").mapValues { scope.fill(it.value) })

        /** All of the conditions that this one is made of. */
        fun conditions(key: String) = step.condition(key)?.all.orEmpty().map(scope::complete)

        /** Lets the steps that follow use something. The game writes large numbers like 28,514,196, which is only good for reading them. */
        fun remember(name: String, text: String) {
            scope.names[name] = Value(text, if (AMOUNT.matches(text)) text.replace(",", "") else text)
        }
    }

    val flow get() = flows.getValue(name)

    /** Everything that it does, including the flows that it calls. */
    val steps get() = flows.values.flatMap { it.allSteps }

    /** In minutes. */
    val maxTime get() = flows.values.maxOf { it.maxTime }

    /**
     * The arguments are for the [Flow.paths] of the parameters. The others are at their defaults. Returns what the flow has said about why
     * it's over, if it didn't get to its last step.
     */
    fun run(args: Map<String, String>, actor: Actor) = Run(actor).call(name, args)

    private enum class Next { STEP, BLOCK, LOOP, END }

    private inner class Run(private val actor: Actor) {
        private val most = MAX_STEPS * maxTime
        private var remaining = most
        private var hasWorked = true
        private var reason: String? = null

        fun call(name: String, args: Map<String, String>): String? {
            val flow = flows.getValue(name)
            execute(flow.steps, Scope(name, Choices(flow, args)))
            return reason.also { reason = null }
        }

        /** Returns what to go on with. */
        private fun execute(steps: List<Step>, scope: Scope): Next {
            for (step in steps) {
                if (Thread.interrupted()) throw InterruptedException()
                if (--remaining < 0) throw Stopped(scope.file, step.line, "已经做了 $most 步，可能停不下来，请检查循环")
                val order = Order(step, scope)
                actor.onStep(order)
                when (val next = execute(order, scope)) {
                    Next.STEP -> {}
                    Next.BLOCK -> return Next.STEP
                    else -> return next
                }
            }
            return Next.STEP
        }

        private fun execute(order: Order, scope: Scope): Next {
            val step = order.step
            return when (step.action) {
                Action.IF -> execute(step.blocks.getValue(if (check(order, scope)) "那么" else "否则"), scope)
                Action.REPEAT -> repeat(step, scope, order.number()!!.toInt()) { true }
                Action.WHILE -> repeat(step, scope, order.number("最多")?.toInt() ?: MAX_ROUNDS) { check(order, scope) }
                Action.EACH -> {
                    val loop = step.loop()!!
                    val items = itemsOf(loop, scope, step).iterator()
                    val previous = scope.names[loop.name]
                    val next = repeat(step, scope, MAX_ROUNDS) {
                        items.hasNext().also { if (it) scope.names[loop.name] = items.next() }
                    }
                    if (previous == null) scope.names -= loop.name else scope.names[loop.name] = previous
                    next
                }
                Action.LEAVE -> Next.LOOP
                Action.STOP -> {
                    reason = order.text()
                    reason?.let(actor::note)
                    Next.END
                }
                Action.NOTE -> {
                    actor.note(order.text()!!)
                    Next.STEP
                }
                else -> perform(order, scope)
            }
        }

        private fun repeat(step: Step, scope: Scope, most: Int, canGoOn: () -> Boolean): Next {
            for (i in 1..most) {
                if (!canGoOn()) break
                when (val next = execute(step.blocks.getValue("步骤"), scope)) {
                    Next.LOOP -> break
                    Next.END -> return next
                    else -> {}
                }
            }
            return Next.STEP
        }

        private fun itemsOf(loop: Loop, scope: Scope, step: Step): List<Value> {
            if (loop.range.isEmpty()) return loop.items.map { (label, code) -> Value(label, code) }
            loop.source?.let { return scope.itemsOf(it) }
            val (first, last) = Loop.RANGE.matchEntire(loop.range)!!.groupValues.drop(1).map {
                scope.fill(it).toIntOrNull() ?: throw Stopped(scope.file, step.line, "“${loop.name}”的范围不是整数")
            }
            if (last - first >= MAX_ROUNDS) throw Stopped(scope.file, step.line, "“${loop.name}”最多 $MAX_ROUNDS 项")
            return (first..last).map { Value("$it") }
        }

        private fun check(order: Order, scope: Scope) = scope.check(order.step.condition()!!) {
            when (it.type) {
                Condition.Type.DONE -> hasWorked
                Condition.Type.FAILED -> !hasWorked
                Condition.Type.TRIAL -> actor.isTrial
                else -> actor.test(it)
            }
        }.also { actor.onCondition(order, it) }

        private fun perform(order: Order, scope: Scope): Next {
            val step = order.step
            val reason = if (step.action != Action.CALL) actor.perform(order) else try {
                call(step.text()!!, step.arguments("参数").mapValues { scope.fill(it.value) })
                null
            } catch (e: Stopped) {
                e.message
            }
            hasWorked = reason == null
            if (reason == null) return Next.STEP
            if (step.failure == Failure.STOP) {
                if (reason.isEmpty()) return Next.END
                throw Stopped(order.file, step.line, "${order.title}：$reason")
            }
            if (reason.isNotEmpty()) actor.note("${order.title}：$reason")
            return if (step.failure == Failure.LEAVE) Next.BLOCK else Next.STEP
        }
    }

    companion object {
        /** For each minute that a whole run can take, with all of its loops and calls. */
        private const val MAX_STEPS = 300
        private const val MAX_ROUNDS = 100
        private const val MAX_CALLS = 8
        private const val MAX_FLOWS = 32

        private val AMOUNT = Regex("""\d{1,3}(,\d{3})+""")

        /** Names that can always be used. The game goes by the time in China. */
        val CLOCK = mapOf("小时" to ChronoField.HOUR_OF_DAY, "分钟" to ChronoField.MINUTE_OF_HOUR, "星期" to ChronoField.DAY_OF_WEEK)
        private val TIME_ZONE = ZoneId.of("Asia/Shanghai")

        /** Only tests have another time. */
        var now: () -> ZonedDateTime = { ZonedDateTime.now(TIME_ZONE) }

        /** A name in a text or selector, maybe with a number to add to its value. */
        val PLACEHOLDER = Regex("""\$\{([^}]*)\}""")
        private val SUM = Regex("""(.+?)\s*([+-])\s*(\d{1,4})""")
        private fun nameIn(expression: String) = expression.trim().let { SUM.matchEntire(it)?.groupValues?.get(1) ?: it }
        private val NAME = Regex("""\$([\p{L}\p{N}_.]+)""")

        /**
         * The lambdas load a flow by its name, and find mistakes in a selector. The latter returns the text from there on, see
         * [Game.selectorError].
         */
        fun compile(name: String, load: (String) -> Flow?, selectorError: (String) -> String?): FlowProgram {
            val flows = mutableMapOf<String, Flow>()
            fun add(name: String, callers: List<String>, fail: (String) -> Nothing) {
                if (name in callers) fail("流程在互相调用，停不下来：${(callers.dropWhile { it != name } + name).joinToString(" → ")}")
                if (callers.size > MAX_CALLS || flows.size > MAX_FLOWS) fail("调用的流程太多")
                if (name in flows) return
                val flow = try {
                    load(name) ?: fail("找不到流程“$name”")
                } catch (e: FlowYaml.Error) {
                    throw Error(name, e.line, e.reason)
                }
                flows[name] = flow
                Checker(name, flow, selectorError) { step ->
                    add(step.text()!!, callers + name) { throw Error(name, step.line, it) }
                    flows.getValue(step.text()!!)
                }.check()
            }
            add(name, emptyList()) { throw Error(name, 1, it) }
            return FlowProgram(name, flows)
        }
    }

    /** Looks for mistakes in the steps of a flow, including those that may never have their turn. */
    private class Checker(
        private val file: String,
        private val flow: Flow,
        private val selectorError: (String) -> String?,
        private val open: (Step) -> Flow,
    ) {
        /** An example for each of the names that can be used. */
        private val examples = CLOCK.keys.associateWith { "1" }.toMutableMap().apply {
            for ((path, param) in flow.paths) put(path, param.example)
        }

        fun check() {
            if (flow.steps.isEmpty()) throw Error(file, 1, "还没有步骤")
            check(flow.steps, isInLoop = false)
        }

        private fun check(steps: List<Step>, isInLoop: Boolean) = steps.forEach { check(it, isInLoop) }

        private fun check(step: Step, isInLoop: Boolean) {
            fun fail(reason: String): Nothing = throw Error(file, step.line, reason)
            val action = step.action
            for (field in listOf(action.main) + action.fields) {
                val value = step.values[field.key] ?: continue
                when (field.kind) {
                    Kind.SELECTOR, Kind.SELECTORS -> (value as? List<*> ?: listOf(value)).forEach { checkSelector("$it", field.key, ::fail) }
                    Kind.CONDITION -> checkCondition(value as Condition, field.key, ::fail)
                    Kind.TEXT, Kind.NUMBER -> checkNames("$value", ::fail)
                    Kind.ARGUMENTS -> step.arguments(field.key).values.forEach { checkNames(it, ::fail) }
                    else -> {}
                }
            }
            when (action) {
                Action.TAKE -> step.text("剩余次数")?.let { counter ->
                    if (Selectors.alternatives(counter).size > 1 || selectorError(fill(counter) + "[text=1]") != null) {
                        fail("“剩余次数”只能选一样东西，不能用逗号，末尾也不能带 :first 这样的规则")
                    }
                }
                Action.LEAVE -> if (!isInLoop) fail("“${action.word}”只能用在循环里")
                Action.READ -> examples.getOrPut(step.text("存为")!!) { "1" }
                Action.CALL -> checkArguments(step, open(step), ::fail)
                Action.USE -> {
                    val function = GameFunction.of(step.text()!!)
                        ?: fail("没有功能“${step.text()}”，可以用：${GameFunction.entries.joinToString("、") { it.word }}")
                    checkArguments(step, function.signature, ::fail)
                    step.text("存为")?.let { examples.getOrPut(it) { "1" } }
                }
                Action.EACH -> {
                    val loop = step.loop()!!
                    checkNames(loop.range, ::fail)
                    val source = loop.source?.let { flow.paths[it] }
                    if (loop.source != null && source?.type != Param.Type.CHOICES) fail("“${loop.source}”不是可以多选的参数")
                    val first = Loop.RANGE.matchEntire(loop.range)?.groupValues?.get(1)?.let(::fillNames)
                    val previous = examples.put(loop.name, (source?.options ?: loop.items).values.firstOrNull() ?: first ?: "1")
                    check(step.blocks.getValue("步骤"), isInLoop = true)
                    if (previous == null) examples -= loop.name else examples[loop.name] = previous
                }
                else -> step.blocks.values.forEach { check(it, isInLoop || action == Action.REPEAT || action == Action.WHILE) }
            }
        }

        private fun fillNames(text: String) = PLACEHOLDER.replace(text) { examples[nameIn(it.groupValues[1])].orEmpty().ifEmpty { "1" } }
        private fun fill(text: String) = Selectors.resolve(fillNames(text))

        private fun checkSelector(selector: String, key: String, fail: (String) -> Nothing) {
            checkNames(selector, fail)
            val complete = try {
                fill(selector)
            } catch (e: IllegalArgumentException) {
                fail(e.message!!)
            }
            val rest = selectorError(complete) ?: return
            fail("“$key”的选择器" + if (rest.isEmpty()) "没有写完" else "从“${rest.take(30)}”开始看不懂")
        }

        private fun checkCondition(condition: Condition, key: String, fail: (String) -> Nothing) {
            for (part in condition.all) when (part.type) {
                Condition.Type.VALUE -> {
                    NAME.findAll(part.text).forEach { checkName(it.groupValues[1], fail) }
                    checkNames(part.text, fail)
                }
                Condition.Type.SAID -> checkNames(part.text, fail)
                Condition.Type.FOUND, Condition.Type.MISSING -> checkSelector(part.text, part.type.word, fail)
                Condition.Type.CHANGED, Condition.Type.LESS -> {
                    if (key != "直到") fail("“${part.type.word}”只能写在“直到”下面")
                    checkSelector(part.text, part.type.word, fail)
                }
                Condition.Type.DONE, Condition.Type.FAILED, Condition.Type.TRIAL -> if (key == "直到") fail("“${part.type.word}”不能写在“直到”下面")
                else -> {}
            }
        }

        private fun checkNames(text: String, fail: (String) -> Nothing) =
            PLACEHOLDER.findAll(text).forEach { checkName(nameIn(it.groupValues[1]), fail) }

        private fun checkName(name: String, fail: (String) -> Nothing) {
            if (name !in examples) fail("没有叫“$name”的参数，可以用：${(examples.keys - CLOCK.keys + CLOCK.keys).joinToString("、")}")
        }

        private fun checkArguments(step: Step, called: Flow, fail: (String) -> Nothing) {
            val params = called.paths
            for ((name, value) in step.arguments("参数")) {
                val param = params[name] ?: fail("“${step.text()}”没有参数“$name”")
                val isSwitch = param.type == Param.Type.SWITCH && Param.isOn(value) != null
                val isPossible = isSwitch || param.accept(value) == value || PLACEHOLDER.containsMatchIn(value)
                if (!isPossible) fail("参数“$name”不能是“$value”")
            }
        }
    }
}
