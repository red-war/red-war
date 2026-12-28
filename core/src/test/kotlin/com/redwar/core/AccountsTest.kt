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
            {"order": 0, "remark": "大号QQ", "qq": "1", "password": "geheim", "id": "", "link": "$link&region=3", "red": [
                {"remark": "大号", "region": 2, "order": 0, "setting": {}}, {"remark": "二号", "region": 5, "order": 1, "setting": {}}]},
            {"order": 1, "remark": "小号QQ", "password": "geheim", "link": "", "red": [{"remark": "小号", "region": 1}, {"remark": "坏的", "region": 0}]},
            {"remark": "空的"}
        ]}"""
        assertEquals(2, accounts.importFrom(config))
        assertEquals(listOf("已有的", "二号", "小号"), accounts.all.map { it.name })
        assertEquals(listOf(link, null, null), accounts.logins.map { it.link })
        assertEquals("空的", accounts.logins[2].name)
        assertFalse("geheim" in file.readText())
        assertEquals("Once is enough", 0, accounts.importFrom(config))
    }
}
