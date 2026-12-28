package com.redwar.desktop

import com.redwar.core.Secrets
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.lang.management.ManagementFactory
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** One file per window and run. Flush each sample so the last one survives a crash of the game process. */
internal class DetailLog(
    folder: File,
    private val links: List<String>,
    private val onFailure: (String) -> Unit,
) : Closeable {
    val file: File
    private val output: java.io.BufferedOutputStream
    private var closed = false
    private var written = 0L
    private var previous: Sample? = null
    private val system = ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean

    init {
        val directory = File(folder, "详细日志")
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("无法创建详细日志文件夹")
        val name = "红警大战详细日志_${LocalDateTime.now().format(DATE)}"
        var next = File(directory, "$name.txt")
        var number = 1
        while (!next.createNewFile()) next = File(directory, "${name}_${++number}.txt")
        file = next
        output = file.outputStream().buffered()
    }

    private class Sample(message: JSONObject) {
        val time = System.nanoTime()
        val cpu = message.optLong("cpu", -1)
        val game = message.optLong("gameCpu", -1)
    }

    /** CPU percentages are relative to one logical processor. All memory figures are in MiB. */
    @Synchronized
    fun sample(message: JSONObject) {
        if (closed) return
        val before = previous
        val now = Sample(message)
        previous = now
        val text = buildString {
            if (before != null && now.time > before.time) {
                fun usage(start: Long, end: Long) = if (start < 0 || end < start) "?" else
                    "%.1f%%".format(Locale.ROOT, (end - start) * 100_000.0 / (now.time - before.time))
                appendLine("cpu (one core): process ${usage(before.cpu, now.cpu)}, game thread ${usage(before.game, now.game)}")
            }
            fun mb(key: String) = message.optLong(key) shr 20
            append("memory (MiB): private ${mb("memory")}, working set ${mb("rss")} (peak ${mb("peakRss")}), handles ${message.optLong("handles")}")
            system?.let { append(", system free ${it.freeMemorySize shr 20} of ${it.totalMemorySize shr 20}") }
            appendLine()
            append(message.getString("text"))
        }
        note(text)
    }

    /** Never write a raw copy containing the game's login, even temporarily. */
    @Synchronized
    fun note(text: String) {
        if (closed) return
        val line = LocalDateTime.now().format(TIME) + " " + Secrets.redact(text, links) + "\n"
        val bytes = line.toByteArray()
        try {
            if (written + bytes.size > MAX_SIZE) {
                close()
                onFailure("已达到 40 MB，停止记录")
                return
            }
            output.write(bytes)
            output.flush()
            written += bytes.size
        } catch (_: IOException) {
            close()
            onFailure("写入详细日志失败，请检查磁盘空间")
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try {
            output.close()
        } catch (_: IOException) {
            // Each complete sample has already been flushed.
        }
    }

    private companion object {
        const val MAX_SIZE = 40_000_000L
        val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS", Locale.ROOT)
        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS", Locale.ROOT)
    }
}
