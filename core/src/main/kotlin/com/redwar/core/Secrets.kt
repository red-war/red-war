package com.redwar.core

import java.io.BufferedReader
import java.io.Writer
import java.net.URLDecoder

/** Takes out what others could log in with, so that the player can pass a text on. */
object Secrets {
    /** What the links and logs of the game call such things. */
    private const val NAMES = "access_token|openid|openkey|pfkey|p?_?skey|pt_?[a-z0-9_]*|uin|token|ticket|sig|cookie"
    private val parameters = Regex("""(?i)\b($NAMES)(["']?\s*[=:]\s*["']?)[^\s&"',;)}\]]+""")
    private val queries = Regex("""(https?://[^\s?"'<>]+\?)[^\s"'<>)]+""")

    /** Shorter values are such as `qqgame`, which aren't secret. */
    private const val MIN_LENGTH = 8

    /** Work on batches of whole log entries. A value can straddle a read or be on the next line of the same entry. */
    fun redactLog(input: BufferedReader, output: Writer, links: List<String>) {
        val entry = Regex("""^\d\d:\d\d:\d\d\.\d\d\d """)
        val batch = StringBuilder()
        fun flush() {
            output.write(redact(batch.toString(), links))
            batch.setLength(0)
        }
        while (true) {
            val line = input.readLine() ?: break
            if (batch.length >= 64 * 1024 && entry.containsMatchIn(line)) flush()
            batch.appendLine(line)
        }
        if (batch.isNotEmpty()) flush()
    }

    /** Whatever is in the given links doesn't stay either, wherever else it is. */
    fun redact(text: String, links: List<String>): String {
        val values = links.flatMap { GameLink.parametersOf(it).values }.flatMap { listOf(it, decode(it)) }
        return values.distinct().filter { it.length >= MIN_LENGTH }
            .fold(text) { redacted, value -> redacted.replace(value, "***") }
            .replace(queries, "$1***")
            .replace(parameters, "$1$2***")
    }

    private fun decode(value: String) = try {
        URLDecoder.decode(value, "UTF-8")
    } catch (_: IllegalArgumentException) {
        value
    }
}
