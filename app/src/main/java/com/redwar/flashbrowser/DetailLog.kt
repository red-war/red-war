package com.redwar.flashbrowser

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import com.redwar.core.Secrets
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.io.Writer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Takes down how well the game runs in as much detail as possible, until the player passes that on to whoever has to find out why it's slow.
 * Only test versions of the app offer this.
 *
 * What the game itself does comes from its library, see `details.rs`. This adds everything else that happens, and what the system knows.
 */
object DetailLog {
    private const val INTERVAL = 2_000L

    /** How many of those it takes until there's something about the memory and the like. */
    private const val ROUNDS = 5

    /** Several hours. */
    private const val MAX_SIZE = 40_000_000L

    /** How much of it is enough to see what has happened before a crash. */
    private const val TAIL = 200_000

    @Volatile private var writer: Writer? = null
    private val clock = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)

    /** Even a full log should still be available for export when the player switches recording off. */
    @Volatile private var file: File? = null
    val isOn get() = file != null
    val isRecording get() = writer != null

    private fun fileOf(context: Context) = File(context.filesDir, "details.txt")

    @Synchronized
    fun start(context: Context, settings: String) {
        if (isOn) return
        val file = fileOf(context)
        val header = "红警大战 详细日志 ${Date()}\n${ErrorReport.describeDevice(context)}\nsettings: $settings\n"
        val session = try {
            file.bufferedWriter().also {
                writer = it
                it.write(header)
            }
        } catch (_: IOException) {
            close()
            return
        }
        this.file = file
        val system = SystemFigures(context.applicationContext)
        thread(isDaemon = true, name = "details", priority = Thread.MIN_PRIORITY) {
            write(system.describeHardware(), session)
            var round = 0
            while (writer === session) {
                write(system.describeThreads(), session)
                if (round++ % ROUNDS == 0) write(system.describe(), session)
                Thread.sleep(INTERVAL)
            }
        }
    }

    /** Can always be called, from any thread. */
    fun note(text: String) {
        writer?.let { write(text, it) }
    }

    @Synchronized
    private fun write(text: String, session: Writer) {
        if (writer !== session) return
        try {
            session.write("${clock.format(Date())} $text\n")
            // The last lines are what matters most after a crash
            session.flush()
            if (file!!.length() > MAX_SIZE) close()
        } catch (_: IOException) {
            close()
        }
    }

    private fun close() {
        try {
            writer?.close()
        } catch (_: IOException) {
        }
        writer = null
    }

    /** Set this recording aside so starting another one can't truncate the file being exported. */
    @Synchronized
    fun stop(context: Context): File? {
        close()
        val recording = File(context.cacheDir, "details-${System.nanoTime()}.tmp")
        if (file?.renameTo(recording) != true) return null
        file = null
        return recording
    }

    fun export(recording: File, target: File, links: List<String>) {
        try {
            recording.bufferedReader().use { input ->
                target.bufferedWriter().use { output -> Secrets.redactLog(input, output, links) }
            }
        } finally {
            recording.delete()
        }
    }

    /** What was taken down until the app has crashed, if there's anything. Read only the tail, allowing for UTF-8. */
    @Synchronized
    fun readLast(context: Context): String? {
        val file = fileOf(context).takeIf { !isOn && it.exists() } ?: return null
        return RandomAccessFile(file, "r").use { input ->
            val length = input.length()
            val bytes = ByteArray(minOf(length, TAIL * 4L).toInt())
            input.seek(length - bytes.size)
            input.readFully(bytes)
            bytes.toString(Charsets.UTF_8).takeLast(TAIL)
        }
    }
}

/** What the system tells about the app and the phone. Not every phone tells everything. */
private class SystemFigures(private val context: Context) {
    private val power = context.getSystemService(PowerManager::class.java)
    private val ticks = Os.sysconf(OsConstants._SC_CLK_TCK).coerceAtLeast(1)
    private val cores = Runtime.getRuntime().availableProcessors()

    /** How long each thread has run until the last time, by its number. */
    private var lastTimes = emptyMap<String, Long>()
    private var lastTime = SystemClock.elapsedRealtime()

    /** Files about the graphics processor that apps can read here. Each maker has others. */
    private val graphics = listOf(
        "/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage", "/sys/class/kgsl/kgsl-3d0/gpuclk", "/sys/class/kgsl/kgsl-3d0/max_gpuclk",
        "/sys/class/kgsl/kgsl-3d0/temp", "/sys/class/misc/mali0/device/utilization", "/sys/class/misc/mali0/device/clock",
        "/sys/kernel/gpu/gpu_busy", "/sys/kernel/gpu/gpu_clock", "/sys/kernel/gpu/gpu_max_clock", "/sys/kernel/ged/hal/gpu_utilization",
        "/proc/gpufreq/gpufreq_var_dump", "/proc/gpufreqv2/gpufreq_status",
    ).filter { read(it) != null }

    private fun read(path: String) = try {
        File(path).readText().trim()
    } catch (_: IOException) {
        null
    }

    fun describeHardware(): String {
        val clocks = (0 until cores).map { (read("${clockOf(it)}cpuinfo_max_freq")?.toLongOrNull() ?: 0) / 1_000 }
        return "$cores cores with up to ${clocks.joinToString(" ")} MHz; about the graphics: ${graphics.ifEmpty { "nothing" }}"
    }

    private fun clockOf(core: Int) = "/sys/devices/system/cpu/cpu$core/cpufreq/"

    /** How busy threads have been since the last time, and where they have run. */
    fun describeThreads(): String {
        val now = SystemClock.elapsedRealtime()
        val passed = (now - lastTime).coerceAtLeast(1)
        val times = mutableMapOf<String, Long>()
        val busy = File("/proc/self/task").list().orEmpty().mapNotNull { id ->
            val text = read("/proc/self/task/$id/stat") ?: return@mapNotNull null
            // The name can have spaces in it. After it, this starts with the third value
            val values = text.substringAfterLast(") ").split(' ')
            val time = (values[11].toLong() + values[12].toLong()) * 1_000 / ticks
            times[id] = time
            val part = (time - (lastTimes[id] ?: time)) * 100 / passed
            if (part < 2) null else part to "${text.substringAfter('(').substringBeforeLast(')')} $part% on ${values[36]}"
        }
        lastTimes = times
        lastTime = now
        val clocks = (0 until cores).joinToString(" ") { "${(read("${clockOf(it)}scaling_cur_freq")?.toLongOrNull() ?: 0) / 1_000}" }
        return "threads: ${busy.sortedByDescending { it.first }.joinToString { it.second }}; cores at $clocks MHz"
    }

    fun describe(): String {
        val status = read("/proc/self/status").orEmpty().lines()
        val parts = listOf("VmRSS", "RssAnon", "RssFile", "VmSwap", "Threads").joinToString { name ->
            "$name ${status.find { it.startsWith("$name:") }?.substringAfter(':')?.trim()}"
        }
        val figures = graphics.joinToString("") { "\n    ${it.substringAfterLast('/')}: ${read(it)?.replace('\n', ' ')?.take(200)}" }
        return "${ErrorReport.describeMemory(context)}; $parts\n    ${describeHeat()}$figures"
    }

    private fun describeHeat(): String {
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val heat = (battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, 0)
        val isPlugged = battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        val status = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) "${power.currentThermalStatus}" else "unknown"
        val headroom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) "${power.getThermalHeadroom(10)}" else "unknown"
        return "battery $heat °C, $level %, plugged in: $isPlugged; heat: status $status, $headroom of the limit; saving power: ${power.isPowerSaveMode}"
    }
}
