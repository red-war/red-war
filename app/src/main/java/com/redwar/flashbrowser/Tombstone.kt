package com.redwar.flashbrowser

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Describes a crash of native code, such as the browser's, from the record that Android 12 and later make of it.
 *
 * The record is a message in the Protocol Buffers format, see `tombstone.proto` in Android's source. It also has parts of
 * the memory in it, which are left out here because they could contain anything.
 */
object Tombstone {
    fun describe(record: ByteArray) = buildString {
        val crash = Message(record)
        crash.message(10)?.run {
            appendLine("signal ${number(1)} (${text(2)}), code ${number(3)} (${text(4)}), address 0x${number(9).toString(16)}")
        }
        crash.text(14).let { if (it.isNotEmpty()) appendLine("abort message: $it") }
        crash.messages(15).forEach { appendLine("cause: ${it.text(1)}") }

        val thread = crash.messages(16).find { it.number(1) == crash.number(6) }?.message(2) ?: return@buildString
        appendLine("thread ${thread.text(2)}, process ${crash.texts(9).joinToString(" ")}, up for ${crash.number(20)} s")
        thread.messages(4).forEachIndexed { index, frame ->
            val function = frame.text(4).let { if (it.isEmpty()) "" else " ($it+${frame.number(5)})" }
            appendLine("  #%02d pc %012x %s%s %s".format(index, frame.number(1), frame.text(6), function, frame.text(8)))
        }
    }

    private class Message(data: ByteArray) {
        /** The values of each field, which are either numbers or bytes. */
        private val fields = mutableMapOf<Int, MutableList<Any>>()

        init {
            val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            while (buffer.hasRemaining()) {
                val key = readNumber(buffer)
                val value: Any = when (val type = key.toInt() and 7) {
                    0 -> readNumber(buffer)
                    1 -> buffer.getLong()
                    2 -> ByteArray(readNumber(buffer).toInt()).also(buffer::get)
                    5 -> buffer.getInt().toLong()
                    else -> throw IllegalArgumentException("Unknown type of field: $type")
                }
                fields.getOrPut((key shr 3).toInt()) { mutableListOf() } += value
            }
        }

        fun number(field: Int) = fields[field]?.last() as? Long ?: 0
        fun texts(field: Int) = fields[field].orEmpty().map { String(it as ByteArray) }
        fun text(field: Int) = texts(field).lastOrNull().orEmpty()
        fun messages(field: Int) = fields[field].orEmpty().map { Message(it as ByteArray) }
        fun message(field: Int) = messages(field).lastOrNull()

        /** Numbers have seven bits per byte, with the lowest first. The eighth tells that there are more. */
        private fun readNumber(buffer: ByteBuffer): Long {
            var number = 0L
            var shift = 0
            do {
                val byte = buffer.get().toLong()
                number = number or ((byte and 0x7F) shl shift)
                shift += 7
            } while (byte < 0)
            return number
        }
    }
}
