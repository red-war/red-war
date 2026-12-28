package com.redwar.core

/** What flows do with selectors as text. The language itself is explained in `core/src/inspect/selector.rs` in Ruffle's source. */
object Selectors {
    const val BAG_ITEM = "背包物品"

    /** Everything in the bag, as long as that's open. Places that are empty now can still know what has been there before. */
    const val BAG_ITEMS = ".Grid[configData.id]:has(#num_tf)"
    fun bagItem(id: String, name: String) = "$BAG_ITEM(${"$id $name".trim()})"

    /** A name for a selector that would be hard to come up with, such as `NPC攻击按钮(34)`. */
    class Shortcut(val name: String, val example: String, val about: String, val build: (String) -> String?)

    val SHORTCUTS = listOf(
        // The rows of players also have a level and a button with this name. It never stands for those, even if the game's look changes.
        Shortcut("NPC攻击按钮", "34", "对战列表里这个等级的 NPC 的攻击按钮，不会选到玩家") { level ->
            level.toIntOrNull()?.takeIf { it in 1..999 }?.let { ".WMListViewItem_CLIP[level=$it] > #attackBtn:not(:gray, [_enabled=false])" }
        },
        // Other things can look the same, and the game can give it another name, but its number stays the same.
        Shortcut(BAG_ITEM, "110018 战略自选宝箱", "打开背包后，里面的物品。只看编号，后面的文字是给人看的说明") { text ->
            Param.itemNumber(text)?.let { ".Grid[configData.id=$it]:has(#num_tf):first" }
        },
        Shortcut("建筑菜单", "全部收取", "点建筑后弹出的菜单里，写着这些字的按钮") { text ->
            text.takeIf { it.isNotBlank() }?.let { ".Button:has(> [text=\"${escape(it)}\"])" }
        },
        Shortcut("关闭按钮", "", "最前面那个窗口的关闭按钮") { text ->
            "[picture=frame_button_close]:direct:last".takeIf { text.isEmpty() }
        },
    )

    /** The buttons that could turn the page of a window. The game has no common name for them, see [turnsPage]. */
    fun pageButtons(isNext: Boolean): String {
        val names = if (isNext) listOf("next", "right", "btnN", "btn_n", "btn_p", "btnR", "btn_r", "btn_tabN", "bN", "bR", "mcR", "mc_r")
        else listOf("pre", "last", "left", "btnP", "btn_p", "btnL", "btn_l", "btn_tabP", "bP", "bL", "mcL", "mc_l")
        return names.joinToString { "#$it*:clickable:not(:gray)" }
    }

    /**
     * Whether something with this name and text is one of them, such as `btnL`, `left_trBtn`, `previousPage_btn` or `btnPrev_Page`. They
     * are arrows. Something with a text can be one of two answers to a question instead, and "up" can also be about an upgrade.
     */
    fun turnsPage(name: String, label: String, isNext: Boolean) =
        (if (isNext) NEXT else PREVIOUS).matches(name) && (label.none(Char::isLetterOrDigit) || "页" in label)

    private fun pageButton(words: String, letter: String, onlyForPages: String) = Regex(
        "(?:btn_?$letter|(?:b|btn_?|mc_?)?(?:(?:page_?|tab_?)?(?:$words)(?:_?page)?|page_?$onlyForPages)(?:_?(?:tr)?btn|_?mc|_?arrow)?)",
        RegexOption.IGNORE_CASE,
    )
    private val PREVIOUS = pageButton("previous|prev|pre|last|left", "l", "up")
    private val NEXT = pageButton("next|right", "r", "down")

    private val CALL = Regex("""\s*([\p{L}\p{N}_]+)\((.*?)\)(:[a-z]+(?:\([\w$.]+\))?)?\s*""")
    private val NPC = Regex("""\.WMListViewItem_CLIP\[level=(\d+)\] > #attackBtn""")

    /** Chooses one of those that fit. There can only be one of these at the end of a selector. */
    val RANKING = Regex(""":(?:first|last|top|bottom|left|right|random|unique|nth\(\d+\)|(?:max|min)\([\w$.]+\))$""")

    /** Replaces a shortcut by its selector. */
    fun resolve(target: String): String {
        val (name, argument, ranking) = CALL.matchEntire(target)?.destructured ?: return target.trim()
        val shortcut = requireNotNull(SHORTCUTS.find { it.name == name }) { "没有“$name(…)”，可以用：${SHORTCUTS.joinToString("、") { it.name }}" }
        val selector = shortcut.build(argument.trim().removeSurrounding("\"").removeSurrounding("'"))
        requireNotNull(selector) { "“$name”括号里的内容不对，例如 $name(${shortcut.example})" }
        return if (ranking.isEmpty()) selector else selector.replace(RANKING, "") + ranking
    }

    /** Uses a shortcut for a selector that has been recorded, if there is one. */
    fun describe(selector: String) = NPC.matchEntire(selector)?.let { "NPC攻击按钮(${it.groupValues[1]})" } ?: selector

    /** For a value within quotes. */
    fun escape(text: String) = text.replace("\\", "\\\\").replace("\"", "\\\"")

    /** Splits a selector for several things into those for each of them. */
    fun alternatives(selector: String) = split(selector) { it == ',' }.map { it.trim() }

    /** Splits the selector for a single thing into the objects on the way there, each with its relation to the one before. */
    private fun steps(selector: String): List<String> {
        val signs = positions(selector).filter { selector[it] in ">~+" }
        val spaced = selector.mapIndexed { i, c -> if (i in signs) " $c " else "$c" }.joinToString("")
        var relation = ""
        return split(spaced, Char::isWhitespace).filter { it.isNotEmpty() }.mapNotNull { word ->
            if (word in listOf(">", "~", "+")) {
                relation = "$word "
                null
            } else {
                (relation + word).also { relation = "" }
            }
        }
    }

    /** What a selector stands for, even if a click doesn't get to it at the moment. That's what it is like further down in a list. */
    fun anywhere(selector: String): String {
        val outside = positions(selector).toSet()
        return IN_VIEW.replace(selector) {
            val start = it.range.first
            when {
                start !in outside -> it.value
                start == 0 || selector[start - 1].let { c -> c.isWhitespace() || c in ">~+," } -> "*"
                else -> ""
            }
        }
    }

    private val IN_VIEW = Regex(""":(?:direct|clickable)(?![\w(])""")

    /**
     * Selects something that has just been found by its name. Many names in the game have been made unreadable, such as `_-7qc`, with
     * characters that a selector can't have. Those also change with each version, so this must never get into a flow.
     */
    fun named(name: String) = "#" + name.replace(UNREADABLE, "*")
    private val UNREADABLE = Regex("""[^\p{L}\p{N}_$]""")

    /** Adds a condition to the last object on the way. What chooses one of several has to stay at the end. */
    private fun restrict(path: String, condition: String) = path.replace(RANKING, "") + condition + RANKING.find(path)?.value.orEmpty()

    /**
     * Selects the lists with a scroll bar that something is in, each in another way. The list can be any part of the way to the thing, or
     * something in between or around that. What's closest to the thing comes first.
     */
    fun scrollLists(selector: String) = alternatives(selector).flatMap { path ->
        val steps = steps(path.replace(RANKING, ""))
        steps.indices.reversed().flatMap { i ->
            val place = steps.take(i).joinToString(" ")
            val rest = steps.drop(i).joinToString(" ").trimStart('>', '~', '+', ' ')
            val lists = if (place.isEmpty()) listOf("*") else listOf("$place *", place)
            lists.map { restrict(it, ":has(> $SCROLL_BAR):has($rest)") }
        }
    }

    /**
     * Selects the windows that something is in. All of them are right in one of the layers. The way to the thing can also begin with the
     * window itself, or with a layer, and the thing can be the whole window.
     */
    fun windows(selector: String, layers: List<String>) = alternatives(selector).flatMap { path ->
        val all = steps(path)
        val steps = if (all.size > 1 && all.first() in layers) all.drop(1) else all
        val window = steps.first().trimStart('>', ' ')
        val rest = steps.drop(1).joinToString(" ")
        val ways = listOfNotNull(
            "*:has(${steps.joinToString(" ")})",
            when {
                rest.isEmpty() -> window
                // Then it's only next to that
                rest.first() in "~+" -> null
                else -> restrict(window, ":has($rest)")
            },
        )
        layers.flatMap { layer -> ways.map { "$layer > $it" } }
    }

    /**
     * All of the lists in the game have the same kind of bar, next to what it moves. The game only shows it once everything is in the list,
     * even if that's nothing.
     */
    const val SCROLL_BAR = ".ScrollSet_CLIP"

    /** Whether it stands for the scroll bar of a list. If that's there, the list is complete. */
    fun isScrollBar(selector: String) = alternatives(selector).all { SCROLL_BAR in steps(it).last() }

    private fun split(text: String, isSeparator: (Char) -> Boolean): List<String> {
        val ends = positions(text).filter { isSeparator(text[it]) } + text.length
        return ends.mapIndexed { i, end -> text.substring(if (i == 0) 0 else ends[i - 1] + 1, end) }
    }

    /** Everything that isn't within brackets or quotes. */
    private fun positions(text: String): List<Int> {
        var depth = 0
        var quote: Char? = null
        var isEscaped = false
        return text.indices.filter { i ->
            val c = text[i]
            val isOutside = depth == 0 && quote == null
            when {
                isEscaped -> isEscaped = false
                quote != null -> if (c == '\\') isEscaped = true else if (c == quote) quote = null
                depth > 0 && c in "\"'" -> quote = c
                c in "([" -> depth++
                c in ")]" -> depth--
            }
            isOutside && depth == 0
        }
    }

    /**
     * Selects a button only as long as this can be read at the counter. With that, looking at the counter and clicking on the button
     * can't get out of step.
     */
    fun whileText(counter: String, text: String, button: String): String {
        val condition = "[text=\"${escape(text)}\"]"
        val counterSteps = steps(counter)
        return alternatives(button).joinToString { path ->
            val buttonSteps = steps(path)
            val most = minOf(counterSteps.size, buttonSteps.size) - 1
            val shared = (0 until most).takeWhile { counterSteps[it] == buttonSteps[it] }.size
            val place = counterSteps.take(shared).joinToString(" ")
            // Something around both of them would do as well, but then the game has to look for that
            val isUsable = shared > 0 && !RANKING.containsMatchIn(place)
            if (isUsable) {
                "$place:has(${counterSteps.drop(shared).joinToString(" ")}$condition) ${buttonSteps.drop(shared).joinToString(" ")}"
            } else {
                "*:has($counter$condition) $path"
            }
        }
    }
}
