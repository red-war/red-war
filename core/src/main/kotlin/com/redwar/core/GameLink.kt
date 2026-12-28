package com.redwar.core

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/**
 * The link that QQ Games opens the game with. It holds the player's login, which is good for every server, so it has to be kept like a
 * password. Servers are counted from 1 here, like the game does it for the player, but from 0 in links.
 */
object GameLink {
    /** The game on QQ Games. Once the player has logged in there, it opens the game with a link. */
    const val LOGIN_PAGE = "https://qqgame.qq.com/webappframe/?appid=10407"
    const val HOST = "tankstorm-qqgame.sincetimes.com"
    const val ORIGIN = "https://$HOST"

    /** How the player's login works at the moment. */
    enum class State(val word: String) {
        VALID("有效"), EXPIRED("已过期"), UNREACHABLE("连不上")
    }

    private const val SERVER = "region"
    private const val TIMEOUT = 20_000

    internal fun parametersOf(link: String) = link.substringAfter('?', "").substringBefore('#').split('&')
        .associate { it.substringBefore('=') to it.substringAfter('=', "") }

    /** Whether it opens the game with a login. */
    fun isOne(url: String) = hostOf(url) == HOST && !parametersOf(url)["openkey"].isNullOrEmpty()

    private fun hostOf(url: String) = try {
        URI(url.substringBefore('?')).host
    } catch (_: Exception) {
        null
    }

    /** Tells the players apart that links are for. */
    fun playerOf(link: String) = parametersOf(link)["openid"]

    fun serverOf(url: String) = parametersOf(url)[SERVER]?.toIntOrNull()?.plus(1)

    /** Without one, the game chooses the server itself. */
    fun forServer(link: String, server: Int?) = withoutServer(link) + if (server == null) "" else "&$SERVER=${server - 1}"

    fun withoutServer(link: String) = link.replace(Regex("&$SERVER=[^&]*"), "")

    /** What the page tells the game about the player. */
    class Info(val server: Int?, val level: Int?)

    /** From the variables that the page has for the game, which look like those of a link. */
    fun infoFrom(variables: String) = parametersOf("?$variables").run {
        Info(get(SERVER)?.toIntOrNull()?.plus(1), get("level")?.toIntOrNull()?.takeIf { it > 0 })
    }

    /** Asks the server whether a link still works. This takes a while. */
    fun check(link: String): State = try {
        val connection = (URL(link).openConnection() as HttpURLConnection).apply {
            connectTimeout = TIMEOUT
            readTimeout = TIMEOUT
        }
        val page = connection.inputStream.use { it.readBytes() }.decodeToString()
        // Without a login that works, there's still a page, but not with the game
        if (".swf" in page) State.VALID else State.EXPIRED
    } catch (_: IOException) {
        State.UNREACHABLE
    }
}
