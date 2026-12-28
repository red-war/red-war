package com.redwar.core

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.charset.CharacterCodingException
import java.time.Clock
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.xml.parsers.ParserConfigurationException
import javax.xml.parsers.SAXParserFactory
import kotlin.concurrent.thread

/** One lookup of the public activity calendar. No player, game connection or login is needed. */
class ActivityPreview internal constructor(
    private val clock: Clock,
    private val nanoTime: () -> Long = System::nanoTime,
    private val openConnection: (URL) -> HttpURLConnection,
) {
    constructor() : this(Clock.systemDefaultZone(), openConnection = { it.openConnection() as HttpURLConnection })

    data class Result(val version: String, val events: List<Event>)
    data class Event(val name: String, val start: String, val end: String)

    @Volatile private var cancelled = false
    private val active = AtomicReference<HttpURLConnection?>()
    private var started = 0L

    /** Runs on the caller's background thread, including [onProgress]. */
    @Throws(IOException::class)
    fun load(onProgress: (String) -> Unit = {}): Result {
        started = nanoTime()
        val now = LocalDateTime.now(clock)
        for (daysAgo in 0 until DAYS) {
            val date = now.toLocalDate().minusDays(daysAgo.toLong()).format(DateTimeFormatter.BASIC_ISO_DATE)
            var latest: Result? = null
            // A missing 01 means an older date. After 01, the first gap ends this day's updates.
            for (number in 1..99) {
                remainingMillis()
                onProgress("正在查询 $date v$number…")
                val xml = download(date + number.toString().padStart(2, '0')) ?: break
                val events = parse(xml, now) ?: break
                latest = Result("$date v$number", events)
            }
            remainingMillis()
            if (latest != null) return latest
        }
        throw IOException("最近 $DAYS 天未找到活动配置")
    }

    /** Some implementations of disconnect wait for a read to finish. Never wait on the UI thread. */
    fun cancel() {
        cancelled = true
        val connection = active.getAndSet(null) ?: return
        thread(name = "activity-disconnect", isDaemon = true) { runCatching { connection.disconnect() } }
    }

    private fun remainingMillis(): Int {
        if (cancelled || Thread.currentThread().isInterrupted) throw InterruptedIOException("已取消获取活动预告")
        val left = TOTAL_TIMEOUT - TimeUnit.NANOSECONDS.toMillis(nanoTime() - started)
        if (left <= 0) throw IOException("获取活动预告超时，请稍后重试")
        return left.toInt()
    }

    private class ResponseError(message: String) : IOException(message)

    /** Only a missing object ends a search. A failed request must not make an older version look current. */
    private fun download(id: String): String? {
        remainingMillis()
        try {
            val connection = openConnection(URL("${BASE}dll_$id.xml"))
            active.set(connection)
            try {
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.connectTimeout = minOf(remainingMillis(), IO_TIMEOUT)
                connection.readTimeout = connection.connectTimeout
                when (val status = connection.responseCode) {
                    HttpURLConnection.HTTP_NOT_FOUND -> return null
                    HttpURLConnection.HTTP_OK -> Unit
                    else -> throw ResponseError("获取活动预告失败（HTTP $status）")
                }
                remainingMillis()
                val length = connection.contentLengthLong
                if (length > MAX_BYTES) throw ResponseError("活动配置文件过大")
                val bytes = ByteArrayOutputStream()
                connection.inputStream.use { input ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        remainingMillis()
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (bytes.size() + count > MAX_BYTES) throw ResponseError("活动配置文件过大")
                        bytes.write(buffer, 0, count)
                    }
                }
                remainingMillis()
                if (length >= 0 && length != bytes.size().toLong()) throw ResponseError("活动配置下载不完整")
                return bytes.toByteArray().decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
            } finally {
                if (active.compareAndSet(connection, null)) connection.disconnect()
            }
        } catch (e: IOException) {
            remainingMillis() // Disconnecting can also look like a network failure.
            when (e) {
                is ResponseError -> throw e
                is SocketTimeoutException -> throw IOException("获取活动预告超时，请稍后重试", e)
                is CharacterCodingException -> throw IOException("活动配置编码无效", e)
                else -> throw IOException("无法下载活动预告，请检查网络连接", e)
            }
        }
    }

    private fun parse(xml: String, now: LocalDateTime): List<Event>? {
        // Android's parser doesn't support the Xerces disallow-doctype-decl feature. Check the very
        // same decoded characters that SAX will read, never a byte stream with a selectable encoding.
        if ("<!DOCTYPE" in xml || "<!ENTITY" in xml) throw IOException("活动配置包含不允许的 XML 声明")
        val handler = CalendarHandler(now)
        try {
            val parser = SAXParserFactory.newInstance().newSAXParser()
            parser.xmlReader.setFeature("http://xml.org/sax/features/external-general-entities", false)
            parser.xmlReader.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            val text = BARE_AMP.replace(xml, "&amp;")
            parser.parse(InputSource(StringReader(text)), handler)
        } catch (e: SAXException) {
            throw IOException("活动配置 XML 无效", e)
        } catch (e: ParserConfigurationException) {
            throw IOException("无法解析活动配置", e)
        }
        // The CDN can also send its missing-object error document instead of an HTTP 404.
        if (handler.root == "Error" && "<Code>NoSuchKey</Code>" in xml) return null
        if (handler.root != "dll" || !handler.hasPanel) throw IOException("活动配置格式无效")
        return handler.events.sortedBy { it.first }.map { it.second }
    }

    private class CalendarHandler(private val now: LocalDateTime) : DefaultHandler() {
        var root: String? = null
        var hasPanel = false
        private val panels = mutableListOf<String>()
        val events = mutableListOf<Pair<LocalDateTime, Event>>()

        override fun resolveEntity(publicId: String?, systemId: String?): InputSource = throw SAXException()

        override fun startElement(uri: String, localName: String, qName: String, attributes: Attributes) {
            if (root == null) root = qName
            when (qName) {
                "panel" -> {
                    hasPanel = true
                    panels.add(attributes.getValue("name").orEmpty().trim())
                }
                // The buttons are inside other elements of the panel, not its direct children.
                "topbtn" -> {
                    val name = panels.lastOrNull()?.takeIf { it.isNotEmpty() } ?: return
                    val start = time(attributes.getValue("start")) ?: return
                    if (start <= now) return
                    val end = time(attributes.getValue("end")) ?: return
                    if (end < start) return
                    events.add(start to Event(name, start.format(DISPLAY), end.format(DISPLAY)))
                }
            }
        }

        override fun endElement(uri: String, localName: String, qName: String) {
            if (qName == "panel") panels.removeAt(panels.lastIndex)
        }

        private fun time(value: String?): LocalDateTime? {
            if (value.isNullOrBlank()) return null
            return try {
                LocalDateTime.parse(value.trim(), TIME)
            } catch (_: DateTimeParseException) {
                null
            }
        }
    }

    private companion object {
        const val BASE = "https://redwar-cdn.sincetimes.com/100616028/res/20120522/config/"
        const val DAYS = 30
        const val IO_TIMEOUT = 8_000
        const val TOTAL_TIMEOUT = 30_000
        const val MAX_BYTES = 2 * 1024 * 1024
        val BARE_AMP = Regex("""&(?!amp;|lt;|gt;|quot;|apos;|#[0-9]+;|#x[0-9a-fA-F]+;)""")
        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu:M:d:H:m[:s]", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT)
        val DISPLAY: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm", Locale.ROOT)
    }
}
