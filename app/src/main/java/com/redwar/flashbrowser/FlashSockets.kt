package com.redwar.flashbrowser

import android.net.Uri
import android.os.SystemClock
import android.util.Xml
import android.webkit.WebView
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import java.io.IOException
import java.io.StringReader
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Opens the TCP connections that Flash content asks for, which web pages can't do on their own.
 *
 * Any page can send messages here, so this keeps to Flash Player's rule: nothing connects to a server unless the server
 * publishes a socket policy that admits the page's domain.
 *
 * Messages have the form "type id payload". Binary payloads are strings with one character per byte.
 */
class FlashSockets(
    private val webView: WebView,
    private val onConnectionChange: (connected: Boolean) -> Unit,
) : WebViewCompat.WebMessageListener {
    private val connections = ConcurrentHashMap<String, Connection>()

    val isConnected get() = connections.isNotEmpty()

    val latency get() = connections.values.firstNotNullOfOrNull { it.latency }

    override fun onPostMessage(
        view: WebView,
        message: WebMessageCompat,
        sourceOrigin: Uri,
        isMainFrame: Boolean,
        replyProxy: JavaScriptReplyProxy,
    ) {
        if (message.type != WebMessageCompat.TYPE_STRING) return
        val parts = message.data.orEmpty().split(' ', limit = 3)
        if (parts.size < 3) return
        val (type, id, payload) = parts
        when (type) {
            "open" -> {
                val port = payload.substringAfterLast('/').toIntOrNull()?.takeIf { it in 1..65535 } ?: return
                val connection = Connection(id, payload.substringBeforeLast('/'), port, replyProxy)
                if (connections.putIfAbsent(id, connection) == null) connection.open(sourceOrigin.host.orEmpty())
            }
            "send" -> connections[id]?.send(payload)
            "close" -> connections[id]?.finish()
        }
    }

    fun closeAll() = connections.values.forEach { it.finish() }

    private inner class Connection(
        private val id: String,
        private val host: String,
        private val port: Int,
        private val page: JavaScriptReplyProxy,
    ) {
        private val socket = Socket()

        /** Runs writes in order and off the main thread. Ignores those that come in after closing. */
        private val writer = ScheduledThreadPoolExecutor(1, ThreadPoolExecutor.DiscardPolicy())

        /** When the page last sent a [HEARTBEAT]. Only used by [writer], like [write]. */
        private var lastHeartbeat: Long? = null

        /** When the server was sent a [HEARTBEAT] that it hasn't answered yet. */
        @Volatile
        private var askedAt: Long? = null

        /** How long the server took to answer the last [HEARTBEAT], or takes for the current one if that is longer. */
        var latency: Long? = null
            get() = listOfNotNull(field, askedAt?.let { SystemClock.elapsedRealtime() - it }).maxOrNull()
            private set

        fun open(domain: String) = thread(name = "FlashSocket $host:$port") {
            val reason = try {
                if (!SocketPolicy.admits(domain, host, port)) throw IOException("No socket policy for $domain")
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT)
                ErrorReport.note("connected to $host:$port")
                notifyPage("open")
                notifyApp()
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val length = socket.getInputStream().read(buffer)
                    if (length < 0) break
                    askedAt?.let { latency = SystemClock.elapsedRealtime() - it }
                    askedAt = null
                    notifyPage("data", String(buffer, 0, length, Charsets.ISO_8859_1))
                }
                "by the server"
            } catch (e: IOException) {
                e.toString()
            }
            close(reason)
        }

        fun send(data: String) = writer.execute {
            val bytes = data.toByteArray(Charsets.ISO_8859_1)
            write(bytes)
            if (bytes.contentEquals(HEARTBEAT)) {
                if (lastHeartbeat == null) {
                    writer.scheduleWithFixedDelay(::standIn, HEARTBEAT_INTERVAL, HEARTBEAT_INTERVAL, TimeUnit.MILLISECONDS)
                }
                lastHeartbeat = SystemClock.elapsedRealtime()
            }
        }

        /** Sends heartbeats in place of the page when that is busy with a long script. */
        private fun standIn() {
            val silence = SystemClock.elapsedRealtime() - (lastHeartbeat ?: return)
            if (silence in HEARTBEAT_INTERVAL * 3 / 2..MAX_SILENCE) write(HEARTBEAT)
        }

        private fun write(bytes: ByteArray) = try {
            if (askedAt == null && bytes.contentEquals(HEARTBEAT)) askedAt = SystemClock.elapsedRealtime()
            socket.getOutputStream().write(bytes)
        } catch (e: IOException) {
            close(e.toString())
        }

        /** Closes the connection once everything sent so far is written. */
        fun finish() = writer.execute { close("by the page") }

        private fun close(reason: String) {
            if (!connections.remove(id, this)) return
            ErrorReport.note("connection to $host:$port closed: $reason")
            writer.shutdown()
            socket.close()
            notifyPage("close")
            notifyApp()
        }

        private fun notifyPage(type: String, payload: String = "") {
            webView.post { page.postMessage("$type $id $payload") }
        }
    }

    private fun notifyApp() = webView.post { onConnectionChange(isConnected) }

    private companion object {
        const val CONNECT_TIMEOUT = 20_000

        /** What the game keeps telling its server, which drops players that it hasn't heard from for 45 seconds. */
        val HEARTBEAT = byteArrayOf(0, 6, 4, 0x6C, 0, 0, 0, 0)
        const val HEARTBEAT_INTERVAL = 10_000L

        /** After this time the page has probably crashed. */
        const val MAX_SILENCE = 5 * 60_000L
    }
}

/** The policy files that servers use to open their sockets to Flash content from other domains. */
private object SocketPolicy {
    private const val MASTER_PORT = 843
    private const val MASTER_TIMEOUT = 3_000

    /** The game doesn't try again if it can't connect, so this has to do even with a bad network. */
    private const val TIMEOUT = 20_000
    private const val MAX_LENGTH = 20_000

    /** Asks both places where servers can have their policy at once, since many don't answer on the first. */
    fun admits(domain: String, host: String, port: Int): Boolean {
        val answers = LinkedBlockingQueue<Boolean>()
        val policyPorts = setOf(MASTER_PORT, port)
        policyPorts.forEach { policyPort ->
            thread { answers.put(request(host, policyPort)?.let { admits(domain, port, it) } ?: false) }
        }
        return policyPorts.any { answers.take() }
    }

    private fun request(host: String, port: Int): String? = try {
        val timeout = if (port == MASTER_PORT) MASTER_TIMEOUT else TIMEOUT
        Socket().use { socket ->
            socket.soTimeout = timeout
            socket.connect(InetSocketAddress(host, port), timeout)
            socket.getOutputStream().write("<policy-file-request/>\u0000".toByteArray())
            val input = socket.getInputStream().buffered()
            buildString {
                while (length < MAX_LENGTH) {
                    val byte = input.read()
                    if (byte <= 0) break
                    append(byte.toChar())
                }
            }
        }
    } catch (_: IOException) {
        null
    }

    private fun admits(domain: String, port: Int, policy: String): Boolean = try {
        val parser = Xml.newPullParser().apply { setInput(StringReader(policy)) }
        generateSequence { parser.next().takeIf { it != XmlPullParser.END_DOCUMENT } }.any { event ->
            event == XmlPullParser.START_TAG && parser.name == "allow-access-from" &&
                matchesDomain(parser.getAttributeValue(null, "domain").orEmpty(), domain) &&
                matchesPort(parser.getAttributeValue(null, "to-ports").orEmpty(), port)
        }
    } catch (_: XmlPullParserException) {
        false
    }

    private fun matchesDomain(pattern: String, domain: String) = when {
        pattern == "*" -> true
        pattern.startsWith("*.") -> ".$domain".endsWith(pattern.drop(1), ignoreCase = true)
        else -> pattern.equals(domain, ignoreCase = true)
    }

    private fun matchesPort(pattern: String, port: Int) = pattern.split(',').map { it.trim() }.any { range ->
        val first = range.substringBefore('-').toIntOrNull()
        val last = range.substringAfter('-').toIntOrNull()
        range == "*" || (first != null && last != null && port in first..last)
    }
}
