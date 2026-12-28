package com.redwar.desktop

import com.redwar.core.FlowRunner
import com.redwar.core.FlowLibrary
import com.redwar.core.Question
import java.awt.Component
import java.awt.Container
import java.awt.Window
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import javax.swing.AbstractButton
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.MenuSelectionManager
import javax.swing.SwingUtilities
import javax.swing.text.JTextComponent
import kotlin.concurrent.thread

/**
 * Starts the program and lets a script on the same computer try it out, without moving the real mouse. There's a line for each command, with
 * tabs between its parts, and the answer goes on until the connection is closed.
 */
fun main(args: Array<String>) {
    Class.forName("com.redwar.desktop.MainKt").getMethod("main", Array<String>::class.java).invoke(null, args)
    ServerSocket(9555, 5, InetAddress.getLoopbackAddress()).use { server ->
        while (true) server.accept().use { socket ->
            val command = socket.getInputStream().bufferedReader().readLine().orEmpty().split('\t')
            val answer = runCatching { answer(command[0], command.drop(1)) }.getOrElse { it.stackTraceToString() }
            socket.getOutputStream().write("$answer\n".toByteArray())
        }
    }
}

private fun <T> onScreen(action: () -> T): T {
    var result: Result<T>? = null
    SwingUtilities.invokeAndWait { result = runCatching(action) }
    return result!!.getOrThrow()
}

private val windows get() = Window.getWindows().filter { it.isShowing }.reversed()

private fun all(component: Component): List<Component> =
    listOf(component) + ((component as? Container)?.components.orEmpty().filter { it.isVisible }.flatMap(::all))

private fun textOf(component: Component) = when (component) {
    is AbstractButton -> component.text?.ifEmpty { null } ?: component.toolTipText
    is JLabel -> component.text
    is JTextComponent -> component.text
    else -> null
}?.replace(Regex("<[^>]+>"), "")

/** With a number at its end, such as `更多#2`, it's not the first one that has this text. */
private fun find(text: String): Component {
    val (name, number) = Regex("(.*?)(?:#(\\d+))?").matchEntire(text)!!.destructured
    val found = windows.flatMap(::all).filter { textOf(it) == name }
    return found.getOrNull((number.toIntOrNull() ?: 1) - 1) ?: error("there's no “$text”, only: ${windows.flatMap(::all).mapNotNull(::textOf).filter { it.length in 1..20 }}")
}

private fun click(component: Component, count: Int) {
    if (component is AbstractButton) {
        component.doClick(10)
        if (component is JMenuItem) MenuSelectionManager.defaultManager().clearSelectedPath()
        return
    }
    // Labels pass on what they don't use themselves
    var target = component
    while (target.mouseListeners.isEmpty()) target = target.parent
    for (i in 1..count) for (type in listOf(MouseEvent.MOUSE_PRESSED, MouseEvent.MOUSE_RELEASED, MouseEvent.MOUSE_CLICKED)) {
        target.dispatchEvent(MouseEvent(target, type, System.currentTimeMillis(), 0, 5, 5, i, false, MouseEvent.BUTTON1))
    }
}

private val main get() = windows.first { it is MainWindow } as MainWindow
private val program get() = MainWindow::class.java.getDeclaredField("program").apply { isAccessible = true }.get(main) as Program

private fun answer(command: String, args: List<String>): String {
    when (command) {
        "texts" -> return onScreen { windows.joinToString("\n") { window -> "== ${window.javaClass.simpleName}\n" + all(window).mapNotNull(::textOf).joinToString(" | ") } }
        "click", "dclick" -> {
            val component = onScreen { find(args[0]) }
            SwingUtilities.invokeLater { click(component, if (command == "click") 1 else 2) }
            Thread.sleep(400)
            return "clicked"
        }
        "type" -> return onScreen {
            val field = windows.flatMap(::all).filterIsInstance<JTextComponent>().filter { it.isEditable }[args.getOrNull(1)?.toInt() ?: 0]
            // Commands only have a single line
            field.text = args[0].replace('␤', '\n')
            "typed"
        }
        "shot" -> return onScreen {
            val window = windows.firstOrNull { args.size < 2 || args[1] in it.javaClass.simpleName } ?: return@onScreen "no window"
            val scale = 2
            val picture = BufferedImage(window.width * scale, window.height * scale, BufferedImage.TYPE_INT_RGB)
            picture.createGraphics().run {
                scale(scale.toDouble(), scale.toDouble())
                window.paint(this)
                dispose()
            }
            ImageIO.write(picture, "png", File(args[0]))
            "${window.javaClass.simpleName} ${window.width} x ${window.height}"
        }
        "size" -> return onScreen {
            windows.first { args[0] in it.javaClass.simpleName }.setSize(args[1].toInt(), args[2].toInt())
            "done"
        }
        "games" -> return onScreen { program.games.entries.joinToString("\n") { (account, game) ->
            "${account.title}: ${game.state} ${game.width}x${game.height}, ${game.doing}, ${game.stats?.run { "%.1f pictures/s, %.1f fps, ${memory shr 20} MB, $latency ms".format(pictures, frames) }}${if (game.isWatched) ", watched" else ""}"
        } }
        "log" -> return onScreen { program.games.values.elementAt(args[0].toInt()).log.lines.joinToString("\n") { "${it.time} ${it.text}" } }
        "find", "outline", "press", "at" -> {
            val game = onScreen { program.games.values.elementAt(args[0].toInt()) }
            val question = when (command) {
                "find" -> Question.Find(args[1], args.drop(2).joinToString(","))
                "outline" -> Question.Outline(args[1], args[2].toInt())
                "at" -> Question.At(args[1].toFloat(), args[2].toFloat())
                else -> Question.Click(args[1])
            }
            return "${game.ask(question).get(20, TimeUnit.SECONDS)}"
        }
        "report" -> return onScreen { ErrorReport.create(program) }
        // Only looks for what there is to get
        "trial" -> {
            val values = args.getOrNull(2).orEmpty().split(';').filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
            thread {
                val library = program.library
                val tasks = if (args[1] == "all") library.loadPreset(FlowLibrary.DEFAULT).tasks(program::compile)
                    else listOf(FlowRunner.Task(program.compile(args[1]), values))
                SwingUtilities.invokeLater { program.games.values.elementAt(args[0].toInt()).run(tasks, isTrial = true, args[1]) }
            }
            return "started"
        }
        else -> return "unknown command"
    }
}
