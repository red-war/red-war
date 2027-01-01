package com.redwar.core

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** A login with QQ, which can have a base on each of the servers. */
class Login(
    val id: String,
    name: String,
    /** See [GameLink]. Null if the player hasn't logged in yet, or has to do it again. */
    var link: String? = null,
) {
    var name = name
        internal set

    /** Whether the link was found not to work any more. It's kept nevertheless, since the server could also be closed for a while. */
    var isExpired = false
    val hasToLogIn get() = link == null || isExpired
}

/** A base of the player, which is what they open. */
class Account(
    val id: String,
    val login: Login,
    /** What the player calls it, or an empty text. */
    name: String,
    /** Counted from 1. Null for the one that the game chooses, as long as it isn't known which one that is. */
    server: Int?,
    /** How far the player has got there, if that's known. */
    var level: Int? = null,
    /** The preset that is used for it when all accounts do theirs. */
    var preset: String = FlowLibrary.DEFAULT,
    uid: String? = null,
) {
    var name = name
        internal set
    var server = server
        internal set

    /**
     * The number that the player has on this server, which the page of the game shows below it. With that, they can be found in the QQ Games hall
     * if they are already playing there. Only the program for Windows does that.
     */
    var uid = uid
        internal set

    /** With a login that works, this opens the game. */
    val link get() = login.link?.let { GameLink.forServer(it, server) }
    val serverName get() = if (server == null) "上次玩的区" else "$server 区"
    val title get() = name.ifEmpty { "${login.name} · $serverName" }
}

/**
 * The player's logins and accounts, in the order that they are listed. Everything that changes them also saves them. They are in a file that has
 * to be kept from others, since the links in it are as good as a password for a while. Real passwords are never a part of this.
 */
class Accounts(private val file: File) {
    val logins = mutableListOf<Login>()

    /** Those of the same login don't have to be next to each other. */
    val all = mutableListOf<Account>()

    private var last: Account? = null

    /** The one that was opened last. */
    var current
        get() = last
        set(value) {
            last = value
            save()
        }

    init {
        if (file.isFile) try {
            load(JSONObject(file.readText()))
        } catch (_: JSONException) {
            // The player has to log in again then. What's there could still be of use to somebody.
            file.renameTo(File(file.path + ".broken"))
        }
    }

    private fun load(content: JSONObject) {
        for (item in content.optJSONArray("logins").objects()) {
            logins += Login(item.getString("id"), item.getString("name"), item.optString("link").ifEmpty { null })
        }
        for (item in content.optJSONArray("accounts").objects()) {
            val login = logins.find { it.id == item.getString("login") } ?: continue
            all += Account(
                item.getString("id"), login, item.optString("name"), item.optInt("server").takeIf { it > 0 }, item.optInt("level").takeIf { it > 0 },
                item.optString("preset").ifEmpty { FlowLibrary.DEFAULT }, item.optString("uid").ifEmpty { null },
            )
        }
        last = find(content.optString("current"))
    }

    private fun JSONArray?.objects() = List(this?.length() ?: 0) { this!!.getJSONObject(it) }

    fun save() {
        val content = JSONObject()
            .put("logins", JSONArray(logins.map { JSONObject().put("id", it.id).put("name", it.name).put("link", it.link) }))
            .put("accounts", JSONArray(all.map {
                JSONObject().put("id", it.id).put("login", it.login.id).put("name", it.name).put("server", it.server).put("level", it.level)
                    .put("preset", it.preset).put("uid", it.uid)
            }))
            .put("current", current?.id)
        file.absoluteFile.parentFile.mkdirs()
        val copy = File(file.path + ".tmp")
        copy.writeText(content.toString(1))
        // Something else can have a look at the file just then, such as a virus scanner. That never takes long.
        for (tries in MAX_TRIES downTo 0) try {
            Files.move(copy.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            break
        } catch (e: FileSystemException) {
            if (tries == 0) throw e
            Thread.sleep(PAUSE)
        }
    }

    fun find(id: String) = all.find { it.id == id }
    fun of(login: Login) = all.filter { it.login === login }

    /** Numbers aren't used again, because there can be files that belong to them. */
    private fun newId() = generateSequence(System.currentTimeMillis()) { it + 1 }.map { it.toString(36) }.first { id -> logins.none { it.id == id } && find(id) == null }

    private fun require(name: String, others: List<String>) {
        require(name.length in 1..MAX_NAME && name.none(Char::isISOControl)) { "名称要有 1 到 $MAX_NAME 个字" }
        require(name !in others) { "已经有“$name”了" }
    }

    /** For somebody who is about to log in. They only become a part of this with [onLoggedIn]. */
    fun prepareLogin() = Login(newId(), "")

    /** Without a name, it gets a number. */
    fun addLogin(name: String = "", link: String? = null) = Login(newId(), "", link).also { add(it, name) }

    private fun add(login: Login, name: String) {
        val names = logins.map { it.name }
        val own = name.ifEmpty { generateSequence(1) { it + 1 }.map { "QQ $it" }.first { it !in names } }
        require(own, names)
        login.name = own
        logins += login
        save()
    }

    /**
     * The player has logged in and got this link. They decide on a page of QQ who they log in as, so that doesn't have to be the one that they
     * wanted to log in again. Returns the login, which is a new one for somebody who hasn't been here before.
     */
    fun onLoggedIn(link: String, wanted: Login?, name: String = ""): Login {
        val player = GameLink.playerOf(link)
        val login = logins.find { known -> known.link?.let(GameLink::playerOf) == player } ?: wanted?.takeIf { it.link == null } ?: prepareLogin()
        if (login !in logins) add(login, name.takeIf { new -> logins.none { it.name == new } }.orEmpty())
        login.link = GameLink.withoutServer(link)
        login.isExpired = false
        save()
        return login
    }

    /** The login that a link is for, if there is one. As long as it hasn't got any link, it's known by the number of one of its accounts. */
    fun loginFor(link: String, uid: String?): Login? {
        val player = GameLink.playerOf(link)
        return logins.find { known -> known.link?.let(GameLink::playerOf) == player }
            ?: all.find { uid != null && it.uid == uid }?.login?.takeIf { it.link == null }
    }

    /**
     * Somebody with this login was found to play somewhere else. Returns the account that this is, which gets to know what there is about them. If
     * there isn't any yet, it's only added if the player wants that.
     */
    fun identify(login: Login, info: GameLink.Info, isAdding: Boolean): Account? {
        val (server, uid) = info.server to info.uid
        val own = of(login)
        val account = own.find { server != null && it.server == server }
            ?: own.find { uid != null && it.uid == uid && (server == null || it.server == null) }
            // Until now, it wasn't known which one this is
            ?: own.find { it.server == null && it.uid == null }
            ?: if (isAdding && (server != null || own.isEmpty())) add(login, server) else return null
        account.server = server ?: account.server
        account.level = info.level ?: account.level
        if (uid != null) give(account, uid)
        save()
        return account
    }

    /** Nobody else can have the same one, unless that was a mistake. */
    private fun give(account: Account, uid: String) {
        all.filter { it.uid == uid }.forEach { it.uid = null }
        account.uid = uid
    }

    /** The player says which number an account has, or that it doesn't have any. */
    fun setUid(account: Account, uid: String?) {
        if (uid != null) {
            require(isUid(uid)) { "UID 只有数字" }
            val other = all.find { it !== account && it.uid == uid }
            require(other == null) { "“${other?.title}”已经是这个 UID 了" }
        }
        account.uid = uid
        save()
    }

    /** The name can be empty. */
    fun add(login: Login, server: Int?, name: String = "", level: Int? = null): Account {
        requireFree(login, server)
        if (name.isNotEmpty()) require(name, all.map { it.name })
        return Account(newId(), login, name, server, level).also {
            all += it
            save()
        }
    }

    private fun requireFree(login: Login, server: Int?, except: Account? = null) {
        require(server == null || server in 1..MAX_SERVER) { "区服要写 1 到 $MAX_SERVER 之间的数字" }
        require(of(login).none { it !== except && it.server == server }) { "“${login.name}”已经有${if (server == null) "上次玩的区" else " $server 区"}了" }
    }

    fun rename(login: Login, name: String) {
        require(name, logins.filter { it !== login }.map { it.name })
        login.name = name
        save()
    }

    fun change(account: Account, name: String, server: Int? = account.server) {
        requireFree(account.login, server, except = account)
        if (name.isNotEmpty()) require(name, all.filter { it !== account }.map { it.name })
        account.name = name
        if (account.server != server) {
            account.level = null
            account.uid = null
        }
        account.server = server
        save()
    }

    /**
     * The game has started on this server. That can be another one than that of the account, because the player has changed to it in the game.
     * Returns the account for it, which is a new one if they haven't been there before, and makes it the current one.
     */
    fun visit(from: Account, server: Int, level: Int?, uid: String? = null): Account {
        val account = of(from.login).find { it.server == server }
            // Until now, it wasn't known which one this is
            ?: from.takeIf { it.server == null }?.also { it.server = server }
            ?: Account(newId(), from.login, "", server).also { all.add(all.indexOf(from) + 1, it) }
        if (from !== account && from.server == null) all -= from
        account.level = level ?: account.level
        if (uid != null) give(account, uid)
        current = account
        return account
    }

    fun remove(account: Account) {
        all -= account
        if (current === account) current = null else save()
    }

    /** Along with all of its accounts. */
    fun remove(login: Login) {
        logins -= login
        all.removeAll { it.login === login }
        if (current?.login === login) current = null else save()
    }

    /**
     * Takes over what the player had in MultiWar, the program that this has its accounts from. Everything that's there already stays the way it
     * is. Returns how many accounts are new. The passwords in that file are left alone.
     */
    fun importFrom(config: String): Int {
        val before = all.size
        for (item in JSONObject(config).optJSONArray("account").objects()) {
            val name = item.optString("remark").take(MAX_NAME)
            if (name.isEmpty()) continue
            val link = item.optString("link").takeIf(GameLink::isOne)?.let(GameLink::withoutServer)
            val login = logins.find { it.name == name } ?: addLogin(name)
            login.link = login.link ?: link
            for (red in item.optJSONArray("red").objects()) {
                val server = red.optInt("region").takeIf { it in 1..MAX_SERVER } ?: continue
                if (of(login).any { it.server == server }) continue
                val own = red.optString("remark").take(MAX_NAME)
                add(login, server, own.takeIf { new -> all.none { it.name == new } }.orEmpty())
            }
            // There's only one for all of the servers. If it's that of another one, that comes out as soon as the player is found with it.
            val uid = item.optString("id").takeIf { id -> isUid(id) && all.none { it.uid == id } } ?: continue
            of(login).firstOrNull()?.let { it.uid = it.uid ?: uid }
        }
        save()
        return all.size - before
    }

    companion object {
        /** What to call somebody who has logged in with this number. It's private, so only its end is shown. */
        fun nameFor(number: String) = "QQ 尾号 ${number.takeLast(4)}"

        /** They can have any number of digits. */
        fun isUid(text: String) = text.isNotEmpty() && text.all { it in '0'..'9' }

        const val MAX_NAME = 20
        const val MAX_SERVER = 9_999

        /** How often to try to save something again, and after how many milliseconds. */
        private const val MAX_TRIES = 40
        private const val PAUSE = 25L
    }
}
