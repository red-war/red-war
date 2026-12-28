package com.redwar.desktop

import com.formdev.flatlaf.FlatClientProperties
import com.formdev.flatlaf.FlatDarkLaf
import com.formdev.flatlaf.FlatLaf
import com.formdev.flatlaf.extras.FlatSVGIcon
import com.formdev.flatlaf.util.SystemFileChooser
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.File
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.JTextField
import javax.swing.JToggleButton
import javax.swing.ScrollPaneConstants
import javax.swing.SwingUtilities
import javax.swing.UIManager
import javax.swing.filechooser.FileSystemView

/** What the windows of the program look like, and what they are made of. The colors are those of the panels in the Android app. */
object Look {
    val SURFACE = Color(0x131C29)
    val RAISED = Color(0x202E40)
    val LINE = Color(0x2D3E51)
    val FIELD = Color(0x0C1420)
    val TEXT = Color(0xF0F5FC)
    val MUTED = Color(0xA6B8CF)
    val GOLD = Color(0xFFCB73)
    val TEAL = Color(0x60E4C0)
    val BLUE = Color(0x80BCFF)
    val VIOLET = Color(0xBEADFF)
    val DANGER = Color(0xFF9494)

    private fun hex(color: Color) = "#%06X".format(color.rgb and 0xFFFFFF)

    /** Has to be called before there are any windows. */
    fun setUp() {
        FlatLaf.setGlobalExtraDefaults(mapOf(
            "@background" to hex(SURFACE), "@foreground" to hex(TEXT), "@accentColor" to hex(TEAL), "@componentBackground" to hex(FIELD),
            "@buttonBackground" to hex(RAISED), "@menuBackground" to hex(RAISED), "@disabledForeground" to "#5F7188",
        ))
        FlatDarkLaf.setup()
        val font = Font("Microsoft YaHei UI", Font.PLAIN, 13)
        mapOf(
            "defaultFont" to font, "Component.borderColor" to LINE, "Component.arc" to 8, "Button.arc" to 9, "TextComponent.arc" to 7, "CheckBox.arc" to 4,
            "Separator.foreground" to LINE, "ScrollBar.width" to 11, "ScrollBar.thumbArc" to 999, "ScrollBar.track" to SURFACE, "SplitPaneDivider.style" to "plain",
            "ToolTip.background" to RAISED, "ToolTip.foreground" to TEXT, "PopupMenu.borderInsets" to java.awt.Insets(5, 1, 5, 1),
            "TitlePane.background" to FIELD, "TitlePane.unifiedBackground" to false, "Button.default.background" to TEAL, "Button.default.foreground" to SURFACE,
            "Button.default.focusColor" to TEAL, "ToggleButton.selectedBackground" to GOLD, "ToggleButton.selectedForeground" to SURFACE,
        ).forEach { (key, value) -> UIManager.put(key, value) }
    }

    /** The files are in the resources of the program. They are white by themselves. */
    fun icon(name: String, color: Color? = TEXT, size: Int = 16): Icon {
        val icon = FlatSVGIcon("icons/$name.svg", size, size)
        if (color != null) icon.colorFilter = FlatSVGIcon.ColorFilter { color }
        return icon
    }

    /** In several sizes, for the title of windows and for the taskbar. */
    val logo by lazy { listOf(16, 32, 64, 256).map { size -> javax.swing.ImageIcon(javaClass.getResource("/icons/logo$size.png")).image } }

    fun label(text: String, color: Color = TEXT, size: Float = 13f, isBold: Boolean = false) = JLabel(text).apply {
        foreground = color
        font = font.deriveFont(if (isBold) Font.BOLD else Font.PLAIN, size)
    }

    fun button(text: String, icon: String? = null, color: Color = TEXT, isMain: Boolean = false, onClick: () -> Unit) = JButton(text).apply {
        val tint = if (isMain) SURFACE else color
        if (icon != null) this.icon = icon(icon, tint, 15)
        foreground = tint
        if (isMain) background = color
        isFocusable = false
        margin = java.awt.Insets(5, 11, 5, 11)
        addActionListener { onClick() }
    }

    /** Only shows a picture. What it does is in its tooltip. */
    fun iconButton(icon: String, about: String, color: Color = MUTED, onClick: (JButton) -> Unit) = JButton(icon(icon, color, 16)).apply {
        putClientProperty(FlatClientProperties.BUTTON_TYPE, FlatClientProperties.BUTTON_TYPE_TOOLBAR_BUTTON)
        toolTipText = about
        isFocusable = false
        addActionListener { onClick(this) }
    }

    /** A few words to click on. */
    fun link(text: String, color: Color = BLUE, icon: String? = null, onClick: () -> Unit) = label(text, color, 12f).apply {
        if (icon != null) this.icon = icon(icon, color, 13)
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        onClick { onClick() }
    }

    /** One of several to choose from. */
    fun chip(text: String, isChosen: Boolean, onClick: () -> Unit) = JToggleButton(text, isChosen).apply {
        putClientProperty(FlatClientProperties.STYLE, "arc: 999; margin: 2,10,2,10")
        font = font.deriveFont(12f)
        isFocusable = false
        addActionListener { onClick() }
    }

    fun checkBox(text: String, isOn: Boolean, onChange: (Boolean) -> Unit) = JCheckBox(text, isOn).apply {
        isFocusable = false
        addActionListener { onChange(isSelected) }
    }

    fun field(text: String = "", hint: String = "", columns: Int = 16) = JTextField(text, columns).apply {
        putClientProperty(FlatClientProperties.PLACEHOLDER_TEXT, hint)
    }

    fun row(vararg parts: Component, gap: Int = 8) = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.X_AXIS)
        isOpaque = false
        alignmentX = Component.LEFT_ALIGNMENT
        parts.forEachIndexed { i, part ->
            if (i > 0) add(Box.createHorizontalStrut(gap))
            add(part)
        }
    }

    /** Things next to each other that go on below if there isn't enough room. */
    fun flow(parts: List<Component>): JPanel = object : JPanel(FlowLayout(FlowLayout.LEFT, 6, 4)) {
        /** The usual layout doesn't know how many lines that takes. */
        override fun getPreferredSize(): Dimension {
            val room = (parent?.width ?: 0).takeIf { it > 0 } ?: 400
            var (x, y, height) = listOf(6, 4, 0)
            for (part in components) {
                val size = part.preferredSize
                if (x > 6 && x + size.width + 6 > room - this.x) {
                    x = 6
                    y += height + 4
                    height = 0
                }
                x += size.width + 6
                height = maxOf(height, size.height)
            }
            return Dimension(room - this.x, y + height + 4)
        }

        override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)

        /** It can need another number of lines now. */
        override fun setBounds(x: Int, y: Int, width: Int, height: Int) {
            val hasChanged = width != this.width
            super.setBounds(x, y, width, height)
            if (hasChanged) SwingUtilities.invokeLater(::revalidate)
        }
    }.apply {
        isOpaque = false
        alignmentX = Component.LEFT_ALIGNMENT
        parts.forEach(::add)
    }

    /** Things below each other, as wide as the column. */
    fun column(): JPanel = object : JPanel(), javax.swing.Scrollable {
        override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
        override fun getScrollableUnitIncrement(area: java.awt.Rectangle, orientation: Int, direction: Int) = 24
        override fun getScrollableBlockIncrement(area: java.awt.Rectangle, orientation: Int, direction: Int) = area.height
        override fun getScrollableTracksViewportWidth() = true
        override fun getScrollableTracksViewportHeight() = false
    }.apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        isOpaque = false
        alignmentX = Component.LEFT_ALIGNMENT
    }

    fun Container.addBelow(part: JComponent, gap: Int = 0, indent: Int = 0) {
        val box = JPanel(BorderLayout()).apply {
            isOpaque = false
            border = BorderFactory.createEmptyBorder(gap, indent, 0, 0)
            alignmentX = Component.LEFT_ALIGNMENT
            add(part)
        }
        box.maximumSize = Dimension(Int.MAX_VALUE, Int.MAX_VALUE)
        add(box)
    }

    fun scroll(content: Component) = JScrollPane(content, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED, ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER).apply {
        border = null
        viewport.isOpaque = false
        isOpaque = false
        verticalScrollBar.unitIncrement = 24
    }

    /** Explains something, in as many lines as that takes. */
    fun hint(text: String, color: Color = MUTED, width: Int = 420) = label("<html><div style='width:${width}px'>${escape(text)}</div></html>", color, 12f)
    fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace("\n", "<br>")

    fun <T : JComponent> T.pad(top: Int, left: Int, bottom: Int = top, right: Int = left) = apply { border = BorderFactory.createEmptyBorder(top, left, bottom, right) }

    fun JComponent.onClick(count: Int = 1, action: (MouseEvent) -> Unit) = addMouseListener(object : MouseAdapter() {
        override fun mousePressed(event: MouseEvent) {
            if (event.button == MouseEvent.BUTTON1 && event.clickCount == count) action(event)
        }
    })

    /** Shows a menu below a button or at the mouse. */
    fun menu(items: List<Pair<String, () -> Unit>>) = JPopupMenu().apply {
        for ((text, action) in items) if (text.isEmpty()) addSeparator() else add(JMenuItem(text).apply { addActionListener { action() } })
    }

    fun showMenu(owner: Component, items: List<Pair<String, () -> Unit>>) = menu(items).show(owner, 0, owner.height)

    /** Texts of dialogs are only as wide as they need to be, up to a point. */
    private fun content(text: String): JLabel {
        val label = label("")
        val widest = text.lines().maxOf(label.getFontMetrics(label.font)::stringWidth)
        // One pixel of the text there is one and a third on the screen
        val width = if (widest > MOST_WIDTH) "width:${MOST_WIDTH * 3 / 4}px" else ""
        label.text = "<html><div style='line-height:140%;$width'>${escape(text)}</div></html>"
        return label
    }

    private const val MOST_WIDTH = 520

    fun message(owner: Component?, text: String) =
        JOptionPane.showMessageDialog(owner, content(text), "红警多开", JOptionPane.PLAIN_MESSAGE)

    fun confirm(owner: Component?, title: String, text: String, action: String): Boolean {
        val options = arrayOf(action, "取消")
        return JOptionPane.showOptionDialog(owner, content(text), title, JOptionPane.DEFAULT_OPTION, JOptionPane.PLAIN_MESSAGE, null, options, options[0]) == 0
    }

    /** Asks where to save something, starting on the desktop. Returns nothing if the player doesn't want to. */
    fun chooseTarget(owner: Component, name: String): File? {
        val chooser = SystemFileChooser().apply { selectedFile = File(FileSystemView.getFileSystemView().homeDirectory, name) }
        return if (chooser.showSaveDialog(owner) == SystemFileChooser.APPROVE_OPTION) chooser.selectedFile else null
    }

    /** Asks for a text until it can be used. The lambda throws an exception if it can't. */
    fun prompt(owner: Component?, title: String, text: String = "", hint: String = "", onEnter: (String) -> Unit) {
        val field = field(text, columns = 24)
        val problem = label(" ", DANGER, 12f)
        val content = column().apply {
            if (hint.isNotEmpty()) addBelow(hint(hint, width = 300))
            addBelow(field, 8)
            addBelow(problem, 4)
        }
        while (true) {
            SwingUtilities.invokeLater {
                field.requestFocusInWindow()
                field.selectAll()
            }
            val options = arrayOf("确定", "取消")
            val choice = JOptionPane.showOptionDialog(owner, content, title, JOptionPane.DEFAULT_OPTION, JOptionPane.PLAIN_MESSAGE, null, options, options[0])
            if (choice != 0) return
            try {
                return onEnter(field.text.trim())
            } catch (e: IllegalArgumentException) {
                problem.text = e.message
            }
        }
    }
}

/** A dot in the color of a state. */
class Dot(var color: Color, private val size: Int = 9) : Icon {
    override fun getIconWidth() = size
    override fun getIconHeight() = size
    override fun paintIcon(component: Component?, graphics: Graphics, x: Int, y: Int) {
        (graphics.create() as Graphics2D).run {
            setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            color = this@Dot.color
            fillOval(x, y, size, size)
            dispose()
        }
    }
}

/** A row that reacts to the mouse, with round corners. */
open class RowPanel(private val fill: Color? = null) : JPanel(BorderLayout(8, 0)) {
    private var isHovered = false
    var isChosen = false
        set(value) {
            field = value
            repaint()
        }

    init {
        isOpaque = false
        alignmentX = Component.LEFT_ALIGNMENT
        addMouseListener(object : MouseAdapter() {
            override fun mouseEntered(event: MouseEvent) = hover(true)
            override fun mouseExited(event: MouseEvent) = hover(contains(event.point))
        })
    }

    private fun hover(isHovered: Boolean) {
        this.isHovered = isHovered
        repaint()
    }

    override fun paintComponent(graphics: Graphics) {
        val color = if (isChosen) Look.RAISED else if (isHovered) Color(0x1A2636) else fill ?: return
        (graphics.create() as Graphics2D).run {
            setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            this.color = color
            fillRoundRect(0, 0, width, height, 14, 14)
            if (isChosen) {
                this.color = Look.TEAL
                fillRoundRect(0, 6, 3, this@RowPanel.height - 12, 3, 3)
            }
            dispose()
        }
    }
}
