package com.redwar.desktop

import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * A process that shows a window, or that knows about selectors. Its source is in the project's folder `native/windows`. Both sides send each
 * other messages by way of its standard input and output, each with its length and its kind in front of it. The first one tells what the
 * process is for. It ends along with this program.
 *
 * The lambdas are called on a thread of their own. The second one gets the code that the process has ended with, which is zero if all was well.
 */
class WindowProcess(task: JSONObject, name: String, private val onMessage: (JSONObject) -> Unit, private val onEnd: (Int) -> Unit) {
    private val process = ProcessBuilder(executable.path).redirectError(ProcessBuilder.Redirect.appendTo(errors)).start()
    private val output = DataOutputStream(BufferedOutputStream(process.outputStream, BUFFER))

    val isRunning get() = process.isAlive
    val pid get() = process.pid()

    init {
        send(task)
        thread(name = name, isDaemon = true, block = ::listen)
    }

    private fun listen() {
        val input = DataInputStream(process.inputStream.buffered(BUFFER))
        try {
            while (true) {
                val length = Integer.reverseBytes(input.readInt())
                input.readByte()
                onMessage(JSONObject(String(ByteArray(length).also(input::readFully))))
            }
        } catch (_: EOFException) {
            // It has ended
        } catch (_: IOException) {
        }
        if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly().waitFor()
        onEnd(process.exitValue())
    }

    /** Returns whether the process is still there. */
    fun send(message: JSONObject): Boolean {
        val content = message.toString().toByteArray()
        return write(MESSAGE, content.size) { output.write(content) }
    }

    /** A part of what has been downloaded. */
    fun sendData(id: Long, data: ByteArray, length: Int) = write(DATA, Long.SIZE_BYTES + length) {
        output.writeLong(java.lang.Long.reverseBytes(id))
        output.write(data, 0, length)
    }

    private fun write(kind: Int, length: Int, content: () -> Unit) = synchronized(output) {
        try {
            output.writeInt(Integer.reverseBytes(length))
            output.writeByte(kind)
            content()
            output.flush()
            true
        } catch (_: IOException) {
            false
        }
    }

    /** Nothing more is to come, so it ends by itself. */
    fun close() = synchronized(output) {
        try {
            output.close()
        } catch (_: IOException) {
            // It has ended already
        }
    }

    /** Has it end at once. Usually, it's told to do that itself. */
    fun kill() {
        process.destroyForcibly()
    }

    companion object {
        private const val MESSAGE = 0
        private const val DATA = 1
        private const val BUFFER = 64 * 1024

        /** Where the processes write what's wrong with them. */
        lateinit var errors: File

        /** Without that, neither pages nor games can be shown. */
        const val BROWSER_HINT = "需要系统的 WebView2。Windows 11 自带，Windows 10 没有的话，在微软网站搜索“WebView2 运行时”下载安装"

        /** Next to this program, unless a developer has said where else it is. */
        val executable: File by lazy {
            val own = System.getProperty("jpackage.app-path")?.let { File(it).parentFile }
            System.getProperty("redwar.window")?.let(::File) ?: File(own ?: File("."), "游戏窗口.exe")
        }
    }
}

/** Finds mistakes in selectors with the same code that games use for them, but without a game. */
class SelectorChecker {
    private val known = ConcurrentHashMap<String, String>()
    private val questions = ConcurrentHashMap<Long, CompletableFuture<String>>()
    private val last = AtomicLong()
    private var process: WindowProcess? = null

    /** Returns null for a valid selector, or the part starting at the first error. Can be called from any thread. */
    fun errorIn(selector: String): String? {
        val rest = known.getOrPut(selector) {
            val id = last.incrementAndGet()
            val answer = CompletableFuture<String>()
            questions[id] = answer
            val question = JSONObject().put("type", "check").put("id", id).put("selector", selector)
            synchronized(this) {
                val running = process?.takeIf { it.isRunning }
                if (running != null) running.send(question) else process = WindowProcess(question, "selectors", ::onAnswer) {}
            }
            answer.get(TIMEOUT, TimeUnit.SECONDS)
        }
        return rest.takeIf { it != VALID }
    }

    private fun onAnswer(message: JSONObject) {
        questions.remove(message.getLong("id"))?.complete(if (message.isNull("answer")) VALID else message.getString("answer"))
    }

    private companion object {
        /** Can't be what's left of a selector. */
        const val VALID = "\u0000"
        const val TIMEOUT = 20L
    }
}
