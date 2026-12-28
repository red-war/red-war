package com.redwar.desktop

import com.redwar.desktop.Look.addBelow
import com.redwar.desktop.Look.pad
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.JDialog
import javax.swing.JPanel

/** What the player can choose for all games. It applies to those that are open at once. */
class SettingsDialog(private val window: MainWindow, private val program: Program) : JDialog(window, "设置", true) {
    private val settings = program.settings
    private val list = Look.column().pad(14, 20, 6)

    init {
        contentPane = JPanel(BorderLayout()).apply {
            add(list)
            add(JPanel(FlowLayout(FlowLayout.RIGHT)).apply {
                pad(6, 14, 12)
                add(Look.button("完成", color = Look.TEAL, isMain = true) { dispose() })
            }, BorderLayout.SOUTH)
        }
        refresh()
        setLocationRelativeTo(window)
    }

    private fun refresh() {
        list.removeAll()
        choice("声音", listOf("focused" to "只有当前窗口", "always" to "全部窗口", "never" to "静音"), settings.sound) { settings.sound = it }
        choice("图标大小", listOf(75, 100, 115, 130, 150).map { it to "$it%" }, settings.iconSize) { settings.iconSize = it }
        switch("高帧率画面", "正在看的窗口用屏幕的刷新率，其它窗口只画游戏自己的帧，省显卡", settings.isSmooth) { settings.isSmooth = it }
        switch("隐藏好友列表", "游戏画面下面的那一排好友", settings.hidesFriends) { settings.hidesFriends = it }
        switch("主窗口总在最前面", "不会被游戏窗口挡住", settings.isOnTop) {
            settings.isOnTop = it
            window.isAlwaysOnTop = it
        }
        switch("最小化到托盘", "最小化后不占任务栏。点右下角的托盘图标打开主窗口，右键选游戏窗口", settings.usesTray) {
            settings.usesTray = it
            window.tray.update()
        }
        choice("图形接口", listOf("" to "自动", "vulkan" to "Vulkan", "gl" to "OpenGL", "dx12" to "DirectX 12"), settings.graphics) { settings.graphics = it }
        list.addBelow(Look.hint("画面不正常时可以换一种。重新打开游戏窗口后生效，DirectX 12 占的内存多得多", width = 340), 2)
        list.addBelow(Look.label("版本 ${Program.VERSION}", Look.MUTED, 12f), 14)
        pack()
    }

    private fun change(action: () -> Unit) {
        action()
        program.games.values.forEach { it.applySettings() }
        refresh()
    }

    private fun <T> choice(title: String, options: List<Pair<T, String>>, current: T, set: (T) -> Unit) {
        list.addBelow(Look.label(title, isBold = true), 10)
        list.addBelow(Look.flow(options.map { (value, name) -> Look.chip(name, value == current) { change { set(value) } } }), 3)
    }

    private fun switch(title: String, about: String, isOn: Boolean, set: (Boolean) -> Unit) {
        list.addBelow(Look.checkBox(title, isOn) { change { set(it) } }, 12)
        list.addBelow(Look.hint(about, width = 340), 2, 24)
    }
}
