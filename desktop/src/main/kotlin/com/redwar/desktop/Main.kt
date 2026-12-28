package com.redwar.desktop

import com.redwar.core.Downloads
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import javax.swing.SwingUtilities
import kotlin.system.exitProcess

/** Kept for as long as the program runs. */
private var lock: FileLock? = null

/** How many tenths of a second to wait until the program that already runs has shown itself. */
private const val CALL_ROUNDS = 30

/** The folder can be given as an argument, for tests. */
fun main(args: Array<String>) {
    System.setProperty("http.maxConnections", "${Downloads.MOST}")
    val folder = args.firstOrNull()?.let(::File) ?: File(System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home"), "红警多开")
    folder.mkdirs()
    lock = RandomAccessFile(File(folder, "lock"), "rw").channel.tryLock()
    SwingUtilities.invokeLater {
        Look.setUp()
        if (lock == null) {
            // It can be in the tray, where the player might not find it, so it's asked to show itself
            val call = Program.callIn(folder).apply { createNewFile() }
            repeat(CALL_ROUNDS) {
                Thread.sleep(100)
                if (!call.exists()) exitProcess(0)
            }
            Look.message(null, "红警多开已经打开了")
            exitProcess(0)
        }
        try {
            val program = Program(folder)
            Thread.setDefaultUncaughtExceptionHandler { thread, error -> program.note("error in ${thread.name}: ${error.stackTraceToString()}") }
            MainWindow(program).isVisible = true
        } catch (e: Throwable) {
            // Otherwise nothing at all would happen
            Look.message(null, "打不开：$e")
            exitProcess(1)
        }
    }
}
