package com.redwar.core

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Something to ask the game. The answers are in JSON. */
sealed interface Question {
    /** Describes what there is at this place. */
    class At(val x: Float, val y: Float) : Question

    /** Finds out how to select what there is at this place. */
    class Record(val x: Float, val y: Float) : Question

    /**
     * Finds everything that fits a selector, such as `#panel > .Item [text=…]`. The answer is an array, or a string if the selector is
     * wrong. The keys are for values to add, like those in a selector, or `*` for all that the game knows, with commas between them. See
     * `core/src/inspect/selector.rs` in Ruffle's source.
     */
    class Find(val selector: String, val keys: String) : Question {
        companion object {
            /** Instead of a list of keys: just whether anything fits. This can't be a property path. */
            const val PRESENCE = "?"

            /** First in the list of keys when the results won't be used for clicking. */
            const val WITHOUT_POINT = "!point"
        }
    }

    /** Lists the parts of what fits a selector, down to this depth. This is plain text. */
    class Outline(val selector: String, val depth: Int) : Question

    /**
     * Clicks on the first thing that fits a selector and that a click gets to. The answer is that thing like with [Find], or `null` if
     * there's none. Nothing can change in the game between the search and the click.
     */
    class Click(val selector: String) : Question

    /** A single, directly reachable match, or no click. The game resolves it and clicks in one turn. */
    class Press(val selector: String) : Question

    /** One down/up pair, conditional on the surface still having this size. */
    class Tap(val x: Int, val y: Int, val width: Int, val height: Int) : Question

    /** Puts a text into the only field that fits a selector, instead of what's in there. The answer is whether that has worked. */
    class Fill(val selector: String, val text: String) : Question

    /**
     * Has everything be over after a second that's counted down in functions of the game with one of these texts. With none, or once no flow
     * runs any more, it takes its time again. The answer tells for which `found` texts there is something, and how many seconds were
     * `skipped` until now.
     */
    class Hurry(val texts: List<String>) : Question
}

/** What the mouse does. The numbers are those that the player knows them by. */
enum class MouseAction { MOVE, DOWN, UP, LEAVE, WHEEL }

/**
 * A game that runs, the way that flows and the recorder use it. Each platform has its own way to get to it. All places are in pixels of what
 * it's shown on.
 */
abstract class Game {
    abstract val width: Int
    abstract val height: Int

    /** Whether there's a mouse that stays where it is after a click. Otherwise, there's none in the game either once a click is over. */
    abstract val hasMouse: Boolean

    /** Those that wait for an answer of the game. */
    private val questions = ConcurrentHashMap<Long, CompletableFuture<String?>>()
    private val lastQuestion = AtomicLong()

    /** For [MouseAction.WHEEL], the position is the distance in lines. */
    abstract fun onMouse(action: MouseAction, x: Float = 0f, y: Float = 0f)

    /** Passes on a question, with a number for [onAnswer]. Returns false if the game isn't there any more. */
    protected abstract fun send(id: Long, question: Question): Boolean

    /** Has the clicks not be done any more that belong to questions with numbers up to this one. */
    protected abstract fun cancelClicks(through: Long)

    /** Returns null for a valid selector, or the part starting at the first error. */
    abstract fun selectorError(selector: String): String?

    /** The result is null if the game has ended or hasn't started yet. */
    fun ask(question: Question) = askWhile(question) { true }

    /** Reserve the number before checking for a stop, so a concurrent cancelClicks covers this click too. */
    internal fun askWhile(question: Question, active: () -> Boolean): CompletableFuture<String?> {
        val id = lastQuestion.incrementAndGet()
        val answer = CompletableFuture<String?>()
        questions[id] = answer
        if (!active() || !send(id, question)) onAnswer(id, null)
        return answer
    }

    fun find(selector: String, vararg keys: String) = ask(Question.Find(selector, keys.joinToString(",")))

    fun cancelClicks() = cancelClicks(lastQuestion.get())

    protected fun onAnswer(id: Long, answer: String?) {
        questions.remove(id)?.complete(answer)
    }

    /** There won't be any more answers. */
    protected fun endQuestions() = questions.keys.forEach { onAnswer(it, null) }
}

/** In milliseconds, and only good for telling how much time has passed. */
internal fun uptime() = System.nanoTime() / 1_000_000
