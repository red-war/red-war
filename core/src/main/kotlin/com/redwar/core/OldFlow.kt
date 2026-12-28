package com.redwar.core

/** Turns the scripts of version 2.3-beta1, which had one instruction per line, into flows. */
object OldFlow {
    const val EXTENSION = ".rflow"

    /** What was an option of its own then, but is a part of another one now. */
    private val OPTIONS = mapOf(
        "改装坦克" to "坦克改装.坦克", "改装项目" to "坦克改装.项目", "干扰坦克" to "坦克干扰.坦克", "干扰项目" to "坦克干扰.项目",
    )

    /** The lambda returns a flow that comes with the app. */
    fun convert(text: String, builtIn: (String) -> Flow?): Flow {
        val flow = Flow()
        val blocks = ArrayDeque(listOf(flow.steps))
        val comments = mutableListOf<String>()
        for (line in text.removePrefix("\uFEFF").lines().map(String::trim).filter(String::isNotEmpty)) {
            if (line.startsWith("//")) {
                comments += " " + line.drop(2).trim()
                continue
            }
            val (word, rest) = Regex("""(\S+)\s*(.*)""").matchEntire(line)!!.destructured
            val (number, target) = Regex("""(?:(\d+)(?:\s+|$))?(.*)""").matchEntire(rest)!!.destructured
            fun add(action: Action, vararg values: Pair<String, Any>) {
                val time = if (number.isEmpty() || action.field("超时") == null) emptyList() else listOf("超时" to seconds(number))
                val step = Step(action, (values.toList() + time).toMap(mutableMapOf()), comments = comments.toList())
                comments.clear()
                blocks.last() += step
                step.blocks.values.firstOrNull()?.let(blocks::addLast)
            }
            val selector = target.replace(Regex("""^NPC攻击按钮\s+(\d+)"""), "NPC攻击按钮($1)")
            when (word) {
                "点击", "定位", "等待", "等消失", "领取" -> add(Action.of(word)!!, word to selector)
                "停顿" -> add(Action.PAUSE, "停顿" to seconds(number))
                "如果" -> add(Action.IF, "如果" to Condition(Condition.Type.FOUND, selector))
                "否则" -> {
                    blocks.removeLast()
                    blocks.addLast(blocks.last().last().blocks.getValue("否则"))
                }
                "结束" -> if (blocks.size > 1) blocks.removeLast()
                "当" -> add(Action.WHILE, "当" to Condition(Condition.Type.FOUND, selector), "最多" to number.ifEmpty { "100" })
                "重复" -> add(Action.REPEAT, "重复" to number)
                "选项" -> {
                    val name = rest.replace(Regex("""[^\p{L}\p{N}_]+"""), "_").take(24)
                    if (flow.params.none { it.name == name }) flow.params += Param(name, Param.Type.SWITCH, Param.OFF)
                    add(Action.IF, "如果" to Condition(Condition.Type.VALUE, "$$name"))
                }
                "调用" -> add(Action.CALL, "调用" to "${FlowLibrary.OTHERS}/$rest")
                "日常" -> {
                    val parts = rest.split(Regex("""\s+"""))
                    // Either all of the options are at their defaults, or only those on the list are on
                    val chosen = parts.drop(1).associate { option ->
                        val name = option.substringBefore('=')
                        (OPTIONS[name] ?: name) to option.substringAfter('=', Param.ON)
                    }
                    val params = builtIn(parts[0])?.paths.orEmpty()
                    val args = params.filterValues { it.type == Param.Type.SWITCH }.mapValues { (path, _) -> chosen[path] ?: Param.OFF } +
                        chosen.filterKeys { it in params }
                    val all = listOf("调用" to "${FlowLibrary.BUILT_IN}/${parts[0]}", "参数" to args)
                    add(Action.CALL, *all.take(if (chosen.isEmpty()) 1 else 2).toTypedArray())
                }
                "提示" -> add(Action.NOTE, "提示" to rest)
                "停止" -> add(Action.STOP)
                else -> comments += " $line"
            }
        }
        return Flow(params = flow.params, steps = flow.steps, lastComments = comments)
    }

    private fun seconds(milliseconds: String) = "${(milliseconds.toDoubleOrNull() ?: 1_000.0).coerceIn(100.0, 60_000.0) / 1_000}".removeSuffix(".0")
}
