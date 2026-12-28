package com.redwar.desktop

import java.awt.AWTException
import java.awt.MouseInfo
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.image.BaseMultiResolutionImage
import javax.swing.JDialog
import javax.swing.JFrame
import javax.swing.event.PopupMenuEvent
import javax.swing.event.PopupMenuListener

/** Shows a window again, wherever it is. */
fun JFrame.bringBack() {
    state = JFrame.NORMAL
    isVisible = true
    toFront()
}

/** The program's icon next to the clock. If the player has chosen that, minimized windows are there and not in the taskbar. */
class Tray(private val main: MainWindow, private val program: Program) {
    private val icon = TrayIcon(BaseMultiResolutionImage(*Look.logo.toTypedArray()), "红警多开").apply {
        isImageAutoSize = true
        addMouseListener(object : MouseAdapter() {
            override fun mouseReleased(event: MouseEvent) = if (event.button == MouseEvent.BUTTON1) main.bringBack() else showMenu()
        })
    }
    private val frames = mutableListOf<JFrame>()

    /** Those that are only there. Games take care of their own windows. */
    private val hidden get() = frames.filter { !it.isVisible && it.state == JFrame.ICONIFIED }
    private var isOpen = false

    init {
        update()
    }

    /** Has to be called after the player has chosen something else. */
    fun update() {
        if (program.settings.usesTray) return open()
        close()
        hidden.forEach { it.isVisible = true }
    }

    private fun open() {
        if (isOpen || !SystemTray.isSupported()) return
        try {
            SystemTray.getSystemTray().add(icon)
            isOpen = true
        } catch (e: AWTException) {
            program.note("there's no tray: $e")
        }
    }

    fun close() {
        if (!isOpen) return
        SystemTray.getSystemTray().remove(icon)
        isOpen = false
    }

    /** Has a window go there when it's minimized. */
    fun take(frame: JFrame) {
        frames += frame
        frame.addWindowListener(object : WindowAdapter() {
            override fun windowIconified(event: WindowEvent) {
                if (isOpen) frame.isVisible = false
            }
        })
    }

    /** Java's own menu for this can't show Chinese characters. The other one needs a window that has the focus, and goes away along with that. */
    private fun showMenu() {
        val others = hidden.filter { it !== main }.map { it.title to it::bringBack }
        val games = program.games.values.map { game -> game.account.title to game::showWindow }
        val separator = "" to {}
        val menu = Look.menu(listOf("显示主窗口" to main::bringBack) + others + separator + (if (games.isEmpty()) games else games + separator) + ("退出" to ::exit))
        val owner = JDialog().apply {
            isUndecorated = true
            isAlwaysOnTop = true
            setSize(1, 1)
            location = MouseInfo.getPointerInfo().location
        }
        menu.addPopupMenuListener(object : PopupMenuListener {
            override fun popupMenuWillBecomeVisible(event: PopupMenuEvent) {}
            override fun popupMenuWillBecomeInvisible(event: PopupMenuEvent) = owner.dispose()
            override fun popupMenuCanceled(event: PopupMenuEvent) {}
        })
        owner.addWindowFocusListener(object : WindowAdapter() {
            override fun windowLostFocus(event: WindowEvent) {
                menu.isVisible = false
            }
        })
        owner.isVisible = true
        owner.toFront()
        menu.show(owner, 0, 0)
    }

    private fun exit() {
        // It asks something
        if (program.games.isNotEmpty()) main.bringBack()
        main.exit()
    }
}
