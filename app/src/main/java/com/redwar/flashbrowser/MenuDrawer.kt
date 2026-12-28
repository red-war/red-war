package com.redwar.flashbrowser

import android.content.Context
import android.content.res.ColorStateList
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.widget.ActionMenuView
import android.widget.LinearLayout
import android.widget.Switch
import com.redwar.flashbrowser.SheetViews.Companion.shortenTo
import com.redwar.flashbrowser.databinding.MenuDrawerBinding

/** The app's menu, with shortcuts to what is needed most and everything else in sections. */
class MenuDrawer(context: Context, attrs: AttributeSet) : SideSheet(context, attrs) {
    private val binding = MenuDrawerBinding.inflate(LayoutInflater.from(context), this)
    override val scrim get() = binding.scrim
    override val sheet get() = binding.sheet
    override val maxWidth = 344

    /** Android's own model for menus has the labels, groups, checks and the submenu. It's never shown itself. */
    private val menu by lazy { ActionMenuView(context).menu.apply { MenuInflater(context).inflate(R.menu.main, this) } }
    lateinit var prepare: (Menu) -> Unit
    lateinit var select: (MenuItem) -> Unit

    private var section = 0

    private class Section(val title: Int, vararg val items: Int)
    private val sections = listOf(
        Section(R.string.menu_display, R.id.virtual_mouse, R.id.icon_size, R.id.smooth, R.id.fit_to_screen, R.id.hide_friends),
        Section(R.string.menu_tools, R.id.clicker, R.id.activity_preview, R.id.stay_online, R.id.show_performance,
            R.id.debug_mode, R.id.record_details, R.id.compatible, R.id.export_report),
        Section(R.string.menu_other, R.id.accounts, R.id.show_toolbar, R.id.flash, R.id.desktop_site, R.id.exit),
    )
    private val shortcuts = listOf(
        R.id.close_window to R.color.drawer_muted, R.id.enter_game to R.color.drawer_gold,
        R.id.automation to R.color.drawer_teal, R.id.reload to R.color.drawer_blue, R.id.choose_server to R.color.drawer_gold,
    )

    init {
        binding.dismiss.setOnClickListener { close() }
    }

    /** With [isBack], it takes the place of the panel that one of the shortcuts leads to. */
    fun open(fromLeft: Boolean, mode: Int, isBack: Boolean = false) {
        if (isOpen) return
        binding.mode.setText(mode)
        prepare(menu)
        showShortcuts()
        showSection(0)
        slideIn(fromLeft, isBack)
        if (isBack) turn(isForward = false)
        binding.dismiss.requestFocus()
    }

    private fun iconOf(item: MenuItem, tint: Int, size: Int) = item.icon?.mutate()?.apply {
        setTint(views.color(tint))
        setBounds(0, 0, views.dp(size), views.dp(size))
    }

    private fun showShortcuts() = with(binding.shortcuts) {
        removeAllViews()
        for ((id, tint) in shortcuts) {
            val item = menu.findItem(id)
            if (!item.isVisible) continue
            val tile = views.text(item.title, 12, isBold = true).apply {
                background = views.ripple(views.color(R.color.drawer_raised))
                gravity = Gravity.CENTER
                setSingleLine()
                setAutoSizeTextTypeUniformWithConfiguration(9, 12, 1, TypedValue.COMPLEX_UNIT_SP)
                setCompoundDrawables(null, iconOf(item, tint, 23), null, null)
                compoundDrawablePadding = views.dp(5)
                setPadding(0, views.dp(9), 0, views.dp(7))
                isEnabled = item.isEnabled
                alpha = if (item.isEnabled) 1f else 0.42f
                setOnClickListener { use(item) }
            }
            addView(tile, LinearLayout.LayoutParams(0, -1, 1f).apply { setMargins(views.dp(3), 0, views.dp(3), 0) })
        }
    }

    private fun showSection(index: Int) {
        section = index
        binding.tabs.removeAllViews()
        sections.forEachIndexed { i, section ->
            val isSelected = i == index
            val tint = if (isSelected) R.color.drawer_gold else R.color.drawer_muted
            val tab = views.text(resources.getString(section.title), 13, tint, isSelected).apply {
                gravity = Gravity.CENTER
                this.isSelected = isSelected
                background = views.ripple()
                if (isSelected) {
                    val line = views.shape(views.color(tint), 2).apply { setBounds(0, 0, views.dp(28), views.dp(3)) }
                    setCompoundDrawables(null, null, null, line)
                    compoundDrawablePadding = views.dp(6)
                    setPadding(0, views.dp(9), 0, 0)
                }
                setOnClickListener { showSection(i) }
            }
            binding.tabs.addView(tab, LinearLayout.LayoutParams(0, -1, 1f))
        }
        showRows()
        binding.scroll.scrollTo(0, 0)
    }

    private fun showRows() = with(binding.settings) {
        removeAllViews()
        for (id in sections[section].items) {
            val item = menu.findItem(id)
            if (!item.isVisible) continue
            val tint = if (id == R.id.exit) R.color.drawer_danger else R.color.drawer_text
            val iconTint = if (tint == R.color.drawer_text) R.color.drawer_muted else tint
            if (id == R.id.exit) addView(views.line())
            val title = views.text(item.title, 14, tint).apply {
                compoundDrawablePadding = views.dp(10)
                setPadding(0, views.dp(7), 0, views.dp(7))
            }
            val row = views.row().apply {
                minimumHeight = views.rowHeight + views.dp(4)
                background = views.ripple()
                setPadding(views.dp(4), 0, views.dp(4), 0)
                isEnabled = item.isEnabled
                alpha = if (isEnabled) 1f else 0.42f
                addView(title, LinearLayout.LayoutParams(0, -2, 1f))
            }
            if (id == R.id.accounts) {
                // Which one it is at the moment
                row.addView(views.text(item.titleCondensed, 12, R.color.drawer_gold).shortenTo(1).apply { maxWidth = views.dp(190) })
                row.addView(views.symbol(R.drawable.drawer_next, iconTint, 16))
            }
            if (item.hasSubMenu()) {
                row.addView(sizes(item.subMenu!!))
            } else {
                if (item.isCheckable) {
                    row.addView(toggle(item.isChecked))
                    row.contentDescription = "${item.title}，${if (item.isChecked) "已开启" else "已关闭"}"
                }
                row.setOnClickListener { use(item) }
            }
            val hasArrow = !item.isCheckable && !item.hasSubMenu() && id != R.id.accounts
            val arrow = if (hasArrow) views.icon(R.drawable.drawer_next, iconTint, 16) else null
            title.setCompoundDrawables(iconOf(item, iconTint, 19), null, arrow, null)
            addView(row, -1, -2)
        }
    }

    private fun toggle(isOn: Boolean) = Switch(context).apply {
        isChecked = isOn
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        thumbTintList = ColorStateList.valueOf(views.color(if (isOn) R.color.drawer_teal else R.color.drawer_muted))
        trackTintList = ColorStateList.valueOf(if (isOn) 0xFF26685F.toInt() else 0xFF3B4A61.toInt())
    }

    private fun sizes(options: Menu) = LinearLayout(context).apply {
        background = views.shape(views.color(R.color.drawer_field))
        setPadding(views.dp(3), views.dp(3), views.dp(3), views.dp(3))
        for (index in 0 until options.size()) {
            val item = options.getItem(index)
            val value = views.text(item.title, 11, if (item.isChecked) R.color.drawer_surface else R.color.drawer_muted, isBold = true).apply {
                gravity = Gravity.CENTER
                isSelected = item.isChecked
                background = views.ripple(if (item.isChecked) views.color(R.color.drawer_gold) else 0)
                setSingleLine()
                setAutoSizeTextTypeUniformWithConfiguration(9, 11, 1, TypedValue.COMPLEX_UNIT_SP)
                setOnClickListener { use(item) }
            }
            addView(value, views.dp(45), views.dp(29))
        }
    }

    private fun use(item: MenuItem) {
        if (!item.isEnabled) return
        val stays = item.isCheckable && item.itemId !in listOf(R.id.compatible, R.id.show_toolbar, R.id.flash, R.id.desktop_site)
        if (!stays) close(animate = false)
        select(item)
        if (stays) {
            prepare(menu)
            showRows()
        }
    }
}
