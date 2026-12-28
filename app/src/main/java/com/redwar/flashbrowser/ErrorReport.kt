package com.redwar.flashbrowser

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Debug
import android.webkit.WebView
import androidx.annotation.RequiresApi
import com.redwar.core.Secrets
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Keeps a record of what happens in the app. Together with what the system knows about crashes, it makes a report that
 * the player can send to whoever looks into them.
 */
object ErrorReport {
    private const val MAX_EVENTS = 100_000
    private const val MAX_TRACE = 30_000
    private const val LOG_LINES = 3_000

    /** The app usually has around 5000. */
    private const val MANY_MAPPINGS = 12_000

    private lateinit var events: File

    /** Exists while the app is on the screen, since then. If it still does when the app starts, the app has crashed before. */
    private lateinit var visible: File

    /** Whether there was a crash that the player hasn't been told about yet. */
    var hasNews = false

    /** The most memory mappings that the app has had, as far as it has looked. */
    @Volatile
    private var mostMappings = 0

    /** Has to be called before anything else, as soon as the app starts. */
    fun start(context: Context) {
        events = File(context.filesDir, "events.txt")
        visible = File(context.filesDir, "visible")
        // Installing an update ends the app, too.
        val updatedAt = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        hasNews = visible.exists() && visible.lastModified() > updatedAt
        attempt { if (events.length() > MAX_EVENTS) events.writeText(events.readText().takeLast(MAX_EVENTS / 2)) }
        note("app started" + if (hasNews) " after a crash" else "")

        val system = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            note("crash in thread ${thread.name}: ${error.stackTraceToString()}")
            system?.uncaughtException(thread, error)
        }
    }

    /** Events are written right away, so that the last ones before a crash aren't lost. */
    @Synchronized
    fun note(event: String) {
        attempt { events.appendText("${format(System.currentTimeMillis())} $event\n") }
        DetailLog.note(event)
    }

    /** When an activity takes the place of another, it's shown before that is hidden. */
    private var visibleActivities = 0

    fun onActivityShown() {
        note("activity shown")
        visibleActivities++
        attempt { visible.run { delete(); createNewFile() } }
    }

    fun onActivityHidden() {
        note("activity hidden")
        if (--visibleActivities == 0) visible.delete()
    }

    /** Has to be called before the app ends itself. */
    fun onExit() {
        note("app ends itself")
        visible.delete()
    }

    /**
     * Notes how many memory mappings the app has if there are a lot more than before. A process can't have more than 65530.
     * Beyond that, everything that needs memory fails, and drivers for the graphics processor crash.
     */
    fun checkMappings() {
        val count = countMappings()
        if (count > maxOf(MANY_MAPPINGS, mostMappings + MANY_MAPPINGS / 2)) note("$count memory mappings")
        mostMappings = maxOf(mostMappings, count)
    }

    /** Notes what the app has its memory for. The system ends apps that take too much of it, and doesn't tell why. This takes a moment. */
    fun noteMemory(context: Context) = note(describeMemory(context))

    fun describeMemory(context: Context): String {
        val info = Debug.MemoryInfo().also(Debug::getMemoryInfo)
        fun size(name: String) = (info.getMemoryStat("summary.$name")?.toIntOrNull() ?: 0) / 1024
        val parts = listOf("private-other", "native-heap", "graphics", "code", "java-heap").joinToString { "$it ${size(it)}" }
        val available = ActivityManager.MemoryInfo().also(activityManager(context)::getMemoryInfo).availMem shr 20
        return "memory: ${size("total-pss")} MB ($parts), swapped ${size("total-swap")}, available $available"
    }

    private fun countMappings() = attempt { File("/proc/self/maps").useLines { it.count() } } ?: 0

    /** Files can't always be written, for example without any space left. That mustn't cause crashes of its own. */
    private fun <T> attempt(action: () -> T) = try {
        action()
    } catch (_: IOException) {
        null
    }

    /** Takes a moment. The report contains nothing of the links that the player is logged in with. */
    fun create(context: Context, settings: String, links: List<String>): File {
        val report = buildString {
            appendLine("红警大战 错误报告 ${format(System.currentTimeMillis())}")
            appendLine(describeDevice(context))
            appendLine("settings: $settings")
            appendLine("\n===== events =====\n${events.readText()}")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) appendLine("\n===== exits =====\n${describeExits(context)}")
            DetailLog.readLast(context)?.let { appendLine("\n===== details =====\n$it") }
            appendLine("\n===== log =====\n${readLog()}")
        }
        return newFile(context, "红警大战错误报告").apply { writeText(Secrets.redact(report, links)) }
    }

    /** For a text that goes to another app. The last one isn't needed any more. */
    fun newFile(context: Context, title: String): File {
        val folder = File(context.cacheDir, "reports")
        folder.deleteRecursively()
        folder.mkdirs()
        val time = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date())
        return File(folder, "${title}_$time.txt")
    }

    /** The app, and what it runs on. */
    fun describeDevice(context: Context): String {
        val webView = WebView.getCurrentWebViewPackage()
        val architecture = webView?.applicationInfo?.nativeLibraryDir?.substringAfterLast('/')
        val memory = ActivityManager.MemoryInfo().also(activityManager(context)::getMemoryInfo)
        return """
            app: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}), ${BuildConfig.BUILD_TYPE}
            device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}), ${Build.SUPPORTED_ABIS.joinToString()}
            system: Android ${Build.VERSION.RELEASE} (${Build.VERSION.SDK_INT}), ${Build.DISPLAY}
            webview: ${webView?.packageName} ${webView?.versionName} ($architecture), ${PageProcess.description}
            screen: ${context.resources.displayMetrics}
            memory: ${memory.availMem shr 20} of ${memory.totalMem shr 20} MB available, low: ${memory.lowMemory}
            memory mappings: ${countMappings()}, up to $mostMappings before
        """.trimIndent()
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun describeExits(context: Context) =
        activityManager(context).getHistoricalProcessExitReasons(null, 0, 0).joinToString("\n") { exit ->
            val trace = try {
                exit.traceInputStream?.use { it.readBytes() }?.let {
                    if (exit.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) Tombstone.describe(it)
                    else String(it).take(MAX_TRACE)
                }
            } catch (e: Exception) {
                // The app can do without the trace, but not without the rest of the report.
                "no trace: $e"
            }
            "${format(exit.timestamp)} $exit\n${trace.orEmpty()}"
        }

    /**
     * Apps only get to see their own part of the log. This leaves out copies of the memory that the browser writes there
     * when it crashes, because they are encoded, so nothing in them could be redacted.
     */
    private fun readLog() = try {
        val command = arrayOf("logcat", "-d", "-b", "main,crash", "-v", "threadtime", "-t", LOG_LINES.toString())
        Runtime.getRuntime().exec(command).inputStream.bufferedReader()
            .useLines { lines -> lines.filterNot { " crashpad" in it }.joinToString("\n") }
    } catch (e: IOException) {
        e.toString()
    }

    private fun activityManager(context: Context) = context.getSystemService(ActivityManager::class.java)

    private fun format(time: Long) = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT).format(Date(time))
}
