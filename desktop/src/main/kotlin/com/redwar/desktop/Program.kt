package com.redwar.desktop

import com.redwar.core.Account
import com.redwar.core.Accounts
import com.redwar.core.FlowLibrary
import com.redwar.core.FlowProgram
import com.redwar.core.GameFiles
import com.redwar.core.GameLink
import com.redwar.core.Login
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/** What all parts of the program share. Everything that it keeps is in the given folder. */
class Program(val folder: File) {
    val settings = Settings(File(folder, "settings.json"))
    val accounts = Accounts(File(folder, "accounts.json"))
    val passwords = Passwords(File(folder, "passwords.json"))
    val library = FlowLibrary.open(folder)

    /** All games share the same files, and there's only a single place that downloads them. */
    val files = GameFiles(File(folder, "files"), File(folder, "none"), GameLink.HOST, SavedVersion(File(folder, "files.json")))
    private val checker = SelectorChecker()

    /** The games that are open, in the order that the player has opened them. */
    val games = LinkedHashMap<Account, OpenGame>()

    /** What has happened with each account since the program was started, whether its game is still open or not. */
    private val logs = HashMap<Account, Log>()
    fun logOf(account: Account) = logs.getOrPut(account, ::Log)

    val journal = File(folder, "events.txt")

    /** Appears when the player has started the program once more, see [main]. */
    private val call = callIn(folder)
    fun takeCall() = call.delete()

    init {
        takeCall()
        WindowProcess.errors = File(folder, "errors.txt")
        for (file in listOf(journal, WindowProcess.errors)) if (file.length() > MAX_JOURNAL) file.delete()
        note("program started")
        thread(isDaemon = true, name = "tidying", priority = Thread.MIN_PRIORITY) {
            tidyUp()
            Thread.sleep(TIDYING_DELAY)
            files.tidyUp(System.currentTimeMillis())
        }
    }

    /** The browser's data of accounts that aren't there any more. It also has their logins. */
    private fun tidyUp() {
        val used = accounts.logins.map { webFolder(it.id) } + accounts.all.map { webFolder(it.id) }
        for (file in File(folder, WEB).listFiles().orEmpty()) if (file !in used) file.deleteRecursively()
    }

    /** Where the browser keeps what belongs to a login or an account. */
    fun webFolder(id: String) = File(File(folder, WEB), id)

    /** Where a game saves its data. */
    fun storageFolder(account: Account) = File(File(folder, "saves"), account.id).apply { mkdirs() }

    /** Data that games don't need to have in memory. */
    val dataFolder get() = File(folder, "unpacked")

    /** Adds a line to what helps with finding mistakes. */
    @Synchronized
    fun note(event: String) {
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT).format(Date())
        journal.appendText("$time $event\n")
    }

    fun selectorError(selector: String) = checker.errorIn(selector)

    /** Gets a flow ready to run. Throws a [FlowProgram.Error] if there's something wrong with it. */
    fun compile(path: String) = FlowProgram.compile(path, library::load, ::selectorError)

    private class SavedVersion(file: File) : GameFiles.Memory {
        private val content = SavedObject(file)
        override val version: String get() = content.json.optString("version")
        override val since get() = content.json.optLong("since")
        override fun save(version: String, since: Long) = content.change { put("version", version).put("since", since) }
    }

    companion object {
        private const val WEB = "web"
        private const val MAX_JOURNAL = 1L shl 20
        private const val TIDYING_DELAY = 120_000L

        fun callIn(folder: File) = File(folder, "call")

        /** Only known if it isn't run by a developer. */
        val VERSION: String = System.getProperty("redwar.version", "dev")
        val HAS_DEBUG_MODE = VERSION == "dev" || '-' in VERSION
    }
}

/** An object in a file. */
open class SavedObject(private val file: File) {
    val json: JSONObject = try {
        if (file.isFile) JSONObject(file.readText()) else JSONObject()
    } catch (_: JSONException) {
        JSONObject()
    }

    @Synchronized
    fun change(action: JSONObject.() -> Unit) {
        json.action()
        file.absoluteFile.parentFile.mkdirs()
        file.writeText(json.toString(1))
    }
}

/**
 * What the player logs in with, if they want that to be remembered. The window for that has it encrypted, see `password.rs`, so nothing here
 * knows more than whether there is something. It's not a part of the settings, since error reports show those.
 */
class Passwords(file: File) : SavedObject(file) {
    operator fun get(login: Login) = json.optString(login.id)

    /** Without a secret, there's nothing left of the last one. */
    operator fun set(login: Login, secret: String?) = change { put(login.id, secret) }
}

/** What the player has chosen for all games. */
class Settings(file: File) : SavedObject(file) {
    /** Which games can be heard: `focused` for the one that the player looks at, `always` or `never`. */
    var sound: String
        get() = json.optString("sound", "focused")
        set(value) = change { put("sound", value) }

    /** Whether to show as many pictures per second as the screen can, in the window that the player looks at. */
    var isSmooth: Boolean
        get() = json.optBoolean("smooth", true)
        set(value) = change { put("smooth", value) }

    /** How large to show the games, in percent. */
    var iconSize: Int
        get() = json.optInt("iconSize", 100)
        set(value) = change { put("iconSize", value) }

    /** What games try to draw with first: `vulkan`, `dx12`, `gl`, or nothing in particular. */
    var graphics: String
        get() = json.optString("graphics")
        set(value) = change { put("graphics", value) }

    var hidesFriends: Boolean
        get() = json.optBoolean("hidesFriends", true)
        set(value) = change { put("hidesFriends", value) }

    /** Whether the player has last wanted to have their password remembered, which is a good guess for the next login. */
    var remembersPasswords: Boolean
        get() = json.optBoolean("remembersPasswords")
        set(value) = change { put("remembersPasswords", value) }

    /** Whether the main window is always in front of the games. */
    var isOnTop: Boolean
        get() = json.optBoolean("onTop")
        set(value) = change { put("onTop", value) }

    /** Whether minimized windows are in the [Tray] and not in the taskbar. */
    var usesTray: Boolean
        get() = json.optBoolean("tray")
        set(value) = change { put("tray", value) }

    /** The left and upper edge, width and height of a window, by a name for it. */
    fun placeOf(name: String) = json.optJSONObject("places")?.optJSONArray(name)?.let { place -> List(4) { place.getInt(it) } }
    fun setPlace(name: String, place: List<Int>) = change { put("places", (optJSONObject("places") ?: JSONObject()).put(name, place)) }

    /** The accounts that the player opens together. */
    var chosen: Set<String>
        get() = json.optJSONArray("chosen")?.map { "$it" }?.toSet().orEmpty()
        set(value) = change { put("chosen", value.toList()) }
}
