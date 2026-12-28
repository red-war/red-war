package com.redwar.core

/** What there is to know about the page of the game and about how to show the game, whatever the platform. */
object GamePage {
    /** Has to run in the page before anything of its own. It tells the program about the game that the page contains, see `game.js`. */
    val script: String by lazy { read("game.js") }

    /** Has to run in the pages where the player logs in, unless the browser has something else that passes for Flash Player. */
    val loginScript: String by lazy { read("login.js") }

    private fun read(name: String) = GamePage::class.java.getResourceAsStream("/$name")!!.bufferedReader().use { it.readText() }

    /** The scenes that can be zoomed: the player's own base, and the world map. They have different buttons at the bottom. */
    val ZOOMABLE = listOf("#bHero", ".CountryButtom_CLIP")

    /** What a click on a building brings up. */
    const val MENU = ".Context_Menu_MC"

    /** How much room the game needs for its list of friends, in its own pixels. In its fullscreen mode, that's right below the screen. */
    val FRIENDS_SIZE = 920f to 133f
}
