package com.redwar.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream

class GameFilesTest {
    @get:Rule val temporary = TemporaryFolder()

    private class Notes(override var version: String = "", override var since: Long = 0) : GameFiles.Memory {
        override fun save(version: String, since: Long) {
            this.version = version
            this.since = since
        }
    }

    private val memory = Notes("/config_2026122502.xml", 1_000_000)
    private val folder by lazy { File(temporary.root, "files") }
    private val oldFolder by lazy { File(temporary.root, "game").apply { mkdirs() } }
    private val files by lazy { GameFiles(folder, oldFolder, "tankstorm-qqgame.sincetimes.com", memory) }

    private fun save(url: String, content: ByteArray, time: Long, tag: String? = "\"tag\"") =
        files.Draft(GameFiles.Description(url, "image/png", tag, null)).use {
            content.asList().chunked(1000).forEach { part -> it.write(part.toByteArray(), part.size) }
            it.finish(time)
        }

    private fun read(url: String) = files.find(url)?.use { stored ->
        val content = ByteArrayOutputStream()
        val buffer = ByteArray(700)
        while (true) {
            val count = stored.read(buffer)
            if (count < 0) break
            content.write(buffer, 0, count)
        }
        assertEquals(stored.length, content.size().toLong())
        content.toByteArray()
    }

    private fun isCurrent(url: String, now: Long) = files.find(url)!!.use { files.isCurrent(it, now) }

    @Test fun keepsWhatItGets() {
        val content = ByteArray(200_000) { (it * it / 7).toByte() }
        save(PICTURE, content, 2_000_000)
        assertArrayEquals(content, read(PICTURE))
        files.find(PICTURE)!!.use {
            assertEquals("image/png", it.description.type)
            assertEquals("\"tag\"", it.description.tag)
            assertNull(it.description.modified)
        }
        assertNull(files.find("$PICTURE.png"))

        save(PICTURE, ByteArray(0), 3_000_000)
        assertEquals(0, read(PICTURE)!!.size)
        assertEquals(1, folder.list()!!.size)
    }

    @Test fun unfinishedFilesAreNotThere() {
        files.Draft(GameFiles.Description(PICTURE, null, null, null)).use { it.write(ByteArray(10), 10) }
        assertNull(files.find(PICTURE))
        assertEquals(0, folder.list()!!.size)
    }

    @Test fun damagedFilesAreNotUsed() {
        save(PICTURE, ByteArray(5000), 2_000_000)
        val file = folder.listFiles()!!.single()
        file.writeBytes(file.readBytes().copyOf(3000))
        assertNull(files.find(PICTURE))
        assertFalse(file.exists())

        file.writeBytes(ByteArray(0))
        assertNull(files.find(PICTURE))
    }

    @Test fun onlyFilesAreKept() {
        for (url in listOf(PICTURE, "$SERVER/config/Shop_2026122502.dat", "http://qqgameplatcdn.qq.com/social_hall/face_icon/1-1.png")) {
            assertTrue(url, files.keeps(url))
        }
        for (url in listOf(
            "https://tankstorm-qqgame.sincetimes.com/ru.war",
            "https://tankstorm-qqgame.sincetimes.com/picture.png",
            "$SERVER/flash/config_2026122502.xml?gsCacheBusterID=179819206786",
            "http://thirdapp1.qlogo.cn/qzopenapp/2026122401/50",
        )) assertFalse(url, files.keeps(url))
    }

    @Test fun filesWithVersionsStayCurrent() {
        for (name in listOf("flash/RedWar_2026122401.swf", "config/Shop_2026122502.dat", "Resource/luckWheel2026083101/2_1.png")) {
            save("$SERVER/$name", ByteArray(1), 5_000)
            assertTrue(name, isCurrent("$SERVER/$name", 9_000_000_000))
        }
        // This is no date, and neither is the folder that all of them are in
        save("$SERVER/icon/12026122401.png", ByteArray(1), 5_000)
        assertFalse(isCurrent("$SERVER/icon/12026122401.png", 2_000_000))
    }

    @Test fun othersStayCurrentUntilTheNextUpdate() {
        save(PICTURE, ByteArray(1), 900_000)
        assertFalse("from before the last update", isCurrent(PICTURE, 2_000_000))
        files.find(PICTURE)!!.use { files.onChecked(it, 2_000_000) }
        assertTrue(isCurrent(PICTURE, 90_000_000))

        files.note("$SERVER/flash/config_2026122502.xml?gsCacheBusterID=1", 100_000_000)
        assertTrue(isCurrent(PICTURE, 100_000_000))
        files.note("$SERVER/flash/config_2026122601.xml?gsCacheBusterID=2", 110_000_000)
        assertFalse(isCurrent(PICTURE, 110_000_000))
        assertEquals("/config_2026122601.xml", memory.version)
        assertEquals(110_000_000, memory.since)

        files.find(PICTURE)!!.use { files.onChecked(it, 110_001_000) }
        assertTrue(isCurrent(PICTURE, 111_000_000))
        assertFalse("a week later", isCurrent(PICTURE, 110_001_000 + 7L * 24 * 60 * 60 * 1000))
    }

    @Test fun theClockCanGoBack() {
        save(PICTURE, ByteArray(1), 2_000_000)
        assertFalse(isCurrent(PICTURE, 500_000))
        files.note("$SERVER/flash/config_2026122502.xml", 500_000)
        files.find(PICTURE)!!.use { files.onChecked(it, 600_000) }
        assertTrue(isCurrent(PICTURE, 700_000))
    }

    private fun putIntoOldCache(url: String, content: ByteArray, vararg headers: String) {
        val name = MessageDigest.getInstance("MD5").digest(url.toByteArray()).joinToString("") { "%02x".format(it) }
        val lines = listOf(url, "GET", "1", "Accept-Encoding: gzip", "HTTP/1.1 200 OK", "${headers.size}", *headers, "", "TLS_AES_256_GCM_SHA384")
        File(oldFolder, "$name.0").writeText(lines.joinToString("\n"))
        File(oldFolder, "$name.1").writeBytes(content)
    }

    @Test fun filesMoveFromTheOldCache() {
        val content = "Some text".toByteArray()
        putIntoOldCache(
            PICTURE, content, "Content-Type: image/png", "Etag: \"a\"", "Last-Modified: Fri, 23 Jun 2017 16:58:32 GMT",
            "X-Android-Received-Millis: 1500000",
        )
        assertArrayEquals(content, read(PICTURE))
        assertEquals(0, oldFolder.list()!!.size)
        files.find(PICTURE)!!.use {
            assertEquals("\"a\"", it.description.tag)
            assertEquals("Fri, 23 Jun 2017 16:58:32 GMT", it.description.modified)
        }
        assertTrue(isCurrent(PICTURE, 2_000_000))

        val packed = ByteArrayOutputStream().also { GZIPOutputStream(it).use { zip -> zip.write(content) } }.toByteArray()
        putIntoOldCache("$SERVER/words.txt", packed, "Content-Encoding: gzip")
        assertArrayEquals(content, read("$SERVER/words.txt"))
        assertFalse(isCurrent("$SERVER/words.txt", 2_000_000))
    }

    @Test fun nonsenseInTheOldCacheIsIgnored() {
        val name = "%032x".format(0)
        File(oldFolder, "$name.0").writeText("something")
        putIntoOldCache(PICTURE, ByteArray(3))
        val headers = oldFolder.listFiles()!!.single { it.name.endsWith(".0") && !it.name.startsWith(name) }
        for (text in listOf("", PICTURE, headers.readText().replace("200 OK", "404 Not Found"), headers.readText().replace(PICTURE, "other"))) {
            headers.writeText(text)
            assertNull(text, files.find(PICTURE))
        }
    }

    @Test fun theOldCacheGoesAwayWithTheNextUpdate() {
        putIntoOldCache(PICTURE, ByteArray(3))
        files.note("$SERVER/flash/config_2026122502.xml", 2_000_000)
        files.tidyUp(2_000_000)
        assertTrue(oldFolder.exists())
        files.note("$SERVER/flash/config_2026122601.xml", 3_000_000)
        assertFalse(oldFolder.exists())
        files.tidyUp(3_000_000)
        assertEquals(0, folder.list()!!.size)
    }

    @Test fun theOldestFilesGoFirst() {
        for (i in 1..10) save("$SERVER/icon/$i.png", ByteArray(10_000), i * 1_000_000L)
        files.tidyUp(20_000_000, 200_000)
        assertEquals(10, folder.list()!!.size)
        files.tidyUp(20_000_000, 90_000)
        val left = (1..10).filter { files.find("$SERVER/icon/$it.png")?.close() != null }
        assertEquals((5..10).toList(), left)
    }

    @Test fun onlyAbandonedDraftsAreRemovedAtTheLimit() {
        val now = 20_000_000L
        val hour = 3_600_000L
        val picture = ByteArray(1000) { it.toByte() }
        save(PICTURE, picture, 1_000_000)
        val fresh = File(folder, "new1.tmp").apply { writeText("draft"); setLastModified(now - hour) }
        val stale = File(folder, "new2.tmp").apply { writeText("draft"); setLastModified(now - 2 * hour) }
        files.tidyUp(now, folder.listFiles()!!.sumOf { it.length() })
        assertTrue(fresh.exists())
        assertFalse(stale.exists())
        assertArrayEquals(picture, read(PICTURE))
    }

    @Test fun abandonedFilesGoAway() {
        val draft = files.Draft(GameFiles.Description(PICTURE, null, null, null))
        val file = folder.listFiles()!!.single()
        files.tidyUp(file.lastModified() + 1000)
        assertTrue(file.exists())
        draft.close()
        File(folder, "new1.tmp").apply { writeText("rest") }.setLastModified(1_000_000)
        files.tidyUp(1_000_000 + 2 * 60 * 60 * 1000)
        assertEquals(0, folder.list()!!.size)
    }

    private companion object {
        const val SERVER = "https://redwar-cdn.sincetimes.com/100616028/res/20120522"
        const val PICTURE = "$SERVER/icon/liudanpao2_3.png"
    }
}
