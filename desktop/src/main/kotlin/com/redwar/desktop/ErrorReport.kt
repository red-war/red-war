package com.redwar.desktop

import com.redwar.core.Secrets
import com.sun.management.OperatingSystemMXBean
import java.awt.GraphicsEnvironment
import java.io.File
import java.io.RandomAccessFile
import java.lang.management.ManagementFactory
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** What helps to find out what has gone wrong. The player can send that to whoever looks into it, since it has nothing of their logins. */
object ErrorReport {
    private const val MOST = 200_000

    val fileName: String get() = "红警多开错误报告_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date())}.txt"

    fun create(program: Program): String {
        val report = buildString {
            appendLine("红警多开 错误报告 ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date())}")
            appendLine("program: ${Program.VERSION}")
            appendLine("system: ${System.getProperty("os.name")} ${System.getProperty("os.version")}, ${System.getProperty("os.arch")}")
            val system = ManagementFactory.getOperatingSystemMXBean() as OperatingSystemMXBean
            appendLine("memory: ${system.freeMemorySize shr 20} of ${system.totalMemorySize shr 20} MB available, ${system.availableProcessors} threads")
            for (screen in GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices) {
                val shape = screen.defaultConfiguration
                appendLine("screen: ${shape.bounds.run { "$width x $height at $x, $y" }}, scale ${shape.defaultTransform.scaleX}")
            }
            appendLine("settings: ${program.settings.json}")
            for ((account, game) in program.games) {
                val figures = game.stats?.run { "%.1f pictures/s, %.1f frames/s, ${memory shr 20} MB, $latency ms".format(Locale.ROOT, pictures, frames) }
                appendLine("open: ${account.serverName} ${game.state} ${game.width} x ${game.height}, $figures")
            }
            appendLine("\n===== events =====\n${endOf(program.journal)}")
            appendLine("\n===== windows =====\n${endOf(WindowProcess.errors)}")
        }
        return Secrets.redact(report, program.accounts.logins.mapNotNull { it.link })
    }

    /** The last part is about what has just happened. */
    private fun endOf(file: File): String {
        if (!file.isFile) return ""
        return RandomAccessFile(file, "r").use { content ->
            content.seek(maxOf(0, content.length() - MOST))
            String(ByteArray((content.length() - content.filePointer).toInt()).also(content::readFully))
        }
    }
}
