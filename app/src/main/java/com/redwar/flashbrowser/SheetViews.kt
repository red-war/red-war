package com.redwar.flashbrowser

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.children
import kotlin.math.roundToInt

/** What the sheets in front of the game are made of, see [SideSheet]. The colors are resources, and sizes are in dp. */
class SheetViews(private val context: Context) {
    private val density = context.resources.displayMetrics.density

    /** Phones in this orientation only have room for a few things below each other. */
    val isLow = context.resources.displayMetrics.heightPixels < dp(420)

    /** How high a row in a list is, in pixels. */
    val rowHeight = dp(if (isLow) 36 else 42)

    fun dp(size: Int) = (size * density).roundToInt()
    fun color(id: Int) = context.getColor(id)

    fun shape(fill: Int, radius: Int = 8, line: Int = 0) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
        if (line != 0) setStroke(dp(1), line)
    }

    /** A background that reacts to being touched. */
    fun ripple(fill: Int = 0, radius: Int = 8, line: Int = 0) =
        RippleDrawable(ColorStateList.valueOf(0x35FFFFFF), shape(fill, radius, line), shape(-1, radius))

    /** The same color, but so that what's behind it can be seen. */
    fun faint(tint: Int, alpha: Int = 0x2A) = color(tint) and 0xFFFFFF or (alpha shl 24)

    fun icon(id: Int, tint: Int, size: Int) = context.getDrawable(id)!!.mutate().apply {
        setTint(color(tint))
        setBounds(0, 0, dp(size), dp(size))
    }

    fun text(caption: CharSequence?, size: Int = 13, tint: Int = R.color.drawer_text, isBold: Boolean = false, isCode: Boolean = false) =
        TextView(context).apply {
            text = caption
            textSize = size.toFloat()
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(color(tint))
            if (isCode) typeface = Typeface.MONOSPACE
            if (isBold) setTypeface(typeface, Typeface.BOLD)
        }

    fun row(vararg views: View) = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        views.forEach(::addView)
    }

    fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    /** The main button of a page is filled. */
    fun button(caption: CharSequence, icon: Int = 0, tint: Int = R.color.drawer_text, isMain: Boolean = false, onClick: () -> Unit): View {
        val label = text(caption, 13, if (isMain) R.color.drawer_surface else tint, isBold = true)
        if (icon != 0) {
            label.setCompoundDrawables(icon(icon, if (isMain) R.color.drawer_surface else tint, 16), null, null, null)
            label.compoundDrawablePadding = dp(5)
        }
        label.setSingleLine()
        return LinearLayout(context).apply {
            gravity = Gravity.CENTER
            background = ripple(color(if (isMain) tint else R.color.drawer_raised), 9)
            minimumHeight = dp(38)
            setPadding(dp(10), 0, dp(10), 0)
            addView(label)
            setOnClickListener { onClick() }
        }
    }

    /** A small button for something about what's above it. */
    fun link(caption: CharSequence, icon: Int = 0, tint: Int = R.color.drawer_blue, onClick: () -> Unit) = text(caption, 12, tint).apply {
        if (icon != 0) {
            setCompoundDrawables(icon(icon, tint, 14), null, null, null)
            compoundDrawablePadding = dp(4)
        }
        background = ripple()
        setSingleLine()
        minHeight = dp(32)
        setPadding(dp(8), 0, dp(8), 0)
        setOnClickListener { onClick() }
    }

    /** Only shows something, and leaves it to the row around it to react. */
    fun symbol(icon: Int, tint: Int, size: Int) = ImageView(context).apply {
        setImageDrawable(icon(icon, tint, size))
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
    }

    fun iconButton(icon: Int, about: String, tint: Int = R.color.drawer_muted, size: Int = 18, onClick: () -> Unit) = ImageView(context).apply {
        setImageDrawable(icon(icon, tint, size))
        scaleType = ImageView.ScaleType.CENTER
        background = ripple(radius = 20)
        contentDescription = about
        layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
        setOnClickListener { onClick() }
    }

    /** One of several to choose from. */
    fun chip(caption: CharSequence, isChosen: Boolean, tint: Int = R.color.drawer_gold, onClick: () -> Unit) =
        text(caption, 12, if (isChosen) R.color.drawer_surface else R.color.drawer_muted, isBold = isChosen).apply {
            background = ripple(color(if (isChosen) tint else R.color.drawer_field), 15, if (isChosen) 0 else color(R.color.drawer_line))
            gravity = Gravity.CENTER
            setSingleLine()
            minHeight = dp(28)
            setPadding(dp(11), 0, dp(11), 0)
            isSelected = isChosen
            setOnClickListener { onClick() }
        }

    /** Something to add or to begin with. The color tells what kind of thing it is. */
    fun pill(caption: CharSequence, tint: Int, onClick: (View) -> Unit) = text(caption, 12, tint, isBold = true).apply {
        background = ripple(faint(tint), 8)
        gravity = Gravity.CENTER
        setSingleLine()
        minHeight = dp(32)
        setPadding(dp(11), 0, dp(11), 0)
        setOnClickListener(onClick)
    }

    /** Chips next to each other. They go on below if there isn't enough room, since nobody would look for more of them at the side. */
    fun chips(views: List<View>): View = Lines(dp(6)).apply { views.forEach(::addView) }

    private inner class Lines(private val gap: Int) : ViewGroup(context) {
        override fun onMeasure(widthSpec: Int, heightSpec: Int) {
            val width = MeasureSpec.getSize(widthSpec)
            measureChildren(MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            setMeasuredDimension(width, place(width) { _, _, _ -> })
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            place(right - left) { child, x, y -> child.layout(x, y, x + child.measuredWidth, y + child.measuredHeight) }
        }

        /** Returns how much height that takes. */
        private fun place(width: Int, action: (View, Int, Int) -> Unit): Int {
            var x = 0
            var y = 0
            var height = 0
            for (child in children) {
                if (x > 0 && x + child.measuredWidth > width) {
                    x = 0
                    y += height + gap
                    height = 0
                }
                action(child, x, y)
                x += child.measuredWidth + gap
                height = maxOf(height, child.measuredHeight)
            }
            return y + height
        }
    }

    /** A short word in front of something, to tell what kind of thing it is. */
    fun tag(caption: CharSequence, tint: Int) = text(caption, 11, tint, isBold = true).apply {
        background = shape(faint(tint), 5)
        setPadding(dp(6), dp(2), dp(6), dp(2))
        setSingleLine()
    }

    /** Only shows whether something is on. It's the row that reacts to being touched. */
    fun check(isOn: Boolean) = CheckBox(context).apply {
        isChecked = isOn
        isClickable = false
        isFocusable = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        buttonTintList = ColorStateList.valueOf(color(if (isOn) R.color.drawer_teal else R.color.drawer_muted))
        minWidth = 0
        minimumWidth = dp(30)
    }

    fun caption(text: CharSequence) = text(text, 12, R.color.drawer_muted, isBold = true).apply { setPadding(dp(2), dp(12), 0, dp(5)) }

    /** Explains something. */
    fun hint(text: CharSequence) = text(text, 11, R.color.drawer_muted).apply { setPadding(dp(2), dp(2), dp(2), dp(4)) }

    /** What has been written into it. */
    fun box(value: CharSequence, isCode: Boolean, onClick: () -> Unit) = text(value, if (isCode) 12 else 13, isCode = isCode).apply {
        background = ripple(color(R.color.drawer_field), 7, color(R.color.drawer_line))
        minHeight = dp(36)
        setPadding(dp(10), dp(7), dp(10), dp(7))
        setOnClickListener { onClick() }
    }

    fun line() = View(context).apply {
        setBackgroundColor(color(R.color.drawer_line))
        layoutParams = LinearLayout.LayoutParams(-1, dp(1))
    }

    companion object {
        /** Takes the room that's left in a row. */
        fun LinearLayout.addWide(view: View, margin: Int = 0) =
            addView(view, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(margin, 0, margin, 0) })

        /** Has everything that comes after it at the end of the row. */
        fun LinearLayout.addSpace() = addView(View(context), LinearLayout.LayoutParams(0, 0, 1f))

        fun ViewGroup.addBelow(view: View, gap: Int = 0, indent: Int = 0) = addView(view, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = gap
            marginStart = indent
        })

        fun TextView.shortenTo(lines: Int) = apply {
            maxLines = lines
            ellipsize = TextUtils.TruncateAt.END
        }
    }
}
