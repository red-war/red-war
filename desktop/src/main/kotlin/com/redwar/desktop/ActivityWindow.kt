package com.redwar.desktop

import com.redwar.core.ActivityPreview
import com.redwar.desktop.Look.pad
import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.JFrame
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.SwingUtilities
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer
import kotlin.concurrent.thread

/** A public calendar. It doesn't need an open game. */
class ActivityWindow(owner: MainWindow) : JFrame("红警多开 · 活动预告") {
    private val status = Look.label("", Look.TEAL, isBold = true)
    private val refresh = Look.button("刷新", "refresh", onClick = ::load)
    private val model = CalendarModel()
    private var request: ActivityPreview? = null

    init {
        iconImages = Look.logo
        defaultCloseOperation = DISPOSE_ON_CLOSE
        owner.tray.take(this)
        val table = JTable(model).apply {
            rowHeight = 32
            tableHeader.reorderingAllowed = false
            columnModel.getColumn(0).preferredWidth = 260
            for (column in 1..2) columnModel.getColumn(column).minWidth = 150
            setDefaultRenderer(Any::class.java, DefaultTableCellRenderer().apply {
                // Activity names from the server are plain text, not Swing HTML.
                putClientProperty("html.disable", true)
            })
        }
        contentPane = JPanel(BorderLayout(0, 12)).apply {
            pad(14, 18)
            add(JPanel(BorderLayout(12, 0)).apply {
                add(status)
                add(refresh, BorderLayout.EAST)
            }, BorderLayout.NORTH)
            add(Look.scroll(table))
            add(Look.label("仅列出尚未开始的活动。后续可能新增或调整，请以游戏内公告为准。", Look.MUTED, 12f), BorderLayout.SOUTH)
        }
        minimumSize = Dimension(560, 340)
        size = Dimension(680, 480)
        setLocationRelativeTo(owner)
    }

    fun open() {
        val first = !isDisplayable
        bringBack()
        if (first) load()
    }

    private fun load() {
        if (request != null) return
        val lookup = ActivityPreview()
        request = lookup
        refresh.isEnabled = false
        status.text = "正在查询活动预告…"
        status.foreground = Look.MUTED
        model.events = emptyList()
        thread(name = "activity-preview", isDaemon = true) {
            val result = runCatching {
                lookup.load { text -> SwingUtilities.invokeLater { if (request === lookup) status.text = text } }
            }
            SwingUtilities.invokeLater {
                if (request !== lookup) return@invokeLater
                request = null
                refresh.isEnabled = true
                result.onSuccess { calendar ->
                    model.events = calendar.events
                    val count = model.rowCount
                    status.text = "版本 ${calendar.version}   ·   " + if (count == 0) "暂无即将开始的活动" else "$count 项活动"
                    status.foreground = Look.TEAL
                    refresh.text = if (count == 0) "重试" else "刷新"
                }.onFailure {
                    status.text = "查询失败：${it.message ?: "请稍后重试"}"
                    status.foreground = Look.DANGER
                    refresh.text = "重试"
                }
            }
        }
    }

    override fun dispose() {
        request?.cancel()
        request = null
        model.events = emptyList()
        super.dispose()
    }

    private class CalendarModel : AbstractTableModel() {
        private val headers = listOf("活动名称", "开始时间", "结束时间")
        var events = emptyList<ActivityPreview.Event>()
            set(value) {
                field = value
                fireTableDataChanged()
            }

        override fun getRowCount() = events.size
        override fun getColumnCount() = headers.size
        override fun getColumnName(column: Int) = headers[column]
        override fun getValueAt(row: Int, column: Int) = with(events[row]) {
            when (column) {
                0 -> name
                1 -> start
                else -> end
            }
        }
    }
}
