package com.redwar.core

import org.json.JSONException
import org.json.JSONObject
import java.util.concurrent.CompletableFuture

/**
 * Finds out what the player taps on, and how to select that again. It has to look before the game gets to know about the touch, since
 * that can already change everything, but the tap only counts once the finger has gone up without moving away.
 */
class FlowRecorder(
    /** Whether the game doesn't get the touch at all. */
    val pickOnly: Boolean,
    /** Does something on the thread that everything here is called from. */
    private val post: (() -> Unit) -> Unit,
    private val pointsOnly: Boolean = false,
    private val onTap: (Tap) -> Unit,
) {
    /** A selector, how many things fit it without the rule at its end, and that rule. */
    class Suggestion(val selector: String, val count: Int, val rule: String)

    class Tap(
        /** Ways to select it, with the best one first. */
        val choices: List<Suggestion>,
        /** What to call it, as far as that's known. */
        val name: String?,
        /** Whether it's on the ground of the base, which can be somewhere else the next time. */
        val isOnMap: Boolean,
        /** In the game's client area at the time the button went down. */
        val point: Clicker.Point? = null,
    )

    private val pending = ArrayDeque<CompletableFuture<Tap>>()
    private var onFinished: (() -> Unit)? = null
    private var finished = false

    /** Returns what to call if this was a tap. */
    fun down(game: Game, x: Float, y: Float): () -> Unit {
        val width = game.width
        val height = game.height
        val point = if (x >= 0 && x < width && y >= 0 && y < height) Clicker.Point(x.toInt(), y.toInt(), width, height) else null
        // No AVM2 inspection is needed to record raw positions, including empty ground.
        if (pointsOnly) return { if (!finished && point != null) onTap(Tap(emptyList(), null, false, point)) }
        val choices = game.ask(Question.Record(x, y))
        val element = game.ask(Question.At(x, y))
        return {
            if (!finished) {
                // The answers can arrive in a different order than the taps.
                val tap = choices.thenCombine(element) { c, e -> read(c, e, point) }
                pending.addLast(tap)
                tap.whenComplete { _, _ -> post(::deliver) }
            }
        }
    }

    private fun deliver() {
        while (pending.firstOrNull()?.isDone == true) {
            val answer = pending.removeFirst()
            if (!answer.isCompletedExceptionally) onTap(answer.join())
        }
        if (pending.isEmpty()) onFinished?.let {
            onFinished = null
            it()
        }
    }

    /** The player can be done while the game still works on what the last tap was about. */
    fun finish(onFinished: () -> Unit) {
        finished = true
        this.onFinished = onFinished
        if (pending.isEmpty()) deliver()
    }

    companion object {
        /** From the answers to [Question.Record] and [Question.At]. */
        fun read(choices: String?, element: String?, point: Clicker.Point? = null): Tap {
            val info = try {
                element?.let(ElementInfo::parse)
            } catch (_: JSONException) {
                null
            }
            val own = info?.shortcut?.let { Suggestion(it, 1, "") }
            return Tap(listOfNotNull(own) + readChoices(choices), info?.let(::nameOf), info?.kind == ElementInfo.BUILDING, point)
        }

        private fun readChoices(answer: String?): List<Suggestion> = try {
            val choices = answer?.let { JSONObject(it).getJSONArray("choices") }
            List(choices?.length() ?: 0) { index ->
                val choice = choices!!.getJSONObject(index)
                Suggestion(Selectors.describe(choice.getString("selector")), choice.getInt("count"), choice.getString("rank"))
            }
        } catch (_: JSONException) {
            emptyList()
        }

        /** Something short that the player would call it, without what's only the case at the moment, such as `[可生产]`. */
        private fun nameOf(info: ElementInfo): String? {
            val name = info.name?.replace(Regex("""\s*[\[(（【].*"""), "")?.split('：', '\n', '，', '。')?.first()?.trim() ?: return null
            val letters = name.count(Char::isLetter)
            // The file of a picture isn't called what the player sees in it
            val isFile = name.none { it > '\u2E80' } && (info.kind == ElementInfo.PICTURE || name.any { it == '_' || it.isDigit() })
            if (isFile || letters < 2 || letters * 2 < name.length) return null
            return if (name.length > MAX_NAME) name.take(MAX_NAME - 1) + "…" else name
        }

        private const val MAX_NAME = 12
    }
}
