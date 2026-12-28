package com.redwar.flashbrowser

import android.annotation.SuppressLint
import android.content.Context
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.webkit.WebView
import androidx.core.content.edit

/**
 * Has web pages run with 64 bits.
 *
 * On many phones, WebView runs pages in a process with 32 bits, although the phone and its apps have 64. The game needs
 * more memory than such a process can have, so it would never finish loading.
 *
 * Pages can also run in the app's own process, as they always did before Android 8. A system service tells each WebView
 * which way to go, and Android has no official way to choose. So on these phones, this answers in place of the service.
 * If that isn't possible, pages run in the same process as without it.
 */
object PageProcess {
    private const val SERVICE = "webviewupdate"
    private const val QUESTION = "isMultiProcessEnabled"

    /** How many times in a row the app can end before a page has loaded, until this counts as the reason. */
    private const val MAX_FAILURES = 2
    private const val FAILURES = "failures_${BuildConfig.VERSION_CODE}"

    /** For the error report. */
    var description = "pages run in a process of their own"
        private set

    /** Has to be called before the app creates its first WebView. */
    fun choose(context: Context) {
        if (!Process.is64Bit() || !hasNarrowPages()) return
        val prefs = prefs(context)
        val failures = prefs.getInt(FAILURES, 0)
        description = when {
            failures >= MAX_FAILURES -> "pages have 32 bits, since the app crashed with 64"
            else -> try {
                prefs.edit(commit = true) { putInt(FAILURES, failures + 1) }
                replaceService()
                "pages run in the app's process, since they would have 32 bits otherwise"
            } catch (e: Exception) {
                "pages have 32 bits: $e"
            }
        }
        ErrorReport.note(description)
    }

    fun onPageLoaded(context: Context) = prefs(context).run {
        if (getInt(FAILURES, 0) in 1..<MAX_FAILURES) edit { remove(FAILURES) }
    }

    private fun prefs(context: Context) = context.getSharedPreferences("page_process", Context.MODE_PRIVATE)

    /** Whether the phone's WebView runs pages with 32 bits, going by where its native code is. */
    private fun hasNarrowPages() =
        WebView.getCurrentWebViewPackage()?.applicationInfo?.nativeLibraryDir?.endsWith("/arm") == true

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun replaceService() {
        val manager = Class.forName("android.os.ServiceManager")
        val service = manager.getMethod("getService", String::class.java).invoke(null, SERVICE) as IBinder
        val cache = manager.getDeclaredField("sCache").apply { isAccessible = true }.get(null)
        @Suppress("UNCHECKED_CAST")
        (cache as MutableMap<String, IBinder>)[SERVICE] = Substitute(service)
    }

    private class Substitute(private val service: IBinder) : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            // The codes of the service's methods depend on the version of Android, unlike their names.
            if (Throwable().stackTrace.none { it.methodName == QUESTION }) return service.transact(code, data, reply, flags)
            reply?.writeNoException()
            reply?.writeInt(0)
            return true
        }
    }
}
