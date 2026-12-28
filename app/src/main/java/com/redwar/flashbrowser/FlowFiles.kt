package com.redwar.flashbrowser

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.annotation.RequiresApi
import com.redwar.core.Flow
import com.redwar.core.FlowText
import java.io.File
import java.io.IOException

/** Exchanges flows with other apps, as files. An imported flow is only shown, and never run on its own. See [FlowText] for messages. */
class FlowFiles(private val context: Context) {
    /** Returns the flow with its name, which is that of the file unless its text has another one. */
    fun import(uri: Uri, builtIn: (String) -> Flow?): Pair<String, Flow> {
        val resolver = context.contentResolver
        val text = FlowText.decode(resolver.openInputStream(uri) ?: throw IOException("打不开这个文件"))
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: "导入的流程"
        return FlowText.adopt(name, text, builtIn)
    }

    fun export(uri: Uri, text: String) {
        val out = context.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("写不了这个文件")
        out.use { it.write(text.toByteArray()) }
    }

    /**
     * Saves a file where the player finds it, and returns that place. Some of the system's file pickers only allow reading a file that
     * they have just created, so this doesn't use them.
     */
    @RequiresApi(Build.VERSION_CODES.Q)
    fun download(name: String, text: String) = download(name) { export(it, text) }

    @RequiresApi(Build.VERSION_CODES.Q)
    fun download(file: File) = download(file.name) { uri ->
        val out = context.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("写不了这个文件")
        out.use { file.inputStream().use { input -> input.copyTo(out) } }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun download(name: String, save: (Uri) -> Unit): String {
        val resolver = context.contentResolver
        val folder = "${Environment.DIRECTORY_DOWNLOADS}/红警大战"
        val info = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
            put(MediaStore.Downloads.RELATIVE_PATH, folder)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, info) ?: throw IOException("无法创建文件")
        try {
            save(uri)
            info.clear()
            info.put(MediaStore.Downloads.IS_PENDING, 0)
            if (resolver.update(uri, info, null, null) != 1) throw IOException("导出没有完成")
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        val actual = resolver.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
        return "$folder/${actual ?: name}"
    }
}
