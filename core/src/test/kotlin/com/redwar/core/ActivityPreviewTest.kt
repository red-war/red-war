package com.redwar.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class ActivityPreviewTest {
    // Already December 27 locally, though it's still the 26th in UTC.
    private val clock = Clock.fixed(Instant.parse("2026-12-26T16:00:00Z"), ZoneOffset.ofHours(8))
    private val untimed = """<dll><panel name="常驻"><topbtn start="" end=""/></panel></dll>"""

    private open class Reply(url: URL, private val status: Int, private val body: String = "") : HttpURLConnection(url) {
        val disconnected = CountDownLatch(1)
        var length = -1L
        override fun connect() {}
        override fun usingProxy() = false
        override fun getResponseCode() = status
        override fun getContentLengthLong() = length
        override fun getInputStream(): InputStream = body.byteInputStream()
        override fun disconnect() = disconnected.countDown()
    }

    private fun load(xml: String) = ActivityPreview(clock) { url ->
        if (url.path.endsWith("2026122701.xml")) Reply(url, 200, xml) else Reply(url, 404)
    }.load()

    @Test fun searchesByLocalDateAndStopsAtTheFirstGap() {
        val requests = mutableListOf<Reply>()
        val progress = mutableListOf<String>()
        val preview = ActivityPreview(clock) { url ->
            val response = when (requests.size) {
                0 -> Reply(url, 404)
                1 -> Reply(url, 200, untimed)
                2 -> Reply(url, 200, """<dll><panel name="新活动"><view><topbtn start="2027:1:1:0:0" end="2027:1:1:23:59:59"/></view></panel></dll>""")
                3 -> Reply(url, 200, "<Error><Code>NoSuchKey</Code></Error>")
                else -> error("Queried past the gap")
            }
            requests.add(response)
            response
        }
        val result = preview.load { progress.add(it) }
        assertEquals("20261226 v2", result.version)
        assertEquals(listOf(ActivityPreview.Event("新活动", "2027-01-01 00:00", "2027-01-01 23:59")), result.events)
        val ids = listOf("2026122701", "2026122601", "2026122602", "2026122603")
        assertEquals(ids.map { "https://redwar-cdn.sincetimes.com/100616028/res/20120522/config/dll_$it.xml" }, requests.map { it.url.toString() })
        assertEquals(ids.size, progress.size)
        requests.forEachIndexed { index, connection ->
            assertTrue(progress[index].contains(ids[index].take(8)))
            assertEquals("GET", connection.requestMethod)
            assertTrue(connection.requestProperties.isEmpty())
            assertFalse(connection.instanceFollowRedirects)
            assertFalse(connection.useCaches)
            assertTrue(connection.connectTimeout > 0 && connection.readTimeout > 0)
            assertEquals(0L, connection.disconnected.count)
        }
    }

    @Test fun matchesButtonsToPanelsAndOrdersBySecondsBeforeFormatting() {
        val result = load("\uFEFF" + """
            <dll>
              <panel name="A&B &amp; &lt;C&gt; &quot;D&quot; &apos;E&apos; &#65;&#x42;">
                <view><buttons><topbtn start="2027:1:2:3:4" end="2027:01:02:13:06:59"/></buttons></view>
              </panel>
              <panel name="稍后"><topbtn start="2026:12:27:0:0:30" end="2026:12:27:0:1"/></panel>
              <panel name="先开始">
                <topbtn start="2026:12:26:0:0" end="2027:1:1:1:1"/>
                <topbtn start="2026:12:27:0:0" end="2027:1:1:1:1"/>
                <topbtn start="2026:12:27:0:0:01" end="2026:12:27:0:2"/>
              </panel>
              <topbtn start="2027:1:3:0:0" end="2027:1:3:0:1"/>
              <panel><topbtn start="2027:1:3:0:0" end="2027:1:3:0:1"/></panel>
              <panel name="无效">
                <topbtn start="2027:2:29:0:0" end="2027:3:1:0:0"/>
                <topbtn start="2027:1:1:0:0" end="2027:1:1:24:0"/>
                <topbtn start="2027:1:1:0:0"/>
                <topbtn start="2027:1:1:0:0" end="2026:1:1:0:0"/>
              </panel>
            </dll>
        """.trimIndent())
        assertEquals("20261227 v1", result.version)
        assertEquals(listOf(
            ActivityPreview.Event("先开始", "2026-12-27 00:00", "2026-12-27 00:02"),
            ActivityPreview.Event("稍后", "2026-12-27 00:00", "2026-12-27 00:01"),
            ActivityPreview.Event("A&B & <C> \"D\" 'E' AB", "2027-01-02 03:04", "2027-01-02 13:06"),
        ), result.events)
        assertTrue(load(untimed).events.isEmpty())
    }

    @Test fun malformedOrUnsafeDocumentsAreNotEmptyCalendars() {
        for (xml in listOf(
            "", "<html><panel/></html>", "<Error><Code>AccessDenied</Code></Error>", "<dll/>",
            "<dll><panel>", "$untimed<broken>", "<!DOCTYPE dll>$untimed",
            """<!DOCTYPE dll [<!ENTITY x SYSTEM "urn:forbidden">]><dll><panel>&x;</panel></dll>""",
        )) {
            val error = assertThrows(IOException::class.java) { load(xml) }
            assertTrue(error.message.orEmpty().contains("活动配置"))
        }
    }

    @Test fun searchesHaveFiniteDateAndRevisionRanges() {
        val misses = mutableListOf<String>()
        val none = ActivityPreview(clock) { url -> misses.add(url.path); Reply(url, 404) }
        assertThrows(IOException::class.java) { none.load() }
        assertEquals(30, misses.size)
        assertTrue(misses.last().endsWith("dll_2026112801.xml"))
        var requests = 0
        val latest = ActivityPreview(clock) { url -> requests++; Reply(url, 200, untimed) }.load()
        assertEquals(99, requests)
        assertEquals("20261227 v99", latest.version)
    }

    @Test fun redirectsAndServerErrorsDoNotSelectAStaleVersion() {
        for (status in listOf(302, 403, 429, 500)) {
            var count = 0
            val preview = ActivityPreview(clock) { url -> if (++count == 1) Reply(url, 200, untimed) else Reply(url, status) }
            val error = assertThrows(IOException::class.java) { preview.load() }
            assertTrue(error.message.orEmpty().contains("HTTP $status"))
            assertEquals(2, count)
        }
    }

    @Test fun networkAndTimeoutErrorsAreTranslated() {
        val offline = ActivityPreview(clock) { throw UnknownHostException() }
        assertTrue(assertThrows(IOException::class.java) { offline.load() }.message.orEmpty().contains("网络"))
        val slow = ActivityPreview(clock) { throw SocketTimeoutException() }
        assertTrue(assertThrows(IOException::class.java) { slow.load() }.message.orEmpty().contains("超时"))
        var time = 0L
        val manySlowMisses = ActivityPreview(clock, { time }) { url ->
            object : Reply(url, 404) {
                override fun getResponseCode(): Int {
                    time += TimeUnit.SECONDS.toNanos(6)
                    return 404
                }
            }
        }
        assertTrue(assertThrows(IOException::class.java) { manySlowMisses.load() }.message.orEmpty().contains("超时"))
        assertEquals(TimeUnit.SECONDS.toNanos(30), time)
    }

    @Test fun rejectsTruncatedAndOversizedFilesEvenWithoutAContentLength() {
        val truncated = ActivityPreview(clock) { url -> Reply(url, 200, untimed).apply { length = 1024 } }
        assertTrue(assertThrows(IOException::class.java) { truncated.load() }.message.orEmpty().contains("不完整"))
        val oversized = ActivityPreview(clock) { url -> Reply(url, 200, untimed + " ".repeat(2 * 1024 * 1024)) }
        assertTrue(assertThrows(IOException::class.java) { oversized.load() }.message.orEmpty().contains("过大"))
    }

    @Test fun cancellationBeforeOrDuringARequestStopsTheSearchOffTheUiThread() {
        val before = ActivityPreview(clock) { error("Should not open a connection") }
        before.cancel()
        assertThrows(IOException::class.java) { before.load { error("Should not report progress") } }

        val waiting = CountDownLatch(1)
        var disconnectedOn: Thread? = null
        val preview = ActivityPreview(clock) { url ->
            object : Reply(url, 200) {
                override fun getResponseCode(): Int {
                    waiting.countDown()
                    assertTrue(disconnected.await(5, TimeUnit.SECONDS))
                    throw IOException("Disconnected")
                }
                override fun disconnect() {
                    disconnectedOn = Thread.currentThread()
                    super.disconnect()
                }
            }
        }
        val task = FutureTask { assertThrows(IOException::class.java) { preview.load() } }
        thread(isDaemon = true) { task.run() }
        assertTrue(waiting.await(5, TimeUnit.SECONDS))
        preview.cancel()
        preview.cancel()
        assertTrue(task.get(5, TimeUnit.SECONDS).message.orEmpty().contains("取消"))
        assertNotSame(Thread.currentThread(), disconnectedOn)
    }
}
