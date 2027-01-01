package com.redwar.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class DownloadsTest {
    @get:Rule val temporary = TemporaryFolder()

    private val files by lazy {
        GameFiles(File(temporary.root, "files"), File(temporary.root, "old"), "game", object : GameFiles.Memory {
            override val version = ""
            override val since = 0L
            override fun save(version: String, since: Long) {}
        })
    }

    // An unknown protocol fails before it can reach the network, even on a cache miss.
    private val url = "offline://files/image.png"
    private val content = ByteArray(100_000) { it.toByte() }
    private fun request(id: Long, address: String = url) = Downloads.Request(id, address, "GET", emptyList(), null, null)

    private open class Connection(private val content: InputStream, address: String = "https://files.invalid/image.png") : HttpURLConnection(URL(address)) {
        val disconnected = CountDownLatch(1)
        override fun connect() {}
        override fun usingProxy() = false
        override fun getResponseCode() = HTTP_OK
        override fun getInputStream() = content
        override fun disconnect() = disconnected.countDown()
    }

    private fun save(time: Long = System.currentTimeMillis()) {
        files.Draft(GameFiles.Description(url, "image/png", null, null)).use {
            it.write(content, content.size)
            it.finish(time)
        }
    }

    private open class Receiver : Downloads.Receiver {
        val responses = ConcurrentLinkedQueue<Long>()
        val data = ByteArrayOutputStream()
        val ends = ConcurrentLinkedQueue<Pair<Long, String?>>()
        val done = CountDownLatch(1)
        override fun cookiesFor(url: String): String? = null
        override fun note(event: String) {}
        override fun onResponse(id: Long, status: Int, url: String, type: String?, length: Long, isRedirected: Boolean) {
            responses.add(id)
        }
        override fun onData(id: Long, data: ByteArray, length: Int): Boolean {
            this.data.write(data, 0, length)
            return true
        }
        override fun onFetchEnd(id: Long, error: String?) {
            ends.add(id to error)
            done.countDown()
        }
    }

    private fun Thread.awaitEnd() {
        join(5_000)
        assertFalse(isAlive)
    }

    @Test fun aCachedFileReachesTheGame() {
        save()
        val receiver = Receiver()
        val downloads = Downloads(files, "", "", receiver)
        try {
            downloads.start(request(1))
            assertTrue(receiver.done.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(1L), receiver.responses.toList())
            assertArrayEquals(content, receiver.data.toByteArray())
            assertEquals(listOf(1L to null), receiver.ends.toList())
        } finally {
            downloads.close()
        }
    }

    @Test fun cachedPicturesDoNotNeedMovieSizedBuffers() {
        for (size in listOf(0, 1, 700, 65_535, 65_536, 65_537)) {
            val expected = content.copyOf(size)
            files.Draft(GameFiles.Description(url, "image/png", null, null)).use {
                it.write(expected, size)
                it.finish(System.currentTimeMillis())
            }
            val buffers = mutableListOf<Int>()
            val receiver = object : Receiver() {
                override fun onData(id: Long, data: ByteArray, length: Int): Boolean {
                    buffers += data.size
                    return super.onData(id, data, length)
                }
            }
            val downloads = Downloads(files, "", "", receiver)
            try {
                downloads.start(request(1))
                assertTrue(receiver.done.await(5, TimeUnit.SECONDS))
                assertEquals(listOf(1L), receiver.responses.toList())
                assertEquals(listOf(1L to null), receiver.ends.toList())
                assertArrayEquals(expected, receiver.data.toByteArray())
                assertEquals(if (size == 0) emptySet() else setOf(minOf(size, 65_536)), buffers.toSet())
            } finally {
                downloads.close()
            }
        }
    }

    @Test fun closingStopsTheCurrentFilesAndDiscardsTheQueue() {
        save()
        val started = CountDownLatch(Downloads.MOST)
        val resume = CountDownLatch(1)
        val workers = ConcurrentLinkedQueue<Thread>()
        val receiver = object : Receiver() {
            override fun onResponse(id: Long, status: Int, url: String, type: String?, length: Long, isRedirected: Boolean) {
                super.onResponse(id, status, url, type, length, isRedirected)
                workers.add(Thread.currentThread())
                started.countDown()
                resume.await(5, TimeUnit.SECONDS)
            }
        }
        val downloads = Downloads(files, "", "", receiver)
        try {
            repeat(Downloads.MOST) { downloads.start(request(it.toLong())) }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            downloads.start(request(100))
            downloads.close()
            downloads.close()
            downloads.start(request(101))
        } finally {
            resume.countDown()
            downloads.close()
        }
        workers.forEach { it.awaitEnd() }
        assertEquals(Downloads.MOST, receiver.responses.size)
        assertEquals(0, receiver.data.size())
        assertTrue(receiver.ends.isEmpty())
        assertEquals(content.size.toLong(), files.find(url)?.use { it.length })
    }

    @Test fun aCompleteDownloadIsKept() {
        val connection = Connection(content.inputStream())
        val receiver = Receiver()
        val downloads = Downloads(files, "", "", receiver) { connection }
        val address = connection.url.toString()
        try {
            downloads.start(request(1, address))
            assertTrue(receiver.done.await(5, TimeUnit.SECONDS))
            assertArrayEquals(content, receiver.data.toByteArray())
            assertEquals(listOf(1L to null), receiver.ends.toList())
            assertEquals(content.size.toLong(), files.find(address)?.use { it.length })
        } finally {
            downloads.close()
        }
    }

    @Test fun lengthOnlySizesTheBufferAndDecidesWhetherToKeepTheFile() {
        val picture = content.copyOf(12_345)
        for (reported in listOf(-1L, 0L, 1L, picture.size.toLong(), Long.MAX_VALUE)) {
            val address = "https://files.invalid/$reported.png"
            val connection = object : Connection(picture.inputStream(), address) {
                override fun getContentLengthLong() = reported
            }
            val receiver = object : Receiver() {
                val capacities = mutableSetOf<Int>()
                override fun onData(id: Long, data: ByteArray, length: Int): Boolean {
                    capacities += data.size
                    return super.onData(id, data, length)
                }
            }
            val downloads = Downloads(files, "", "", receiver) { connection }
            try {
                downloads.start(request(1, address))
                assertTrue(receiver.done.await(5, TimeUnit.SECONDS))
                assertArrayEquals(picture, receiver.data.toByteArray())
                assertEquals(listOf(1L to null), receiver.ends.toList())
                val expected = when (reported) {
                    0L, 1L -> setOf(8192, 65_536)
                    picture.size.toLong() -> setOf(picture.size)
                    else -> setOf(65_536)
                }
                assertEquals(expected, receiver.capacities)
                val saved = files.find(address)?.use { it.length }
                assertEquals(if (reported < 0 || reported == picture.size.toLong()) picture.size.toLong() else null, saved)
            } finally {
                downloads.close()
            }
        }
    }

    @Test fun aDisconnectThatLooksLikeEndOfFileDoesNotPublishTheDraft() {
        val reading = CountDownLatch(1)
        lateinit var worker: Thread
        lateinit var connection: Connection
        connection = Connection(object : ByteArrayInputStream(byteArrayOf(1, 2, 3)) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (available() == 0) {
                    worker = Thread.currentThread()
                    reading.countDown()
                    connection.disconnected.await(5, TimeUnit.SECONDS)
                }
                return super.read(buffer, offset, length)
            }
        })
        val receiver = Receiver()
        val downloads = Downloads(files, "", "", receiver) { connection }
        val address = connection.url.toString()
        try {
            downloads.start(request(1, address))
            assertTrue(reading.await(5, TimeUnit.SECONDS))
        } finally {
            downloads.close()
        }
        assertTrue(connection.disconnected.await(5, TimeUnit.SECONDS))
        worker.awaitEnd()
        assertEquals(3, receiver.data.size())
        assertTrue(receiver.ends.isEmpty())
        assertNull(files.find(address)?.use { it.length })
        assertTrue(File(temporary.root, "files").list()!!.isEmpty())
    }

    @Test fun closingWhileOpeningAPostDoesNotSendItOrWaitForAResponse() {
        val opening = CountDownLatch(1)
        val caller = Thread.currentThread()
        lateinit var worker: Thread
        val connection = object : Connection(content.inputStream()) {
            val sent = ByteArrayOutputStream()
            var readResponse = false
            var disconnectedOnCaller = false
            override fun getOutputStream(): ByteArrayOutputStream {
                worker = Thread.currentThread()
                opening.countDown()
                disconnected.await(5, TimeUnit.SECONDS)
                return sent
            }
            override fun getResponseCode(): Int {
                readResponse = true
                return HTTP_OK
            }
            override fun disconnect() {
                disconnectedOnCaller = Thread.currentThread() === caller
                super.disconnect()
            }
        }
        val receiver = Receiver()
        val downloads = Downloads(files, "", "", receiver) { connection }
        try {
            downloads.start(Downloads.Request(1, connection.url.toString(), "POST", emptyList(), content, "application/octet-stream"))
            assertTrue(opening.await(5, TimeUnit.SECONDS))
        } finally {
            downloads.close()
        }
        assertTrue(connection.disconnected.await(5, TimeUnit.SECONDS))
        worker.awaitEnd()
        assertFalse(connection.disconnectedOnCaller)
        assertEquals(0, connection.sent.size())
        assertFalse(connection.readResponse)
        assertTrue(receiver.ends.isEmpty())
    }

    @Test fun closingCancelsRetriesWithoutSendingTheOldFile() {
        save(1_000)
        val failed = CountDownLatch(1)
        val attempts = ConcurrentLinkedQueue<Thread>()
        val receiver = object : Receiver() {
            override fun note(event: String) {
                attempts.add(Thread.currentThread())
                failed.countDown()
            }
        }
        val downloads = Downloads(files, "", "", receiver)
        try {
            downloads.start(request(1))
            assertTrue(failed.await(5, TimeUnit.SECONDS))
        } finally {
            downloads.close()
        }
        attempts.first().awaitEnd()
        assertEquals(1, attempts.size)
        assertTrue(receiver.responses.isEmpty())
        assertTrue(receiver.ends.isEmpty())
    }
}
