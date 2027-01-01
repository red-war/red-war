package com.redwar.core

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * What a flow can do in the game, which is the same as what a player can: look at what's there, click on it, and wait for what
 * happens. Everything is found with selectors, see [Question.Find]. What can fail returns why it did, or null if it has worked.
 *
 * The functions wait for the game, so they need a thread of their own. Interrupting that ends whatever it does.
 *
 * Nothing here may ever pay for something. Many buttons do that without asking once there's nothing for free any more, so
 * [takeFree] only clicks while the game itself says that it's free, and then waits until it says something else. Windows that come
 * up are closed without agreeing to anything.
 */
class Stage(private val game: Game, private val isTrial: Boolean, private val report: (String) -> Unit) {
    /** Something on the stage, the way it was when it was looked for. */
    class Element(private val json: JSONObject) {
        /** The texts that can be seen in it. */
        val label: String = json.optString("label")

        /** Which one of its pictures it shows, and how many of them it has. */
        val frame = json.optJSONArray("frame")?.run { getInt(0) to getInt(1) }

        /** The left and upper edge, width and height, in pixels of the surface. */
        val rect = json.getJSONArray("rect").run { List(4) { getInt(it) } }

        /** For most of them, it's only this one for as long as the game runs. */
        val name: String = json.optString("name") + json.optString("changingName")

        /** What to call it in front of the player: by what can be read there, and otherwise by what kind of thing it is, if that says anything. */
        val title get() = label.replace(SPACE, " ").trim().take(20).ifEmpty {
            // The last one is only something like `Sprite`. Many others have been made unreadable, see [Selectors.named].
            json.optJSONArray("class")?.run { (0 until length() - 1).map(::getString) }?.find { "-" !in it }.orEmpty()
        }

        /** One of the values that were asked for along with it. */
        operator fun get(key: String): String? = json.optJSONObject("values")?.opt(key)?.toString()

        /**
         * Whether it's the same thing as one that was found a moment before or after. Others can have the same name, but not the same place.
         * That changes a little if some part of it moves. What can't be seen isn't anywhere.
         */
        fun isSameAs(other: Element): Boolean {
            val (left, top, width, height) = rect
            val (otherLeft, otherTop, otherWidth, otherHeight) = other.rect
            return name == other.name && abs((left - otherLeft) * 2 + width - otherWidth) < minOf(width, otherWidth) &&
                abs((top - otherTop) * 2 + height - otherHeight) < minOf(height, otherHeight)
        }
    }

    /** There's something about the game itself that keeps everything else from being done, too. */
    class StopException(message: String) : Exception(message)

    /** The windows that aren't in the way: that of the current flow, and what has been behind it. */
    private var expected = emptySet<String>()

    /** Until then, a window that comes up is probably what a click was for. See [uptime]. */
    private var newsExpectedUntil = 0L

    /** The same as long as nothing else has been done since that click. */
    private var changesExpectedUntil = 0L

    /** How often there was an attempt to close a window, and since when the ones that are there have been there. */
    private val attempts = HashMap<String, Int>()
    private val seenAt = HashMap<String, Long>()

    /** How many windows this has closed so far. */
    private var closedCount = 0

    /** How long to leave a window alone that has only just come up, in milliseconds. */
    private var settlingTime = SETTLING_TIME

    /** What the game has said since something was last done. */
    private val messages = mutableListOf<String>()

    /** When there was a click or the game was still busy with one. */
    private var pressedAt = 0L

    /** Since when the game has been waiting for its server, and when that was last looked at. */
    private var busySince = 0L
    private var busySeenAt = 0L

    /** When the mouse was last moved only so that something happens, and whether that was to the left. */
    private var stirredAt = uptime()
    private var isAtLeft = false

    /** Whether the player had folded up the icons of the activities. */
    private var wasFolded = false

    /** How many there were when they were last looked at. */
    private var medals: Int? = null

    /** Whether the game leaves out cooldowns, see [hurry]. */
    private var isInHurry = false

    private fun ask(answer: CompletableFuture<String?>): Any {
        try {
            if (Thread.interrupted()) throw InterruptedException()
            val text = answer.get(ANSWER_TIME, TimeUnit.SECONDS) ?: throw StopException("游戏已经关闭或重新加载")
            return JSONTokener(text).nextValue()
        } catch (e: Exception) {
            game.cancelClicks()
            throw e
        }
    }

    /** Finds everything that fits. The keys are for values to add. */
    fun find(selector: String, vararg keys: String): List<Element> {
        val found = ask(game.find(selector, Question.Find.WITHOUT_POINT, *keys))
        require(found is JSONArray) { "选择器“$selector”从“$found”开始看不懂" }
        return List(found.length()) { Element(found.getJSONObject(it)) }
    }

    /** Waiting for something doesn't need its text, bounds or a place where a click would get to it. */
    fun has(selector: String) = when (val found = ask(game.find(selector, Question.Find.PRESENCE))) {
        is Boolean -> found
        // Older game windows still send the whole list.
        is JSONArray -> found.length() != 0
        else -> throw IllegalArgumentException("选择器“$selector”从“$found”开始看不懂")
    }

    /** Whether there is something like this. Right after a click, the game can still be about to show it. */
    fun appears(selector: String): Boolean {
        val rest = changesExpectedUntil - uptime()
        return has(selector) || rest > 0 && waitCalmly(rest / 1_000.0) { has(selector) }
    }

    /** From now on, nothing has to be expected of the last click any more. */
    fun hasSettled() {
        changesExpectedUntil = 0
    }

    /** The text of the first thing that fits. Those that don't say anything can have the same name, so they only count if there's nothing else. */
    fun text(selector: String) = find(selector).run { find { it.label.isNotEmpty() } ?: firstOrNull() }?.label

    /** Whether there was a message with this in it since the last click. */
    fun hasSaid(text: String) = messages.any { text in it }

    /** Writes something down for the player. */
    fun note(text: String) = report(text)

    /**
     * Waits until this is the case, for as many seconds. Whatever comes up in front in the meantime gets closed. There can be a whole row of
     * such windows, one after another, so the time starts again after each of them.
     */
    private fun waitUntil(seconds: Double, check: () -> Boolean): Boolean {
        val time = (seconds * 1_000).toLong()
        val closedBefore = closedCount
        var closed = closedBefore
        var end = uptime() + time
        var busyAt = 0L
        while (!check()) {
            val now = uptime()
            if (now > end) {
                // Nothing can happen as long as the game waits for its server. What's in the way behind that can only be closed afterwards.
                if (isBusy()) busyAt = now else if (busyAt == 0L || now - busyAt > minOf(time, RECOVERY_TIME)) return false
            }
            if (now < newsExpectedUntil || !closeNews()) sleep(INTERVAL)
            if (closed != closedCount && closedCount - closedBefore <= MAX_ROW) end = uptime() + time
            closed = closedCount
        }
        return true
    }

    /**
     * Tries to do something with this until that has worked. At first, only what comes up by itself counts as being in the way. After a
     * while, it's everything in front of this, since that can also be there from before the flow has opened something else.
     */
    private fun reach(selector: String, seconds: Double, action: () -> Boolean): Boolean {
        val start = uptime()
        return waitUntil(seconds) {
            action().also { if (!it) expect(selector, isCovered = uptime() - start > PATIENCE) }
        }
    }

    /**
     * Whether the game waits for its server at the moment. Sometimes there's never an answer, for example because something was asked for
     * too early. Then there's no way to go on, since nothing else in the game reacts any more.
     */
    private fun isBusy(): Boolean {
        val now = uptime()
        if (!has(WAITING)) {
            busySeenAt = 0
            return false
        }
        // If nobody has looked for a while, it could be about something else by now
        if (now - busySeenAt > 5_000) busySince = now
        busySeenAt = now
        if (now - busySince > MAX_WAITING) throw StopException("游戏一直显示“处理中”，服务器没有回应。请刷新游戏后再试")
        return true
    }

    /** Waits without closing anything, since that could be what it's about. */
    fun waitCalmly(seconds: Double, check: () -> Boolean): Boolean {
        val end = uptime() + (seconds * 1_000).toLong()
        while (!check()) {
            if (!isBusy() && uptime() > end) return false
            expectNews()
            sleep(INTERVAL)
        }
        return true
    }

    /** Waits for something to come up. If it's about clicking on it, nothing may stay in front of it either. */
    fun waitFor(selector: String, seconds: Double) = waitCalmly(seconds) { available(listOf(selector)).isNotEmpty() }

    /** Which of these there are. If a click only doesn't get to them because of a window that has come up by itself, that gets closed. */
    private fun available(selectors: List<String>): List<String> {
        appears(selectors.joinToString())
        val found = selectors.filter(::has)
        if (found.isNotEmpty()) return found
        val covered = selectors.map(Selectors::anywhere).find { it !in selectors && has(it) } ?: return found
        expect(covered, isCovered = true)
        waitUntil(3.0) { selectors.any(::has) }
        return selectors.filter(::has)
    }

    /** Why a click doesn't get to any of these things, or null if they aren't there at all. */
    private fun obstacleOf(selectors: List<String>): String? {
        val part = selectors.map(Selectors::anywhere).find(::has) ?: return null
        val (x, y) = find(part).firstOrNull()?.rect?.let { (left, top, width, height) -> left + width / 2 to top + height / 2 } ?: return null
        val own = find(Selectors.windows(part, LAYERS).joinToString()).lastOrNull()?.name
        val all = find(LAYERS.joinToString { "$it > *" })
        val front = all.drop(all.indexOfLast { it.name == own } + 1)
        fun covers(other: Element) = other.rect.let { (left, top, width, height) -> x in left..left + width && y in top..top + height }
        val windows = findWindows().map { it.name }
        val inFront = if (front.none(::covers)) emptyList() else front.filter { covers(it) || it.name in windows }
        val names = inFront.map { it.title }.filter { it.isNotEmpty() }.distinct()
        if (names.isNotEmpty()) return "被挡住了：${names.joinToString("、")}"
        // Then it's something within the same window, or the button itself
        val target = (ask(game.ask(Question.At(x.toFloat(), y.toFloat()))) as? JSONObject)?.let { ElementInfo.parse("$it") }
        return "点不到" + if (target == null) "" else "，那里是 ${target.selector}"
    }

    /** From now on, cooldowns only take a second. They are given by their names in [COOLDOWNS], along with what the game has for them. */
    fun hurry(cooldowns: Map<String, String>): String? {
        val answer = ask(game.ask(Question.Hurry(cooldowns.values.toList()))) as JSONObject
        isInHurry = true
        val found = answer.getJSONArray("found").run { List(length(), ::getString) }
        val missing = cooldowns.filterValues { it !in found }.keys
        return if (missing.isEmpty()) null else "这个版本的游戏里没有找到${missing.joinToString("、")}的冷却，这次按原来的速度打"
    }

    /** Has them take their time again, and tells what that has saved. */
    fun endHurry() {
        if (!isInHurry) return
        isInHurry = false
        val seconds = (ask(game.ask(Question.Hurry(emptyList()))) as JSONObject).getInt("skipped")
        if (seconds > 0) report("战斗加速：少等了" + (if (seconds >= 60) " ${seconds / 60} 分" else "") + " ${seconds % 60} 秒")
    }

    /** Gives the game some time to show what it has got from its server, or to do something else that can't be seen. */
    fun pause(seconds: Double = 1.5) = sleep((seconds * 1_000).toLong())

    /** Once the mouse hasn't moved for ten minutes, the game would think that nobody is there any more, and end the connection. */
    private fun sleep(time: Long) {
        val now = uptime()
        if (now - stirredAt > 60_000) {
            stirredAt = now
            isAtLeft = !isAtLeft
            game.onMouse(MouseAction.MOVE, game.width * if (isAtLeft) 0.45f else 0.55f, game.height * 0.5f)
            leave()
        }
        Thread.sleep(time)
    }

    /** Clicks on the only thing that fits, as long as there's nothing in front of it. */
    private fun press(selector: String) = isReady() && (ask(game.ask(Question.Press(selector))) == true).also { if (it) onPressed() }

    /** Clicks on the first thing that fits and that a click gets to. */
    private fun pressAny(selector: String) = isReady() && (ask(game.ask(Question.Click(selector))) is JSONObject).also { if (it) onPressed() }

    /**
     * Whether the game can take another click. While it still deals with the last one, some things never get an answer from the server,
     * and the game keeps waiting for that.
     */
    private fun isReady(): Boolean {
        if (isBusy()) {
            pressedAt = uptime()
            return false
        }
        val rest = pressedAt + MIN_GAP - uptime()
        if (rest > 0) Thread.sleep(rest)
        return true
    }

    private fun onPressed() {
        pressedAt = uptime()
        leave()
    }

    /** Otherwise, the game would show what it has to say about the thing that the mouse is on. */
    private fun leave() {
        if (!game.hasMouse) game.onMouse(MouseAction.LEAVE)
    }

    /** Clicks on something on the way to something else, once nothing is in front of it. */
    private fun go(selector: String): Boolean {
        messages.clear()
        if (!waitUntil(5.0) { has(selector) }) return false
        reveal(selector)
        return reach(selector, 5.0) { pressAny(selector) }
    }

    /**
     * Clicks on the only thing that fits. It isn't known what that leads to, so another window only gets closed if it's in front of
     * the thing for a while, or if there's something in it that fits as well.
     */
    fun click(selector: String, seconds: Double): String? {
        messages.clear()
        val start = uptime()
        var count = 0
        var isRevealed = false
        val isClicked = waitCalmly(seconds) {
            count = find(selector).size
            if (count == 1 && !isRevealed) {
                isRevealed = true
                reveal(selector)
            }
            when {
                count == 1 && press(selector) -> true
                count == 0 || uptime() - start < PATIENCE -> false
                count > 1 -> false.also { closeNews() }
                else -> {
                    expect(selector, isCovered = true)
                    // If there's no such window, what the click gets to can also be right next to it, such as its text
                    !closeNews() && pressAny(selector)
                }
            }
        }
        if (isClicked) {
            newsExpectedUntil = uptime() + 3_000
            changesExpectedUntil = newsExpectedUntil
            expectNews()
            return null
        }
        return when (count) {
            0 -> NOT_FOUND
            1 -> missing(selector)
            else -> "有 $count 个符合，请加上“多选一”规则"
        }
    }

    /** Changes to another part of a window by clicking on something, unless it's there already. */
    fun show(button: String, part: String, attempts: Int, seconds: Double?): String? {
        if (has(part)) return null
        var isClicked = false
        for (i in 1..attempts) {
            if (!go(button)) continue
            isClicked = true
            if (waitUntil(seconds ?: 8.0) { has(part) }) {
                letLoad(part)
                return null
            }
        }
        return messages.lastOrNull() ?: if (isClicked) "点了没有反应" else missing(button)
    }

    /**
     * Opens a window by clicking on something. The window is the one that has a part like this. The game can have a message instead,
     * such as that this isn't available yet.
     */
    fun open(button: String, part: String, attempts: Int, seconds: Double?): String? {
        var isClicked = false
        for (i in 1..attempts) {
            if (!go(button)) continue
            isClicked = true
            // The first time, the game has to load some of the windows
            var end = uptime() + ((seconds ?: MAX_OPENING_TIME) * 1_000).toLong()
            while (uptime() < end) {
                if (has(part)) {
                    expect(part)
                    letLoad(part)
                    return null
                }
                if (closeNews(onlyMessages = true)) {
                    // That's probably all that there will be
                    end = uptime() + 2_000
                } else {
                    Thread.sleep(INTERVAL)
                }
            }
        }
        return messages.lastOrNull() ?: if (isClicked) "点了，但是窗口没有打开" else missing(button)
    }

    private fun missing(selector: String) = if (has(selector)) "被挡住了，或者不在画面里" else NOT_FOUND

    /** At first, something that has just come up can still have the numbers of the last one. A scroll bar only comes after them. */
    private fun letLoad(part: String) {
        if (!Selectors.isScrollBar(part)) pause()
    }

    /**
     * From now on, the window that has this part isn't in the way, and neither is anything behind it. If it's known that the part is
     * covered by something, that's in the way even though it had been opened on purpose.
     */
    private fun expect(part: String, isCovered: Boolean = false) {
        val own = find(Selectors.windows(part, LAYERS).joinToString()).lastOrNull()?.name
        if (own == null) {
            if (isCovered && has(part)) expected = emptySet()
            return
        }
        val names = find(LAYERS.joinToString { "$it > *" }).map { it.name }
        val behind = names.take(names.indexOf(own) + 1).toSet()
        expected = if (isCovered) behind else expected + behind
    }

    /** What comes up right after a plain click has probably been opened by that. Later on, the game has done that by itself. */
    private fun expectNews() {
        if (uptime() < newsExpectedUntil) expected = expected + findWindows().map { it.name }
    }

    /**
     * Clicks on something to get what's behind it, but only if it's there. That must never cost medals. [watch] is called right
     * before the click, and what it returns tells whether the game has reacted. By default, that's when the selector doesn't fit
     * any more.
     */
    fun take(what: String, selector: String, rest: Double, watch: (() -> () -> Boolean)?): String? {
        if (available(listOf(selector)).isEmpty()) return NOTHING
        if (isTrial) return null.also { note("$what：可以领取") }
        return takeQuietly(selector, rest, watch).also { if (it == null) note(what) }
    }

    private fun takeQuietly(selector: String, rest: Double, watch: (() -> () -> Boolean)?): String? {
        check(!isTrial)
        expect(selector)
        watchMedals()
        messages.clear()
        reveal(selector)
        val isDone = watch?.invoke() ?: { !has(selector) }
        var isPressed = false
        reach(selector, 3.0) { press(selector).also { isPressed = it } || !has(selector) }
        if (!isPressed) return if (has(selector)) "点不到，或者有几个符合" else "点之前已经变了，没有点"
        val start = uptime()
        // What a flow waits for can be wrong. If there's nothing left to click on and the game doesn't complain, it has worked all the same.
        fun hasVanished() = uptime() - start > PATIENCE * 2 && messages.isEmpty() && !has(selector) && !has(WAITING)
        settlingTime = maxOf(SETTLING_TIME, (rest * 1_000).toLong())
        val isTaken = waitUntil(MAX_REACTION_TIME) { isDone() || hasVanished() }
        // What it was is often only shown after that
        waitUntil(rest) { false }
        settlingTime = SETTLING_TIME
        watchMedals()
        return if (isTaken) null else messages.lastOrNull() ?: "游戏没有反应"
    }

    /** Does the same for everything that fits, one after another. */
    fun takeEach(what: String, selector: String, most: Int, rest: Double, watch: (() -> () -> Boolean)?): String? {
        if (available(listOf(selector)).isEmpty()) return NOTHING
        val initial = find(selector).size
        if (isTrial) return null.also { note("$what：可以领取 $initial 个") }
        val next = Selectors.alternatives(selector).map { it.replace(Selectors.RANKING, "") + ":direct:first" }
        var count = 0
        var problem: String? = null
        while (count < most) {
            val number = find(selector).size
            val target = next.firstOrNull(::has) ?: break
            problem = takeQuietly(target, rest, watch ?: { { find(selector).size < number } })
            if (problem != null) break
            count++
        }
        if (count > 0) note("$what：$count 次")
        return if (count > 0) null else problem ?: "点不到"
    }

    /**
     * Clicks on something for as often as that's free. The game tells how often that still is in the text of [counter], where it's
     * the first group of [free]. With several buttons, it's their turn one after another.
     *
     * The text can take a second to change. For that long, the game would already use up something else for another click. So
     * something is only clicked on as long as the text is still the same, see [Selectors.whileText].
     */
    fun takeFree(
        what: String, counter: String, buttons: List<String>, free: Regex, most: Int, rest: Double, watch: (() -> () -> Boolean)?,
    ): String? {
        fun numberIn(text: String?) = text?.let(free::find)?.run { groupValues.getOrElse(1) { value } }?.toIntOrNull()
        val initial = numberIn(text(counter)) ?: return NOTHING
        val available = if (initial == 0) emptyList() else available(buttons)
        if (available.isEmpty()) {
            val obstacle = if (initial == 0) null else obstacleOf(buttons)
            return if (obstacle == null) NOTHING else "还有 $initial 次，但是$obstacle"
        }
        if (isTrial) return null.also { note("$what：还能免费 $initial 次") }
        var count = 0
        var problem: String? = null
        while (count < minOf(initial, most, MOST)) {
            val text = text(counter)
            if (text == null || numberIn(text) != initial - count) break
            problem = takeQuietly(Selectors.whileText(counter, text, available[count % available.size]), rest) {
                val isDone = watch?.invoke()
                fun hasReacted() = text(counter) != text && isDone?.invoke() != false
                ::hasReacted
            }
            if (problem != null) break
            count++
        }
        if (count > 0) note("$what：$count 次")
        return if (count > 0) null else problem ?: NOTHING
    }

    /** Puts a text into a field, instead of what's in there. That can be how many of something to pay for, so it's looked at again. */
    fun type(selector: String, text: String): String? {
        val isDone = reach(selector, 5.0) { ask(game.ask(Question.Fill(selector, text))) == true }
        if (!isDone) return if (has(selector)) "填不进去。它被挡住了，不是能填写的输入框，或者有几个符合" else NOT_FOUND
        // What the game makes of it can depend on its server
        pause(0.5)
        val result = text(selector).orEmpty()
        return if (isAsTyped(text, result)) null else "要填 $text，游戏里却变成了“$result”"
    }

    /** The sum of the numbers, or null if there's nothing. With a key, they are those of that property. */
    fun sum(selector: String, key: String) = if (has(selector)) "${(measure(selector, key, isNumber = true) as Double).toLong()}" else null

    /** What can be read there, or the sum of the numbers in it. With a key, it's about that property instead. */
    fun measure(selector: String, key: String, isNumber: Boolean): Any {
        val values = if (key.isEmpty()) find(selector).map { it.label } else find(selector, key).mapNotNull { it[key] }
        return if (isNumber) values.sumOf { NUMBER.find(it.replace(",", ""))?.value?.toDouble() ?: 0.0 } else values
    }

    /** Whether a click would get to something that fits. If the selector chooses one of several things, it has to be that one. */
    private fun canReach(selector: String): Boolean {
        val reachable = find(Selectors.alternatives(selector).joinToString { it.replace(Selectors.RANKING, "") + CLICKABLE })
        return reachable.isNotEmpty() && find(selector).any { wanted -> reachable.any(wanted::isSameAs) }
    }

    /**
     * Moves the base, the world map or a list until a click gets to one of these things. On the ground, it's also moved away from the
     * edges, since its menu would be behind other parts of the game there.
     */
    fun center(selector: String, seconds: Double): String? {
        // Before that, it can also be where it can't be seen, whatever the selector says about that. It can't be another one each time.
        val target = Selectors.anywhere(selector).replace(":random", "")
        val isThere = { canReach(target) }
        if (!has(target)) {
            if (!waitCalmly(seconds) { has(target) }) return NOT_FOUND
            // The rest of the window can still be on its way
            pause(1.0)
        }
        val isOnGround = has("#global_layerMap:has(${Selectors.alternatives(target).joinToString { it.replace(Selectors.RANKING, "") }})")
        if (!isOnGround) {
            return if (isThere() || scroll(target, isThere)) null else "找到了，但是点不到。可能被挡住了，或者在另一页"
        }
        waitUntilStill(target)
        var previous = emptyList<Int>()
        for (i in 1..MAX_DRAGS) {
            val rect = find(target).firstOrNull()?.rect ?: return NOT_FOUND
            val (left, top, width, height) = rect
            val x = game.width / 2f - (left + width / 2)
            val y = game.height * 0.55f - (top + height / 2)
            val isCentral = abs(x) < game.width * 0.25f && abs(y) < game.height * 0.25f
            // The ground also has an end
            if (isCentral && isThere() || rect == previous) break
            previous = rect
            val distanceX = x.coerceIn(-game.width * 0.5f, game.width * 0.35f)
            val distanceY = y.coerceIn(-game.height * 0.5f, game.height * 0.35f)
            // There are no buttons where this starts
            drag(game.width * 0.6f, game.height * 0.6f, distanceX, distanceY)
        }
        return if (isThere()) null else "拖动之后还是点不到"
    }

    /** The last click can have been on something that moves the ground. That takes the game a moment to begin with, and a second to do. */
    private fun waitUntilStill(selector: String) {
        val rest = pressedAt + 500 - uptime()
        if (rest > 0) Thread.sleep(rest)
        var place: List<Int>? = null
        waitCalmly(3.0) {
            val previous = place
            place = find(selector).firstOrNull()?.rect
            place == previous
        }
    }

    /** Scrolls down in a list if that's all it takes for a click to get to something. */
    private fun reveal(selector: String) {
        // Otherwise, a part of it can be seen
        if (find(selector).firstOrNull()?.rect?.drop(2)?.all { it > 0 } != false) return
        scroll(Selectors.anywhere(selector)) { canReach(selector) }
    }

    /** Goes through the list that something is in from its beginning, and returns whether it was there at some point. */
    private fun scroll(selector: String, isThere: () -> Boolean): Boolean {
        val list = Selectors.scrollLists(selector).firstNotNullOfOrNull { find(it).lastOrNull() } ?: return false
        val bar = "${Selectors.named(list.name)} > ${Selectors.SCROLL_BAR}"
        val (_, top, _, height) = find("$bar > #mcBG").lastOrNull()?.rect ?: return false
        var end = top
        while (true) {
            // If something is in front of it, that would be clicked on instead
            val (x, y, width, length) = find("$bar > #mcScroller$CLICKABLE").lastOrNull()?.rect ?: return false
            drag(x + width / 2f, y + length / 2f, 0f, (end - y).toFloat())
            if (isThere()) return true
            if (end + length >= top + height) return false
            end = minOf(end + maxOf(length * 3 / 4, 8), top + height - length)
        }
    }

    private fun drag(startX: Float, startY: Float, x: Float, y: Float) {
        game.onMouse(MouseAction.MOVE, startX, startY)
        game.onMouse(MouseAction.DOWN, startX, startY)
        var done = false
        try {
            for (step in 1..DRAG_STEPS) {
                Thread.sleep(40)
                game.onMouse(MouseAction.MOVE, startX + x * step / DRAG_STEPS, startY + y * step / DRAG_STEPS)
            }
            Thread.sleep(100)
            done = true
        } finally {
            if (done) game.onMouse(MouseAction.UP, startX + x, startY + y) else game.onMouse(MouseAction.UP, -10_000f, -10_000f)
            if (!done || !game.hasMouse) game.onMouse(MouseAction.LEAVE)
        }
        Thread.sleep(300)
    }

    /**
     * Gets through a battle that has just been started, until it's possible to go on after it. If there isn't any, the game has usually
     * said why.
     */
    fun fight(isSkipped: Boolean, seconds: Double, special: String, onResult: (String) -> Unit): String? {
        val start = uptime()
        var isOn = false
        var isOverSince = 0L
        var end: Element?
        while (true) {
            end = find(LAYERS.joinToString { "$it > *:has($OUTCOME)" }).lastOrNull()
            if (end != null) break
            val time = (uptime() - start) / 1_000.0
            when {
                // Until it has loaded the battle, the game ignores that
                has(SKIP) -> {
                    isOn = true
                    if (isSkipped) pressAny(SKIP)
                }
                isBusy() -> {}
                // The player can have closed the window with the result themselves
                isOn && has("$BASE, $MAP") -> {
                    val now = uptime()
                    if (isOverSince == 0L) isOverSince = now
                    if (now - isOverSince > 15_000) return "没有看到战斗结果"
                }
                isOn -> {}
                closeNews(onlyMessages = true) -> {}
                // It could also have been about something else, so it takes a moment to be sure
                time > 3 && messages.isNotEmpty() -> return messages.last()
                time > MAX_OPENING_TIME -> return "没有打起来"
            }
            if (time > seconds) return "一直没有打完"
            sleep(if (isOn) 1_000 else INTERVAL * 2)
        }
        val window = Selectors.named(end.name)
        pause()
        val hasSpecial = special.isNotEmpty() && has("$window:has($special)")
        onResult(if (hasSpecial) "找到" else if (has("$window:has($VICTORY)")) "胜利" else "失败")
        waitUntilGone(window) { pressAny("$window #confirm_trBtn, $window #ok_trBtn, $window #btn_ok, $window #bAction") }
        // The game goes back to where it was, and often opens the window from before again. It loads that in several parts, so everything
        // can seem to be there for a moment.
        var calmSince = 0L
        waitCalmly(40.0) {
            val now = uptime()
            if (has("$WAITING, $SKIP") || !has("$BASE, $MAP")) calmSince = 0 else if (calmSince == 0L) calmSince = now
            calmSince != 0L && now - calmSince > 2_000
        }
        return null
    }

    /** Clicks on something to close a window. The game often has to ask its server then, so there's some time until the next attempt. */
    private fun waitUntilGone(selector: String, press: () -> Boolean) {
        var triedAt = 0L
        waitCalmly(12.0) {
            val isGone = !has(selector)
            if (!isGone && uptime() - triedAt > 3_000 && press()) triedAt = uptime()
            isGone
        }
    }

    /** The cities on the world map, and the one where the player is. */
    private class Cities(val all: List<City>, val current: City)
    private class City(val number: String, val name: String, val near: Set<String>)

    private fun findCities(): Cities? {
        val here = text("$WORLD_MAP > #currentName_tf[text^=当前所在]")?.substringAfter('：')?.trim() ?: return null
        val all = find("#city*", CITY_NAME, CITY_NUMBER, NEAR_CITIES).mapNotNull { city ->
            val near = NUMBER.findAll(city[NEAR_CITIES].orEmpty()).map { it.value }.toSet()
            City(city[CITY_NUMBER] ?: return@mapNotNull null, city[CITY_NAME] ?: "", near)
        }
        return all.find { it.name == here }?.let { Cities(all, it) }
    }

    private fun areNeighbors(a: City, b: City) = a.number in b.near || b.number in a.near

    /** Finds a city next to that of the player by a part of its name, and passes on its number. */
    fun findNeighbor(name: String, onFound: (String) -> Unit): String? {
        val cities = findCities() ?: return NO_MAP
        val city = cities.all.find { name in it.name && areNeighbors(it, cities.current) } ?: return "当前在${cities.current.name}，旁边没有$name"
        onFound(city.number)
        return null
    }

    /**
     * Finds the city from where to attack another one, and passes on its number. The game lets the player go to any city that belongs to
     * their country, as long as others of these are on the way there. They all have the same flag.
     */
    fun findGarrison(name: String, onFound: (String) -> Unit): String? {
        val cities = findCities() ?: return NO_MAP
        val flag = find("#city${cities.current.number} > #image > [picture]", PICTURE).firstOrNull()?.get(PICTURE) ?: return "看不出是哪个国家的城市"
        val own = find("#city*:has(> #image > [picture=\"${Selectors.escape(flag)}\"])", CITY_NUMBER).mapNotNull { it[CITY_NUMBER] }.toSet()
        val targets = cities.all.filter { name in it.name }
        if (targets.isEmpty()) return "地图上没有找到“$name”"
        val seen = mutableSetOf(cities.current.number)
        var reached = listOf(cities.current)
        while (reached.isNotEmpty()) {
            reached.find { city -> targets.any { areNeighbors(it, city) } }?.let {
                onFound(it.number)
                return null
            }
            reached = reached.flatMap { city -> cities.all.filter { it.number in own && areNeighbors(it, city) && seen.add(it.number) } }
        }
        return "从${cities.current.name}出发，没有通往${name}旁边的路"
    }

    /** Looks at a storage. The game only tells how much fits into it while the mouse is on the number at the top. */
    fun findStorage(resource: Resource): Storage? {
        val (left, top, width, height) = find(resource.tip).firstOrNull()?.rect ?: return null
        game.onMouse(MouseAction.MOVE, left + width / 2f, top + height / 2f)
        var amounts: List<Long>? = null
        waitCalmly(3.0) {
            val tip = text("$TIP[text*=容量]")
            amounts = tip?.let(CAPACITY::find)?.destructured?.toList()?.map { it.replace(",", "").toLong() }
            amounts != null
        }
        game.onMouse(MouseAction.MOVE, game.width / 2f, game.height * 0.6f)
        leave()
        return amounts?.let { (current, capacity) -> Storage(current, capacity) }
    }

    /** Something in the player's bag, or what there is to choose from in that. */
    class Item(val id: String, val name: String, val count: Int)

    /** Opens the bag at one of its pages, does something there, and leaves the bag the way it was. */
    private fun <T> inBag(page: String, onProblem: (String) -> T, action: () -> T): T {
        val wasOpen = has(BAG)
        if (!wasOpen && !has(BAG_BUTTON)) return onProblem("要先回到基地，才能打开背包")
        if (wasOpen) expect(BAG) else open(BAG_BUTTON, BAG, attempts = 2, seconds = null)?.let { return onProblem("打不开背包：$it") }
        turnTo(page)
        val result = action()
        // If something has gone wrong, they are still there
        for (window in listOf(CONTENTS, HOW_MANY)) if (has(window)) leaveWindow(window)
        if (!wasOpen) leaveWindow(BAG)
        return result
    }

    /** The game shows a page from its beginning, even if it's the one that's there already. */
    private fun turnTo(page: String) {
        go("$BAG $page")
        pause(0.5)
    }

    private fun leaveWindow(window: String) = waitUntilGone(window) { pressAny("$window $CROSS") }

    /** Everything that's on this page of the bag. The game has more than one place for something if there's a lot of it. */
    private fun itemsInBag() = find(Selectors.BAG_ITEMS, ITEM_ID, ITEM_NAME).groupBy { it[ITEM_ID].orEmpty() }.map { (id, places) ->
        Item(id, places.first()[ITEM_NAME].orEmpty(), places.sumOf { place -> place.label.takeWhile(Char::isDigit).toIntOrNull() ?: 1 })
    }

    private fun countOf(id: String) = itemsInBag().find { it.id == id }?.count ?: 0

    /** Everything in the player's bag. */
    fun findItems(): List<Item>? = inBag(ALL_ITEMS, { null }, ::itemsInBag)

    fun countItem(id: String, onFound: (Int) -> Unit): String? = inBag(ALL_ITEMS, { it }) {
        onFound(countOf(id))
        null
    }

    /**
     * Uses something from the player's bag, but no more than there is of it. Passes on how many it was. Some things have several others in
     * them to choose from, where [choice] is the number of the one to take.
     */
    fun useItem(id: String, name: String, most: Int, choice: String, onUsed: (Int) -> Unit): String? = inBag(ALL_ITEMS, { it }) {
        val count = countOf(id)
        when {
            count == 0 -> "背包里没有$name"
            isTrial -> null.also { note("会用 ${minOf(count, most)} 个$name，现在有 $count 个") }
            else -> {
                var used = 0
                use(id, most, choice) { used += it }.also {
                    if (used > 0) note("用了 $used 个$name，还剩 ${count - used} 个")
                    onUsed(used)
                }
            }
        }
    }

    /** Uses something that's on this page of the bag, as many times as that takes. Tells each time how many it was. */
    private fun use(id: String, most: Int, choice: String, onUsed: (Int) -> Unit): String? {
        check(!isTrial)
        var rest = most
        while (rest > 0) {
            val before = countOf(id)
            if (before == 0) return null
            messages.clear()
            watchMedals()
            val problem = unpack(id, minOf(rest, before)) ?: takeContents(id, choice)
            // If there's an answer from the server at all, there's less of it now
            if (problem == null) waitUntil(MAX_REACTION_TIME) { countOf(id) < before }
            val count = before - countOf(id)
            if (count > 0) onUsed(count)
            watchMedals()
            if (problem != null || count <= 0) return problem ?: messages.lastOrNull() ?: "游戏没有反应"
            rest -= count
        }
        return null
    }

    /**
     * Has the game show what's in something in the bag. Most things aren't used before the button in that window is clicked on, but some of
     * them are at once, and there's no window then.
     */
    private fun unpack(id: String, count: Int): String? {
        val place = ".Grid[configData.id=$id]:has(#num_tf):first"
        val before = countOf(id)
        // One that's there already is about something else. It goes away with a click on anything but a thing in the bag.
        if (has(MENU)) waitCalmly(3.0) { pressAny("$BAG $ALL_ITEMS") && waitCalmly(1.0) { !has(MENU) } }
        center(place, 2.0)?.let { return it }
        // It comes up next to the mouse, and has a button to get rid of the thing as well
        if (!waitCalmly(5.0) { press(place) && waitCalmly(2.0) { has(MENU) } }) return "点不到这个物品"
        if (!waitCalmly(1.0) { has(USE) }) return "这个物品不能直接使用"
        if (!waitCalmly(3.0) { press(USE) }) return "点不到“使用”"
        fun isUsed() = messages.isNotEmpty() || countOf(id) < before
        waitCalmly(5.0) { has("$HOW_MANY, $CONTENTS") || isUsed() }
        if (has(HOW_MANY)) {
            expect(HOW_MANY)
            // The game lowers it to what's possible, for example because there isn't more room for it
            type("$HOW_MANY #count_tf", "$count")?.let {
                leaveWindow(HOW_MANY)
                return it
            }
            waitCalmly(3.0) { press("$HOW_MANY > #confirm_btn") }
            waitCalmly(5.0) { !has(HOW_MANY) && (has(CONTENTS) || isUsed()) }
        }
        if (has(CONTENTS)) expect(CONTENTS)
        return null
    }

    /** Takes what's in something that has just been unpacked. That's when it's used up. */
    private fun takeContents(id: String, choice: String): String? {
        if (!has(CONTENTS)) return null
        fun giveUp(reason: String) = reason.also { leaveWindow(CONTENTS) }
        val title = text("$CONTENTS #tTitle")
        if (title != itemsInBag().find { it.id == id }?.name) return giveUp("打开的是“$title”，不是要用的物品")
        if (has("$CONTENTS .Grid > #choose")) {
            if (choice.isEmpty()) return giveUp("里面有几样可以选，请先在“自选”里选好要哪一样")
            val mark = "$CONTENTS .Grid[id=$choice] > #choose"
            if (!has(mark)) return giveUp("里面没有编号是 $choice 的东西")
            if (!waitCalmly(3.0) { press(mark) }) return giveUp("选不中里面的东西")
        }
        val button = "$CONTENTS > #getReward_btn:not(:gray)"
        return if (waitCalmly(3.0) { press(button) }) null else giveUp("点不到“领取奖励”")
    }

    /** What there is to choose from in something in the bag. It isn't used for that. */
    fun findContents(id: String): List<Item>? = inBag(ALL_ITEMS, { null }) {
        // Other things could be used at once
        val kind = find(".Grid[configData.id=$id]:has(#num_tf)", ITEM_KIND).firstOrNull()?.get(ITEM_KIND)
        if (kind != WITH_CHOICE || unpack(id, 1) != null) return@inBag null
        val contents = find("$CONTENTS .Grid", "id").map { Item(it["id"].orEmpty(), it.label.substringBeforeLast('*').trim(), 1) }
        leaveWindow(CONTENTS)
        contents
    }

    /**
     * Fills up storages with cards from the bag until each of them has as much as this, or several times that. With packs, it also opens
     * those once there aren't enough cards. Passes on how many cards it was.
     */
    fun refill(resources: Set<Resource>, least: Long, isForSeveral: Boolean, opensPacks: Boolean, onUsed: (Int) -> Unit): String? {
        closeAll()
        val storages = resources.associateWith { findStorage(it) ?: return "没有看到${it.word}仓库的容量，要先回到基地" }
        for ((resource, storage) in storages) {
            if (storage.capacity < least) return "${resource.word}仓库最多只能装 ${amount(storage.capacity)}，装不下 ${amount(least)}"
        }
        val most = if (isForSeveral) Int.MAX_VALUE else 1
        return inBag(ALL_ITEMS, { it }) {
            var bag = itemsInBag()
            fun counts() = bag.associate { it.id to it.count }
            fun describe(items: Map<String, Int>, unit: String = "张") =
                items.entries.joinToString("、") { (id, count) -> "$count $unit${bag.find { it.id == id }?.name}" }
            var plan = Supplies.withCards(storages, least, most, counts())
            for (i in 1..MAX_PACKS) {
                if (plan != null || !opensPacks) break
                val packs = Supplies.withPacks(storages, least, most, counts())?.items ?: break
                if (isTrial) return@inBag null.also { note("会先打开 ${describe(packs, "个")}，再用里面的卡") }
                note("打开 ${describe(packs, "个")}")
                for ((id, count) in packs) use(id, count, "") {}?.let { return@inBag it }
                // They come in a moment later
                pause()
                bag = itemsInBag()
                plan = Supplies.withCards(storages, least, most, counts())
            }
            val cards = plan?.items ?: return@inBag missingFor(least, storages, counts())
            if (isTrial) return@inBag null.also { note(if (cards.isEmpty()) "仓库里已经够了" else "会用 ${describe(cards)}") }
            val used = mutableMapOf<String, Int>()
            if (cards.isNotEmpty()) turnTo(RESOURCES)
            val problem = cards.entries.firstNotNullOfOrNull { (id, count) -> use(id, count, "") { used.merge(id, it, Int::plus) } }
            if (used.isNotEmpty()) note("用了 ${describe(used)}")
            onUsed(used.values.sum())
            problem
        }
    }

    private fun missingFor(least: Long, storages: Map<Resource, Storage>, bag: Map<String, Int>): String {
        val poor = storages.filter { (resource, storage) ->
            Supplies.choose(maxOf(0, least - storage.current), storage.capacity - storage.current, resource.cards, bag) == null
        }
        return poor.entries.joinToString("，") { (resource, storage) -> "${resource.word}只有 ${amount(storage.current)}" } +
            "，背包里的卡不够补到 ${amount(least)}"
    }

    /**
     * Chooses one of the three generals that there are to hunt. The game doesn't say what kind they are, it only shows one picture out of
     * a series, with a number that it makes from the type and the quality. That only works as long as there's one for each known kind.
     */
    fun findGeneral(kinds: List<String>, onFound: (String) -> Unit): String? {
        val pictures = List(3) { find("#icon_enemy_$it").firstOrNull()?.frame }
        if (pictures.all { it == null }) return "请先打开剿灭将领"
        if (pictures.any { it != null && it.second != GENERALS.size }) return "游戏里将领的种类变了，应用还认不出是哪一个"
        val generals = pictures.map { "${it?.first}" }
        val place = kinds.map(generals::indexOf).firstOrNull { it >= 0 } ?: return "三个都不是要打的将领"
        onFound("${place + 1}")
        return null
    }

    private fun findWindows() = find(WINDOWS)

    /**
     * Closes the frontmost window that's in the way, and returns whether there was one. What has only just come up is left alone at first,
     * because the game can still be busy with it, and so that the player sees what it says.
     */
    private fun closeNews(onlyMessages: Boolean = false, isEnd: Boolean = false): Boolean {
        val windows = findWindows()
        val now = uptime()
        seenAt.keys.retainAll(windows.map { it.name }.toSet())
        for (window in windows) seenAt.getOrPut(window.name) { now }
        val others = windows.filter { it.name !in expected }
        fun isReady(window: Element) = isEnd || now - seenAt.getValue(window.name) >= settlingTime
        val front = others.lastOrNull() ?: return false
        // Something in front can come up again and again. What's behind it doesn't have to wait for that if a click gets there.
        val window = if (isReady(front)) front else others.lastOrNull { isReady(it) && has(closeButtons(Selectors.named(it.name))) } ?: return false
        // That's up to [fight], which has to tell how it went
        val selector = Selectors.named(window.name)
        if (!isEnd && has("$selector:has($OUTCOME)")) return false
        if (onlyMessages && !has("$selector #tMessage")) return false
        // Clicks don't get to anything as long as the game waits for its server
        if (has(WAITING)) return false
        close(window.name, window.title)
        return true
    }

    private fun close(name: String, title: String) {
        val window = Selectors.named(name)
        if (has("$window [text=重新连接]")) throw StopException("游戏的连接已经断开，请先在游戏里点“重新连接”")
        val message = text("$window #tMessage").orEmpty()
        val tries = attempts.merge(name, 1, Int::plus)!!
        if (tries == 1 && message.isNotBlank()) messages += message
        if (tries > MAX_TRIES) {
            throw StopException("有一个窗口关不掉" + message.ifBlank { title }.let { if (it.isEmpty()) "" else "：$it" })
        }
        val isClicked = ask(game.ask(Question.Click(closeButtons(window)))) is JSONObject || !has("$window $CROSS") && answer(window, message)
        // It takes a moment to go away
        val end = uptime() + if (isClicked) 1_500 else 300
        while (has(window)) {
            if (uptime() > end) return
            Thread.sleep(100)
        }
        closedCount++
    }

    /** Whatever closes a window without agreeing to anything, as far as a click gets there. */
    private fun closeButtons(window: String) =
        (CLOSE_BUTTONS.map { "$window $it" } + listOf("$window:has($ADVICE) #btn1_trBtn", "$window $SLOW_REPAIR")).joinToString { it + CLICKABLE }

    /**
     * Some messages can only be closed with a button. That's harmless if it's the only one and doesn't stand for a decision. Otherwise,
     * it's up to the player.
     */
    private fun answer(window: String, message: String): Boolean {
        val isResult = has("$window:has($RESULTS)")
        val button = if (isResult) "$window #ok_trBtn, $window #confirm_trBtn, $window #btn_ok" else "$window #bAction"
        val label = text(button)?.replace(" ", "") ?: return false
        if (label !in HARMLESS || isQuestion(message)) return false
        if (!isResult && (message.isBlank() || !has("$window.popup_cc") || has("$window #bVip"))) return false
        return press(button)
    }

    /** Closes every window, except for something that comes up again each time. */
    fun closeAll() {
        expected = emptySet()
        val closedBefore = closedCount
        while (findWindows().isNotEmpty()) {
            if (closedCount - closedBefore >= MAX_ROW) return note("有窗口关掉后总是马上又弹出来，先不管它")
            if (!isBusy()) closeNews(isEnd = true)
            Thread.sleep(200)
        }
    }

    /** Gets everything out of the way that isn't about the base. */
    fun begin() {
        leaveMap()
        if (!has(BASE)) throw StopException("请先回到自己的基地")
        closeAll()
        if (has(ICON)) return
        wasFolded = pressAny("#shrinkBtn")
        waitUntil(3.0) { has(ICON) }
    }

    /** Leaves the base the way it was. */
    fun end() {
        closeAll()
        // A flow can have come to its end there, for example because it was only a preview
        leaveMap()
        if (wasFolded) pressAny("#shrinkBtn")
    }

    /** Goes back to the base from the world map or the guild's campaign. */
    private fun leaveMap() {
        if (!has(MAP)) return
        closeAll()
        pressAny(BACK)
        waitUntil(20.0) { has(BASE) && !has(WAITING) }
        // It ignores clicks until the base is complete
        pause(3.0)
    }

    /**
     * Ends everything if there are fewer medals than before. That can't undo anything, but it keeps the same from happening again. The
     * game shortens large numbers, so there isn't always one to look at.
     */
    fun watchMedals() {
        val number = text("#mcCredits2 #tR")?.replace(",", "")?.toIntOrNull() ?: return
        val previous = medals
        medals = number
        if (previous != null && number < previous) throw StopException("勋章从 $previous 变成了 $number，为安全起见已停止")
    }

    companion object {
        /** What windows are in, from the back to the front. */
        private val LAYERS = listOf("#global_layerWindows", "#global_layerMessages", "#global_layerTop")

        /** There was just nothing to do. */
        const val NOTHING = ""

        /** What counters say in most of the windows. */
        val FREE = Regex("""免费\D*(\d+)/\d+""")

        private const val NOT_FOUND = "没有找到"
        private val NUMBER = Regex("""-?\d+(\.\d+)?""")
        private val SPACE = Regex("""\s+""")

        /** How long the game itself can take to answer, in seconds. */
        private const val ANSWER_TIME = 30L

        /** How often to look whether something has changed, in milliseconds. */
        private const val INTERVAL = 250L

        /** How long something can take to come up, before it seems to be behind something else. In milliseconds. */
        private const val PATIENCE = 1_500L
        private const val MAX_OPENING_TIME = 15.0

        /** How long the server can take to answer. In seconds, and in milliseconds while the game says that it's waiting. */
        private const val MAX_REACTION_TIME = 8.0
        private const val MAX_WAITING = 60_000L

        /** How much time to leave after that for what couldn't be closed in the meantime, in milliseconds. */
        private const val RECOVERY_TIME = 3_000L

        /** How much time to leave at least between clicks, and before closing a window that has come up. In milliseconds. */
        private const val MIN_GAP = 700L
        private const val SETTLING_TIME = 1_000L
        private const val MAX_TRIES = 8

        /** How many windows there can be in a row before something seems to be wrong. */
        private const val MAX_ROW = 40

        /** More than there ever is for free. */
        private const val MOST = 30
        private const val DRAG_STEPS = 10

        /** How often to drag the ground at most. */
        private const val MAX_DRAGS = 8

        /** Only one of these is there at a time: a button of the player's own base, or a panel of the world map or that of the guild's campaign. */
        private const val BASE = "#bHero"
        private const val WORLD_MAP = "#currentInfoPanel:has(> #battleCD_tf)"
        private const val MAP = "$WORLD_MAP, #currentInfoPanel:has(> #tBattleCD)"

        /** The last button at the bottom of a map leads back to the base. The background can be as wide as all of them. */
        private const val BACK = ".CountryButtom_CLIP > MovieClip:right, .GVEBottomPanelClip > MovieClip:not(.UI_BOTTOM_BG):right"
        private const val CITY_NAME = "data.dataBase.cityName"
        private const val CITY_NUMBER = "data.dataBase.id"
        private const val NEAR_CITIES = "data.dataBase.nearCity"
        private const val PICTURE = "picture"
        private const val NO_MAP = "请先打开世界地图"

        /** The player's bag, with the button for it and its pages. A click on something there brings up a menu. */
        private const val BAG = ".BagPanel_Clip"
        private const val BAG_BUTTON = "#bBag"
        private const val ALL_ITEMS = "#tab_0"
        private const val RESOURCES = "#tab_1"
        private const val MENU = "$BAG > #bagMenu > #btn1"
        private const val USE = "$MENU:has(> [text=使用]):not([_enabled=false])"
        private const val ITEM_ID = "configData.id"
        private const val ITEM_NAME = "configData.name"
        private const val ITEM_KIND = "configData.type"
        private const val WITH_CHOICE = "11"

        /** Asks how many to use, and shows what's in them. */
        private const val HOW_MANY = ".BatchUse_Clip"
        private const val CONTENTS = ".OpenGiftBag_Clip"

        /** How often to open packs until there are enough cards. There can be other packs in them. */
        private const val MAX_PACKS = 5

        /** What the game shows about the thing that the mouse is on, such as `容量：11,342,546/20,000,000`. */
        private const val TIP = ".bubblepopup_CLIP #mcText"
        private val CAPACITY = Regex("""容量\D*([\d,]+)\s*/\s*([\d,]+)""")

        /** The button of a battle to go straight to its end. It isn't named itself, but its text is right in front of it. */
        private const val SKIP = ".UI_VISITOR_CLIP > #tA[text=跳过]"

        /** Only there in the windows at the end of battles, and what shows that the player has won. The last one is about mines. */
        private const val OUTCOME = "#result_title, #item4 ~ #btn_ok, #btn_ok ~ #item4, #tMessage[text*=占领该矿场]"
        private const val VICTORY = "#result_title[frame=1], #mc_bg[frame=1], #tMessage[text*=胜利]"

        /** Only there in the window that explains how to become stronger after a defeat. */
        private const val ADVICE = "#btnDisbaled"

        /** After an attack on the base, the player has to choose between this and repairs for medals. There's no other way to close that. */
        private const val SLOW_REPAIR = "#bAction:has(> [text=缓慢修复])"

        /** An activity that's always there. */
        private const val ICON = "[_id=task]"

        /** Only fits what a click gets to. */
        private const val CLICKABLE = ":clickable"

        /** Says that the game waits for its server. */
        private const val WAITING = ".PLEASEWAITMC"

        private const val CROSS = "[picture=frame_button_close]"
        private val CLOSE_BUTTONS = listOf(
            CROSS, "#hideBtn", "#closeBtn", "#close_btn", "#bClose", "#btnClose", "#btn_close", "#b_close", "#mc_close", "[picture=*/btnClose.png]",
        )

        /** What there is in windows that only show which general or hero the player has got, or how a battle went. */
        private const val RESULTS = "#soul_tf, #panelGetHero, #panelGetLetter, #mc_rewardImg_0, $OUTCOME"

        /** Everything with one of these buttons is a window. There are also texts that fly by, and the list of friends. */
        private val WINDOWS = (CLOSE_BUTTONS + listOf("#bAction", "#ok_trBtn", "#confirm_trBtn", "#btn_ok", ADVICE)).joinToString().let { buttons ->
            LAYERS.joinToString { "$it > *:has($buttons)" } + ", .popup_error"
        }

        private val HARMLESS = setOf("确定", "知道了", "我知道了")
        private val QUESTIONS = listOf("是否", "消耗", "花费", "购买", "充值", "兑换", "需要支付", "？", "?")

        /** Large numbers the way that the game writes them. */
        private fun amount(number: Long) = "%,d".format(number)

        /** The game can lower a number to what's possible, but it must never be more than what the player wants. */
        fun isAsTyped(text: String, result: String): Boolean {
            val most = text.trim().toLongOrNull() ?: return true
            val number = result.replace(",", "").trim().toLongOrNull()
            return number != null && number <= most
        }

        private val BOUGHT = Regex("成功(购买|兑换)|(购买|兑换)成功")

        /** Whether it's up to the player what to say to that. Once something has been bought, there's nothing to decide any more. */
        fun isQuestion(message: String) = BOUGHT.replace(message, "").let { rest -> QUESTIONS.any { it in rest } }
    }
}
