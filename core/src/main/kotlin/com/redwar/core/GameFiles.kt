package com.redwar.core

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/**
 * Keeps the files of the game, so that it only has to download what's new.
 *
 * Going by the server, pictures are only good for an hour, so the game would ask for hundreds of them again nearly each time that it starts.
 * But many files have a version in their address, and the configuration of the game gets another name with each update. The others are only
 * looked at again after that. Android's own cache can't do this, and takes several milliseconds for each file.
 */
class GameFiles(
    private val folder: File,
    /** What Android's cache has kept for earlier versions of the app. The files move from there when they are needed. */
    private val oldFolder: File,
    /** Nothing is kept from this server, as its answers aren't files. */
    private val gameServer: String,
    private val memory: Memory,
) {
    /** The version of the game's files, and when it was seen for the first time. */
    interface Memory {
        val version: String
        val since: Long
        fun save(version: String, since: Long)
    }

    /** What the server has told about a file. */
    class Description(val url: String, val type: String?, val tag: String?, val modified: String?)

    /** A file that is there, and ready to be read. */
    class Stored(val file: File, val description: Description, val length: Long, private val content: InputStream) : Closeable {
        fun read(buffer: ByteArray) = content.read(buffer)
        override fun close() = content.close()
    }

    /** A file on its way. It's only there for others after [finish]. */
    inner class Draft(private val description: Description) : Closeable {
        private val file = File.createTempFile(NEW, null, folder)
        private val output = file.outputStream()
        private var length = 0L

        init {
            output.write(header())
        }

        /** The length is filled in by [finish]. */
        private fun header(): ByteArray {
            val fields = ByteArrayOutputStream()
            DataOutputStream(fields).run {
                writeLong(0)
                description.run { listOf(url, type, tag, modified) }.forEach { writeUTF(it.orEmpty()) }
            }
            val header = ByteArrayOutputStream()
            DataOutputStream(header).run {
                writeInt(FORMAT)
                writeInt(fields.size())
            }
            fields.writeTo(header)
            return header.toByteArray()
        }

        fun write(buffer: ByteArray, count: Int) {
            output.write(buffer, 0, count)
            length += count
        }

        fun finish(time: Long) {
            output.channel.position(LENGTH_OFFSET)
            DataOutputStream(output).writeLong(length)
            output.close()
            file.setLastModified(time)
            Files.move(file.toPath(), place(description.url).toPath(), StandardCopyOption.REPLACE_EXISTING)
        }

        override fun close() {
            output.close()
            file.delete()
        }
    }

    init {
        folder.mkdirs()
    }

    private fun place(url: String) = File(folder, nameFor(url))

    /** Has to be called with every address that the game asks for, as one of them tells the version. */
    @Synchronized
    fun note(url: String, now: Long) {
        val version = CONFIGURATION.find(url.substringBefore('?'))?.value ?: return
        val last = memory.version
        if (version == last && memory.since <= now) return
        // What hasn't moved from there until now probably isn't needed any more
        if (last.isNotEmpty() && version != last) oldFolder.renameTo(File(folder, OLD))
        memory.save(version, now)
    }

    fun keeps(url: String): Boolean {
        val address = url.substringAfter("://", "")
        return '?' !in address && address.substringBefore('/') != gameServer && address.substringAfterLast('.') in FILE_TYPES
    }

    /** Whether a file can be used without asking for a newer one. */
    fun isCurrent(stored: Stored, now: Long): Boolean {
        val checkedAt = stored.file.lastModified()
        return VERSION.containsMatchIn(stored.description.url) || checkedAt in memory.since..now && now - checkedAt < WEEK
    }

    /** The server says that this file hasn't changed. */
    fun onChecked(stored: Stored, now: Long) {
        stored.file.setLastModified(now)
    }

    /** The result has to be closed. */
    fun find(url: String): Stored? = open(url) ?: if (moveFromOldCache(url)) open(url) else null

    private fun open(url: String): Stored? {
        val file = place(url)
        // Unlike other ways to read a file, this lets it be replaced in the meantime on Windows as well
        val channel = try {
            FileChannel.open(file.toPath())
        } catch (_: IOException) {
            return null
        }
        try {
            // Most pictures are much smaller than the buffer for a movie. This includes the header.
            val size = channel.size()
            val content = Channels.newInputStream(channel).buffered(size.coerceIn(1, BUFFER.toLong()).toInt())
            val input = DataInputStream(content)
            if (input.readInt() == FORMAT) {
                val fields = input.readInt()
                val length = input.readLong()
                val (address, type, tag, modified) = List(4) { input.readUTF().ifEmpty { null } }
                // They can be shorter than they were after the phone has lost its power
                val isWhole = length >= 0 && size == LENGTH_OFFSET + fields + length
                if (isWhole && address == url) return Stored(file, Description(url, type, tag, modified), length, content)
            }
        } catch (_: IOException) {
        }
        channel.close()
        file.delete()
        return null
    }

    private fun moveFromOldCache(url: String): Boolean {
        val name = nameFor(url)
        val headers = File(oldFolder, "$name.0")
        val body = File(oldFolder, "$name.1")
        if (!headers.exists()) return false
        try {
            // The address comes first, then what the server has said, and its certificates at the end
            val lines = headers.readLines()
            fun value(header: String) = lines.find { it.startsWith("$header: ", ignoreCase = true) }?.substringAfter(": ")
            if (lines[0] != url || lines[1] != "GET" || " 200 " !in "${lines[3 + lines[2].toInt()]} ") return false
            val content = body.inputStream()
            (if (value("Content-Encoding") == "gzip") GZIPInputStream(content) else content).use { input ->
                Draft(Description(url, value("Content-Type"), value("ETag"), value("Last-Modified"))).use { draft ->
                    val buffer = ByteArray(BUFFER)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        draft.write(buffer, count)
                    }
                    draft.finish(value("X-Android-Received-Millis")?.toLongOrNull() ?: 0)
                }
            }
            return true
        } catch (_: IOException) {
            return false
        } catch (_: RuntimeException) {
            // It isn't in the format that it should be
            return false
        } finally {
            headers.delete()
            body.delete()
        }
    }

    /** Deletes what isn't needed any more. This can take a while. */
    fun tidyUp(now: Long, limit: Long = MAX_SIZE) {
        File(folder, OLD).deleteRecursively()
        val files = folder.listFiles() ?: return
        val sizes = LongArray(files.size) { files[it].length() }
        var excess = sizes.sum() - limit
        // Only drafts need a timestamp while everything still fits. Otherwise make a bit of room for next time, oldest files first.
        val times = if (excess > 0) LongArray(files.size) { files[it].lastModified() } else null
        val order = if (times == null) files.indices else files.indices.sortedBy { times[it] }
        if (excess > 0) excess += limit / 4
        for (i in order) {
            val file = files[i]
            val isAbandoned = file.name.startsWith(NEW) && now - (times?.get(i) ?: file.lastModified()) > HOUR
            if ((excess > 0 || isAbandoned) && file.delete()) excess -= sizes[i]
        }
    }

    companion object {
        private val CONFIGURATION = Regex("""/config_\d+\.xml$""")

        /** The date and a number, such as 2026122401. */
        private val VERSION = Regex("""(?<!\d)20\d\d[01]\d[0-3]\d{3}(?!\d)""")
        private val FILE_TYPES = setOf("png", "jpg", "jpeg", "gif", "swf", "dat", "xml", "txt", "zip", "mp3")

        /** With another number, everything would be downloaded again. */
        private const val FORMAT = 0x47460001
        /** The file starts with two integers: [FORMAT] and the size of the fields. */
        private const val LENGTH_OFFSET = 2L * Int.SIZE_BYTES
        private const val NEW = "new"
        private const val OLD = "old"
        private const val BUFFER = 64 * 1024
        private const val MAX_SIZE = 1L shl 30
        private const val HOUR = 60 * 60 * 1000L

        /** The longest time in case that something changes without an update. */
        private const val WEEK = 7 * 24 * HOUR

        private const val HEX = "0123456789abcdef"

        private fun nameFor(url: String) = buildString(32) {
            for (byte in MessageDigest.getInstance("MD5").digest(url.toByteArray())) {
                val value = byte.toInt() and 255
                append(HEX[value shr 4])
                append(HEX[value and 15])
            }
        }
    }
}
