package com.redwar.core

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Gets what a game asks for, either from the files that are kept or from the server. */
class Downloads(
    private val files: GameFiles,
    private val userAgent: String,
    /** The address of the page, without anything after the server. */
    private val referer: String,
    receiver: Receiver,
    private val openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
) {
    class Request(
        /** Tells the game which one the answer is for. */
        val id: Long,
        val url: String,
        val method: String,
        /** Names and values, one after another. */
        val headers: List<String>,
        val body: ByteArray?,
        val type: String?,
    )

    /** These are called from several threads. */
    interface Receiver {
        fun cookiesFor(url: String): String?

        /** Adds a line to what is kept for error reports. */
        fun note(event: String)
        fun onResponse(id: Long, status: Int, url: String, type: String?, length: Long, isRedirected: Boolean)

        /** Returns whether the game still wants the rest. */
        fun onData(id: Long, data: ByteArray, length: Int): Boolean
        fun onFetchEnd(id: Long, error: String?)
    }

    // A connection can outlive the game. Don't keep the game with it.
    @Volatile private var receiver: Receiver? = receiver
    private val closed = CountDownLatch(1)
    private val connections = mutableMapOf<Thread, HttpURLConnection>()
    private val threads = ThreadPoolExecutor(MOST, MOST, 30, TimeUnit.SECONDS, LinkedBlockingQueue()) { task ->
        Thread(task, "download").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }

    fun start(request: Request) {
        if (receiver == null) return
        try {
            threads.execute { download(request) }
        } catch (_: RejectedExecutionException) {
            // The game has ended
        }
    }

    fun close() {
        val active = synchronized(connections) {
            if (receiver == null) return
            receiver = null
            connections.values.toList().also { connections.clear() }
        }
        closed.countDown()
        // Interrupting a FileChannel read would make a good file look damaged to GameFiles.
        threads.queue.clear()
        threads.shutdown()
        // Some implementations wait for the read to end. Don't make the caller wait too.
        if (active.isNotEmpty()) thread(name = "disconnect", isDaemon = true) {
            for (connection in active) connection.runCatching { disconnect() }
        }
    }

    private fun checkOpen() {
        if (receiver == null) throw InterruptedException()
    }

    private fun forgetConnection() = synchronized(connections) { connections.remove(Thread.currentThread()) }

    private fun download(request: Request) {
        if (receiver == null) return
        var error: String? = null
        files.note(request.url, System.currentTimeMillis())
        try {
            if (request.method == "GET" && files.keeps(request.url)) getFile(request) else passOn(request, connect(request, usesCache = true))
        } catch (_: InterruptedException) {
            return
        } catch (e: IOException) {
            error = e.toString()
        } finally {
            forgetConnection()
        }
        receiver?.onFetchEnd(request.id, error)
    }

    /** Only asks the server for a file if there could be a newer one than what's there. */
    private fun getFile(request: Request) = files.find(request.url).use { stored ->
        if (stored != null && files.isCurrent(stored, System.currentTimeMillis())) return passOn(request, stored)
        val conditions = listOf("If-None-Match" to stored?.description?.tag, "If-Modified-Since" to stored?.description?.modified)
            .flatMap { (name, value) -> if (value == null) emptyList() else listOf(name, value) }
        val connection = try {
            connect(request, conditions, usesCache = false)
        } catch (e: IOException) {
            // An old one is better than none
            return passOn(request, stored ?: throw e)
        }
        if (stored != null && connection.responseCode == HttpURLConnection.HTTP_NOT_MODIFIED) {
            forgetConnection()
            if (receiver == null) return
            files.onChecked(stored, System.currentTimeMillis())
            passOn(request, stored)
        } else {
            passOn(request, connection, isKept = true)
        }
    }

    private fun passOn(request: Request, stored: GameFiles.Stored) {
        receiver?.onResponse(request.id, 200, stored.description.url, stored.description.type, stored.length, false) ?: return
        if (stored.length == 0L) return
        val buffer = ByteArray(minOf(stored.length, BUFFER.toLong()).toInt())
        while (receiver != null) {
            val length = stored.read(buffer)
            if (length < 0 || receiver?.onData(request.id, buffer, length) != true) break
        }
    }

    private fun passOn(request: Request, connection: HttpURLConnection, isKept: Boolean = false) {
        val status = connection.responseCode
        val stream = if (status >= 400) connection.errorStream else connection.inputStream
        stream.use { input ->
            val address = connection.url.toString()
            val type = connection.contentType
            val size = connection.contentLengthLong
            receiver?.onResponse(request.id, status, address, type, size, address != request.url) ?: return
            if (input == null || receiver == null) return

            var draft: GameFiles.Draft? = null
            /** The game gets its file even if there's no room for it here. */
            fun keep(action: () -> Unit) = try {
                action()
            } catch (_: IOException) {
                draft?.close()
                draft = null
            }
            if (isKept && status == HttpURLConnection.HTTP_OK && address == request.url) keep {
                val (tag, modified) = listOf("ETag", "Last-Modified").map(connection::getHeaderField)
                draft = files.Draft(GameFiles.Description(request.url, type, tag, modified))
            }
            try {
                // Most images fit into one read. Keep a reasonable minimum in case the
                // server understates the length, and still read all the way to EOF.
                val capacity = if (size < 0) BUFFER else size.coerceIn(MIN_BUFFER.toLong(), BUFFER.toLong()).toInt()
                var current = ByteArray(capacity)
                var received = 0L
                while (receiver != null) {
                    val buffer = current
                    val length = input.read(buffer)
                    // Disconnecting can look just like the end of the file, even halfway through it.
                    if (receiver == null) break
                    if (length < 0) {
                        if (size < 0 || received == size) keep { draft?.finish(System.currentTimeMillis()) }
                        break
                    }
                    received += length
                    keep { draft?.write(buffer, length) }
                    if (receiver?.onData(request.id, buffer, length) != true) break
                    if (buffer.size < BUFFER && received > size && received >= capacity) current = ByteArray(BUFFER)
                }
            } finally {
                draft?.close()
            }
        }
    }

    /**
     * Waits for an answer. If the connection breaks before that, this tries again like browsers do. The game asks for each of its files
     * only once, and doesn't go on without some of them.
     */
    private fun connect(request: Request, conditions: List<String> = emptyList(), usesCache: Boolean): HttpURLConnection {
        val headers = request.headers + conditions
        var attempt = 1
        while (true) {
            try {
                var connection = open(URL(request.url), request.method, headers, request.body, request.type, usesCache)
                // Java follows redirects itself, but not from http to https.
                for (i in 0..MAX_REDIRECTS) {
                    checkOpen()
                    val status = connection.responseCode
                    checkOpen()
                    if (status !in 300..399 || i == MAX_REDIRECTS) break
                    val target = connection.getHeaderField("Location") ?: break
                    forgetConnection()?.disconnect()
                    connection = open(URL(connection.url, target), "GET", headers, null, null, usesCache)
                }
                return connection
            } catch (e: IOException) {
                forgetConnection()?.disconnect()
                if (request.method != "GET" || attempt == MAX_ATTEMPTS) throw e
                receiver?.note("download failed, trying again: ${e.javaClass.simpleName}")
                if (closed.await(attempt * 700L, TimeUnit.MILLISECONDS)) throw InterruptedException()
                attempt++
            }
        }
    }

    private fun open(url: URL, method: String, headers: List<String>, body: ByteArray?, type: String?, usesCache: Boolean): HttpURLConnection {
        checkOpen()
        return openConnection(url).apply {
            useCaches = usesCache
            connectTimeout = TIMEOUT
            readTimeout = TIMEOUT
            requestMethod = method
            setRequestProperty("User-Agent", userAgent)
            setRequestProperty("Referer", referer)
            receiver?.cookiesFor(url.toString())?.let { setRequestProperty("Cookie", it) }
            headers.chunked(2).forEach { (name, value) -> setRequestProperty(name, value) }
            if (body != null) {
                doOutput = true
                setFixedLengthStreamingMode(body.size)
                setRequestProperty("Content-Type", type)
            }
            // Register before the first operation that can wait for the server, including a POST.
            synchronized(connections) {
                checkOpen()
                connections[Thread.currentThread()] = this
            }
            if (body != null) outputStream.use {
                checkOpen()
                it.write(body)
            }
        }
    }

    companion object {
        /** The game asks for hundreds of small files at once. */
        const val MOST = 16
        private const val TIMEOUT = 30_000
        private const val MAX_REDIRECTS = 5
        private const val MAX_ATTEMPTS = 3
        private const val MIN_BUFFER = 8 * 1024
        private const val BUFFER = 64 * 1024
    }
}
