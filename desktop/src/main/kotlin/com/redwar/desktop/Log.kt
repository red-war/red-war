package com.redwar.desktop

import java.awt.BorderLayout
import java.awt.Color
import java.awt.Font
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import javax.swing.JPanel
import javax.swing.JTextPane
import javax.swing.SwingUtilities
import javax.swing.text.SimpleAttributeSet
import javax.swing.text.StyleConstants

/** What has happened, line by line. */
class Log {
    class Line(val time: String, val text: String, val color: Color, val isHeading: Boolean)

    val lines = ArrayDeque<Line>()

    /** Shows it at the moment, if anything does. */
    var view: LogView? = null

    fun add(text: String, color: Color = Look.TEXT, isHeading: Boolean = false) {
        val line = Line(LocalTime.now().format(TIME), text, color, isHeading)
        lines += line
        if (lines.size > MOST) lines.removeFirst()
        view?.append(line)
    }

    fun clear() {
        lines.clear()
        view?.show(this)
    }

    companion object {
        private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")
        const val MOST = 3_000
    }
}

/** Shows a [Log], and follows it as long as the end is in view. */
class LogView : JPanel(BorderLayout()) {
    private val pane = JTextPane().apply {
        isEditable = false
        background = Look.FIELD
        border = javax.swing.BorderFactory.createEmptyBorder(8, 12, 8, 12)
    }
    private val scroll = Look.scroll(pane)
    private var log: Log? = null

    init {
        isOpaque = false
        add(scroll)
    }

    fun show(log: Log?) {
        if (this.log?.view === this) this.log?.view = null
        this.log = log
        log?.view = this
        pane.text = ""
        log?.lines?.forEach(::write)
        scrollDown()
    }

    fun append(line: Log.Line) {
        val bar = scroll.verticalScrollBar
        val isAtEnd = bar.value + bar.visibleAmount >= bar.maximum - 40
        write(line)
        // The log doesn't have the oldest ones any more, either
        val lines = pane.document.defaultRootElement
        if (lines.elementCount > Log.MOST + 1) pane.document.remove(0, lines.getElement(0).endOffset)
        if (isAtEnd) scrollDown()
    }

    private fun write(line: Log.Line) = pane.styledDocument.run {
        fun style(color: Color, isBold: Boolean = false) = SimpleAttributeSet().also {
            StyleConstants.setForeground(it, color)
            StyleConstants.setBold(it, isBold)
        }
        insertString(length, "${line.time}  ", style(TIME_COLOR))
        insertString(length, "${line.text}\n", style(line.color, line.isHeading))
    }

    private fun scrollDown() = SwingUtilities.invokeLater { scroll.verticalScrollBar.run { value = maximum } }

    override fun setFont(font: Font?) {
        super.setFont(font)
        @Suppress("UNNECESSARY_SAFE_CALL") // This is called before the pane is there
        pane?.font = font
    }

    private companion object {
        val TIME_COLOR = Color(0x5F7188)
    }
}
