package com.redwar.flashbrowser

import android.content.Context

/** Settings that are needed before there is an activity. */
object GameSettings {
    /** The name that [android.app.Activity.getPreferences] has for those of [MainActivity]. */
    private const val PREFERENCES = "MainActivity"
    const val COMPATIBLE = "compatible"

    /** Whether the game runs within its page. That's slow, so it's only for phones that have a problem with [NativeGame]. */
    fun usesPage(context: Context) = !GamePlayer.isSupported ||
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getBoolean(COMPATIBLE, false)
}
