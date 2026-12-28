package com.redwar.core

import java.io.InputStream

/**
 * A flow as a message that players send to each other. What a file is called isn't a part of its text, so the message begins with a comment
 * that tells the name, such as `# 流程：每日收菜`.
 */
object FlowText {
    private val HEAD = Regex("""\s*#\s*流程\s*[：:]\s*(\S.*?)\s*""")
    private val FENCE = Regex("""\s*```.*""")
    private val STEPS = Regex("""(?m)^步骤\s*:""")

    /** Messengers use these instead of a usual space, or add them where nobody can see it. */
    private val SPACES = Regex("[\\u00A0\\u2000-\\u200A\\u202F]")
    private val INVISIBLE = Regex("[\\u200B-\\u200F\\u202A-\\u202E\\u2060\\uFEFF]")
    private val LINE_END = Regex("\\r\\n|[\\r\\u2028\\u2029]")

    fun pack(name: String, text: String) = "# 流程：$name\n$text"

    /** Undoes what other apps have done to the text on its way. After that, its lines are those that mistakes are about. */
    fun clean(text: String): String {
        val lines = text.replace(LINE_END, "\n").replace(INVISIBLE, "").replace(SPACES, " ").lines()
        // Some of them show it as code, with other words around it
        val fences = lines.indices.filter { FENCE.matches(lines[it]) }
        val own = if (fences.isEmpty()) lines else lines.subList(fences[0] + 1, fences.getOrElse(1) { lines.size })
        return own.dropWhile(String::isBlank).dropLastWhile(String::isBlank).joinToString("\n") { line ->
            val start = line.indexOfFirst { it != ' ' && it != WIDE_SPACE }.coerceAtLeast(0)
            line.take(start).replace("$WIDE_SPACE", "  ") + line.drop(start).trimEnd()
        }
    }

    /** Returns the name, if the text tells that, and the flow itself. */
    fun unpack(text: String): Pair<String?, String> {
        val name = HEAD.matchEntire(text.substringBefore('\n'))?.groupValues?.get(1) ?: return null to text
        return name to text.substringAfter('\n', "")
    }

    /** Does that with a text that is [clean]. Mistakes are given by their line in it. */
    fun read(text: String): Pair<String?, Flow> {
        FlowYaml.read(text)
        // The name isn't a comment of the flow
        return unpack(text).let { (name, own) -> name to FlowYaml.read(own) }
    }

    /** Reads a file and closes it. */
    fun decode(input: InputStream): String {
        val data = ByteArray(FlowYaml.MAX_SIZE + 1)
        var size = 0
        input.use {
            while (size < data.size) {
                val length = it.read(data, size, data.size - size)
                if (length < 0) break
                size += length
            }
        }
        require(size < data.size) { "文件不能超过 ${FlowYaml.MAX_SIZE / 1024} KB" }
        val text = try {
            data.decodeToString(0, size, throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            throw IllegalArgumentException("这不是 UTF-8 编码的文本文件")
        }
        return text.removePrefix("\uFEFF").replace("\r\n", "\n")
    }

    /**
     * Returns the flow from a file with its name, which is that of the file unless its text has another one. The lambda returns a flow that
     * comes with the program.
     */
    fun adopt(file: String, text: String, builtIn: (String) -> Flow?): Pair<String, Flow> {
        require(text.isNotBlank()) { "这个文件是空的" }
        val (title, flow) = if (OldFlow.EXTENSION in file) null to OldFlow.convert(text, builtIn) else read(clean(text))
        return (title ?: file.substringBeforeLast(".yaml").substringBeforeLast(".yml").substringBefore(OldFlow.EXTENSION).removeSuffix(".txt")) to flow
    }

    /** Whether there's a point in trying to read this as a flow. */
    fun isLikely(text: String) = STEPS.containsMatchIn(clean(text))

    private const val WIDE_SPACE = '\u3000'
}
