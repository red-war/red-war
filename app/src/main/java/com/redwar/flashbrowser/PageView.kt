package com.redwar.flashbrowser

import android.content.Context
import android.util.AttributeSet
import android.view.PointerIcon
import android.webkit.WebView

/** A WebView whose page can go on while the app is in the background. */
class PageView(context: Context, attrs: AttributeSet? = null) : WebView(context, attrs) {
    /**
     * Whether the page still counts as visible when its window isn't. Otherwise, the browser would freeze it after five
     * minutes. Has to be set before the window disappears, which can be ahead of [android.app.Activity.onStop].
     */
    var staysActive = false

    /** The page wants the mouse pointer to look different, for example like a hand over something to click on. */
    var onPointerIconChange: () -> Unit = {}

    override fun onWindowVisibilityChanged(visibility: Int) {
        if (visibility == VISIBLE || !staysActive) super.onWindowVisibilityChanged(visibility)
    }

    override fun setPointerIcon(pointerIcon: PointerIcon?) {
        super.setPointerIcon(pointerIcon)
        onPointerIconChange()
    }
}
