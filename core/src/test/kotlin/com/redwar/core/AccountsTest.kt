package com.redwar.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AccountsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val file by lazy { File(folder.root, "private/accounts.json") }
    private val link = "https://tankstorm-qqgame.sincetimes.com/?access_token=a&openid=b&openkey=c&pf=qqgame&pfkey=d"

    @Test
    fun `links are recognized and lead to a server`() {
        assertTrue(GameLink.isOne(link))
        assertTrue(GameLink.isOne("$link&region=4"))
        for (other in listOf(
            "https://tankstorm-qqgame.sincetimes.com/", "https://tankstorm-qqgame.sincetimes.com/?openkey=", "https://qqgame.qq.com/?openkey=c",
            "https://qqgame.qq.com/?url=tankstorm-qqgame.sincetimes.com&openkey=c", "about:blank", "", "a b",
        )) assertFalse(other, GameLink.isOne(other))

        assertNull(GameLink.serverOf(link))
        assertEquals(5, GameLink.serverOf("$link&region=4"))
        assertEquals("$link&region=0", GameLink.forServer(link, 1))
        assertEquals("$link&region=35", GameLink.forServer("$link&region=4", 36))
        assertEquals(link, GameLink.forServer("$link&region=4", null))
        assertEquals("$link&region=1", GameLink.forServer(link.replace("&pfkey", "&region=7&pfkey"), 2))
    }

    @Test
    fun `the page tells the server and the level`() {
        GameLink.infoFrom("openid=1&region=1&port=8001&level=28&firstLogin=false").run {
            assertEquals(2, server)
            assertEquals(28, level)
        }
        GameLink.infoFrom("regions=1&level=0").run {
            assertNull(server)
            assertNull(level)
        }
    }

    @Test
    fun `everything is still there the next time`() {
        val accounts = Accounts(file)
        val login = accounts.addLogin("大号QQ", link)
        accounts.addLogin()
        val first = accounts.add(login, 2, "大号", 28)
        val second = accounts.add(login, 36)
        second.preset = "小号收菜"
        accounts.add(accounts.logins[1], null)
        accounts.current = second

        val again = Accounts(file)
        assertEquals(listOf("大号QQ", "QQ 1"), again.logins.map { it.name })
        assertEquals(listOf(link, null), again.logins.map { it.link })
        assertEquals(listOf(first.id, second.id), again.of(again.logins[0]).map { it.id })
        assertEquals(listOf("大号", "大号QQ · 36 区", "QQ 1 · 上次玩的区"), again.all.map { it.title })
        assertEquals(listOf(2, 36, null), again.all.map { it.server })
        assertEquals(listOf(28, null, null), again.all.map { it.level })
        assertEquals(listOf(FlowLibrary.DEFAULT, "小号收菜", FlowLibrary.DEFAULT), again.all.map { it.preset })
        assertEquals(second.id, again.current!!.id)
        assertEquals("$link&region=35", again.current!!.link)
        assertNull(again.all[2].link)
    }

    @Test
    fun `a broken file doesn't get in the way`() {
        file.parentFile.mkdirs()
        file.writeText("{\"logins\": [")
        val accounts = Accounts(file)
        assertTrue(accounts.logins.isEmpty())
        assertEquals("{\"logins\": [", File(file.path + ".broken").readText())
        accounts.addLogin("新的")
        assertEquals(1, Accounts(file).logins.size)
    }

    @Test
    fun `names and servers have to be different`() {
        val accounts = Accounts(file)
        val (one, two) = List(2) { accounts.addLogin("QQ号$it") }
        assertThrows(IllegalArgumentException::class.java) { accounts.addLogin("QQ号0") }
        assertThrows(IllegalArgumentException::class.java) { accounts.rename(one, "QQ号1") }
        accounts.rename(one, "QQ号0")

        val account = accounts.add(one, 1, "大号")
        accounts.add(two, 1)
        accounts.add(two, 2)
        assertThrows(IllegalArgumentException::class.java) { accounts.add(one, 1) }
        assertThrows(IllegalArgumentException::class.java) { accounts.add(one, 2, "大号") }
        assertThrows(IllegalArgumentException::class.java) { accounts.add(one, 0) }
        assertThrows(IllegalArgumentException::class.java) { accounts.add(one, 3, "长".repeat(21)) }
        accounts.change(account, "大号", 5)
        assertEquals(5, account.server)
        val other = accounts.add(one, 6)
        assertThrows(IllegalArgumentException::class.java) { accounts.change(other, "", 5) }
        assertThrows(IllegalArgumentException::class.java) { accounts.change(other, "大号") }
        assertEquals("", other.name)
    }

    @Test
    fun `logging in again doesn't make another login`() {
        val accounts = Accounts(file)
        fun linkFor(player: String, key: String) = link.replace("openid=b", "openid=$player").replace("openkey=c", "openkey=$key")
        val one = accounts.onLoggedIn(linkFor("one", "1") + "&region=3", null, "QQ 尾号1111")
        assertEquals("QQ 尾号1111", one.name)
        assertEquals(linkFor("one", "1"), one.link)
        one.isExpired = true
        assertTrue(one.hasToLogIn)

        assertSame(one, accounts.onLoggedIn(linkFor("one", "2"), one))
        assertEquals(linkFor("one", "2"), one.link)
        assertFalse(one.hasToLogIn)
        assertSame("Also if it was meant to be another one", one, accounts.onLoggedIn(linkFor("one", "3"), null))

        // Somebody else must not get their accounts
        val two = accounts.onLoggedIn(linkFor("two", "1"), one, "QQ 尾号1111")
        assertNotSame(one, two)
        assertEquals("QQ 1", two.name)
        assertEquals(linkFor("one", "3"), one.link)

        // Until they have done it, they aren't there
        val prepared = accounts.prepareLogin()
        assertEquals(2, accounts.logins.size)
        assertSame(prepared, accounts.onLoggedIn(linkFor("prepared", "1"), prepared, "QQ 尾号2222"))
        assertEquals("QQ 尾号2222", prepared.name)
        assertSame(prepared, accounts.logins.last())
        accounts.remove(prepared)

        val new = accounts.addLogin("还没登录")
        assertTrue(new.hasToLogIn)
        assertSame(new, accounts.onLoggedIn(linkFor("three", "1"), new))
        assertEquals(3, Accounts(file).logins.size)
    }

    private fun linkFor(player: String, server: Int? = null, key: String = "c") =
        GameLink.forServer(link.replace("openid=b", "openid=$player").replace("openkey=c", "openkey=$key"), server)

    /** What the program does with somebody that it has found in the hall. */
    private fun Accounts.take(link: String, info: GameLink.Info, isAdding: Boolean): Account? {
        val login = loginFor(link, info.uid)
        return if (login == null && !isAdding) null else identify(onLoggedIn(link, login), info, isAdding)
    }

    private fun Accounts.list() = all.map { "${it.login.name} ${it.server} ${it.level} ${it.uid}" }

    @Test
    fun `everybody in the hall can be added at once`() {
        val accounts = Accounts(file)
        val found = listOf(
            linkFor("one", 34) to GameLink.Info(34, 32, "1034"), linkFor("one", 35) to GameLink.Info(35, 22, "1035"),
            linkFor("two") to GameLink.Info(2, 28, "2002"), linkFor("three") to GameLink.Info(null, null, "3001"),
        )
        for ((link, info) in found) assertEquals(info.uid, accounts.take(link, info, isAdding = true)!!.uid)
        val all = listOf("QQ 1 34 32 1034", "QQ 1 35 22 1035", "QQ 2 2 28 2002", "QQ 3 null null 3001")
        assertEquals(all, accounts.list())
        assertEquals(all, Accounts(file).list())

        // The next time, they only get their new links
        for ((link, info) in found) accounts.take(link.replace("openkey=c", "openkey=new"), info, isAdding = true)
        assertEquals(all, accounts.list())
        assertEquals(listOf("one", "two", "three").map { linkFor(it, key = "new") }, accounts.logins.map { it.link })

        // By then, it's known where the last one is
        accounts.take(linkFor("three", 7), GameLink.Info(7, 5, "3001"), isAdding = true)
        assertEquals("QQ 3 7 5 3001", accounts.list().last())
        assertEquals(4, accounts.all.size)
    }

    @Test
    fun `those in the hall are found by their number`() {
        val accounts = Accounts(file)
        val first = accounts.add(accounts.addLogin("还没登录"), 3)
        val second = accounts.add(accounts.addLogin("登录过", linkFor("two", key = "old")), null)
        assertNull("Nobody has this one", accounts.take(linkFor("one", 3), GameLink.Info(3, 9, "1003"), isAdding = false))
        accounts.setUid(first, "1003")
        assertSame(first, accounts.take(linkFor("one", 3), GameLink.Info(3, 9, "1003"), isAdding = false))
        assertEquals(linkFor("one"), first.login.link)

        // With a login, it isn't needed any more
        first.login.isExpired = true
        accounts.setUid(first, null)
        assertSame(first, accounts.take(linkFor("one", 3, "new"), GameLink.Info(3, null, "1003"), isAdding = false))
        assertFalse(first.login.hasToLogIn)
        assertSame(second, accounts.take(linkFor("two", 8), GameLink.Info(8, 20, "2008"), isAdding = false))
        assertEquals(listOf("还没登录 3 9 1003", "登录过 8 20 2008"), accounts.list())

        // They are on another server there, which isn't in the list. The login is good for all of them.
        assertNull(accounts.take(linkFor("two", 9, "newer"), GameLink.Info(9, 1, "2009"), isAdding = false))
        assertEquals(linkFor("two", key = "newer"), second.login.link)
        assertNull(accounts.take(linkFor("two", key = "newest"), GameLink.Info(null, null, "2009"), isAdding = true))
        assertEquals(listOf("还没登录 3 9 1003", "登录过 8 20 2008"), accounts.list())
    }

    @Test
    fun `a number that is wrong goes to the one that has it`() {
        val accounts = Accounts(file)
        val login = accounts.addLogin("一", linkFor("one"))
        val (first, second) = accounts.add(login, 34) to accounts.add(login, 35)
        val other = accounts.add(accounts.addLogin("二", linkFor("two")), 2)
        accounts.setUid(other, "1035")
        assertEquals("“二 · 2 区”已经是这个 UID 了", assertThrows(IllegalArgumentException::class.java) { accounts.setUid(first, "1035") }.message)
        assertThrows(IllegalArgumentException::class.java) { accounts.setUid(first, "12a") }
        accounts.setUid(other, "1035")

        assertSame("The login says who it is", second, accounts.take(linkFor("one", 35), GameLink.Info(35, 22, "1035"), isAdding = false))
        assertEquals(listOf(null, "1035", null), accounts.all.map { it.uid })
        accounts.setUid(second, null)
        accounts.setUid(first, "1035")
        assertSame("So does the server", second, accounts.take(linkFor("one", 35), GameLink.Info(35, 22, "1035"), isAdding = false))
        assertEquals(listOf(null, "1035", null), accounts.all.map { it.uid })

        // The game itself says it as well once it's open here
        accounts.setUid(first, "1")
        accounts.visit(first, 34, 32, "1034")
        accounts.visit(second, 35, null)
        assertEquals(listOf("一 34 32 1034", "一 35 22 1035", "二 2 null null"), Accounts(file).list())
        accounts.change(second, "", 36)
        assertNull("They have another one there", second.uid)
    }

    @Test
    fun `nothing is lost while something else reads the file`() {
        val accounts = Accounts(file)
        accounts.save()
        // On Windows, it can't be replaced as long as this is open
        val reader = java.io.RandomAccessFile(file, "r")
        val closing = kotlin.concurrent.thread {
            Thread.sleep(200)
            reader.close()
        }
        accounts.addLogin("新的")
        closing.join()
        assertEquals(listOf("新的"), Accounts(file).logins.map { it.name })
    }

    @Test
    fun `the page says who a link is for`() {
        fun look(content: String) = GameLink.pageFrom(content).run { listOf(state, info?.server, info?.level, info?.uid) }
        val variables = "openid=b&amp;openkey=c&amp;uid=876543212345678&amp;coinserver=https://game.invalid/&amp;region=34&amp;level=22"
        val game = """<embed src="https://game.invalid/a.swf" flashvars="$variables" />"""
        val found = listOf(GameLink.State.VALID, 35, 22, "876543212345678")
        assertEquals(found, look("<script>var region = 1; open('a?uid=' + uid + '&region=' + region)</script>$game"))
        val scripts = """<script>var uid = "876543212345678"; open("a.swf?openid=b&region=34"); open("b?level=1")</script>"""
        assertEquals(listOf(GameLink.State.VALID, 35, null, "876543212345678"), look(scripts))
        assertEquals(listOf(GameLink.State.VALID, null, null, null), look("<script>open('a.swf?uid=' + uid)</script>"))
        assertEquals(listOf(GameLink.State.EXPIRED, null, null, null), look("<p>您的身份认证已经失效</p>"))
    }

    @Test
    fun `servers that were opened in the game are remembered`() {
        val accounts = Accounts(file)
        val login = accounts.addLogin("QQ", link)
        val first = accounts.add(login, null)
        accounts.add(accounts.addLogin("其他"), 9)

        // The first time, it's only known afterwards which server it was
        assertSame(first, accounts.visit(first, 2, 28))
        assertEquals(2, first.server)
        assertEquals(28, first.level)
        assertSame(first, accounts.visit(first, 2, null))
        assertEquals(28, first.level)

        val second = accounts.visit(first, 36, 1)
        assertNotSame(first, second)
        assertSame(second, accounts.current)
        assertEquals("It's next to the one before", listOf(2, 36, 9), accounts.all.map { it.server })
        assertSame(first, accounts.visit(second, 2, 29))
        assertEquals(3, Accounts(file).all.size)

        // It turns out to be one that's there already
        val unknown = accounts.add(login, null)
        assertSame(second, accounts.visit(unknown, 36, 2))
        assertEquals(3, accounts.all.size)
    }

    @Test
    fun `what's removed is gone`() {
        val accounts = Accounts(file)
        val (one, two) = List(2) { accounts.addLogin(link = link) }
        val account = accounts.add(one, 1)
        accounts.add(one, 2)
        val other = accounts.add(two, 1)
        accounts.current = account
        accounts.remove(account)
        assertNull(accounts.current)
        accounts.current = other
        accounts.remove(one)
        assertSame(other, accounts.current)
        assertEquals(listOf(other.id), Accounts(file).all.map { it.id })
        accounts.remove(two)
        assertNull(Accounts(file).current)
        assertEquals("QQ 1", accounts.addLogin().name)
    }

    @Test
    fun `accounts from MultiWar are taken over without passwords`() {
        val accounts = Accounts(file)
        accounts.add(accounts.addLogin("大号QQ"), 2, "已有的")
        val config = """{"account": [
            {"order": 0, "remark": "大号QQ", "qq": "1", "password": "geheim", "id": "876543212345678", "link": "$link&region=3", "red": [
                {"remark": "大号", "region": 2, "order": 0, "setting": {}}, {"remark": "二号", "region": 5, "order": 1, "setting": {}}]},
            {"order": 1, "remark": "小号QQ", "password": "geheim", "id": "不知道", "link": "", "red": [{"remark": "小号", "region": 1}, {"remark": "坏的", "region": 0}]},
            {"remark": "空的"}
        ]}"""
        assertEquals(2, accounts.importFrom(config))
        assertEquals(listOf("已有的", "二号", "小号"), accounts.all.map { it.name })
        assertEquals(listOf(link, null, null), accounts.logins.map { it.link })
        assertEquals("空的", accounts.logins[2].name)
        assertEquals(listOf("876543212345678", null, null), Accounts(file).all.map { it.uid })
        assertFalse("geheim" in file.readText())
        assertEquals("Once is enough", 0, accounts.importFrom(config))
    }
}
