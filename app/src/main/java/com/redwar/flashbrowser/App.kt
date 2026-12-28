package com.redwar.flashbrowser

import android.app.Application

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        ErrorReport.start(this)
        // Pages only need much memory if the game runs in one.
        if (GameSettings.usesPage(this)) PageProcess.choose(this)
    }
}
