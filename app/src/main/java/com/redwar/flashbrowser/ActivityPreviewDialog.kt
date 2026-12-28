package com.redwar.flashbrowser

import android.app.AlertDialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import androidx.core.view.isVisible
import com.redwar.core.ActivityPreview
import com.redwar.flashbrowser.SheetViews.Companion.addBelow
import com.redwar.flashbrowser.SheetViews.Companion.addWide
import java.io.IOException
import kotlin.concurrent.thread

/** The public calendar doesn't need a game or a login. The heading stays in sight as the events scroll past. */
class ActivityPreviewDialog(context: Context) : AlertDialog(context) {
    private val views = SheetViews(context)
    private val main = Handler(Looper.getMainLooper())
    private val version = views.tag("", R.color.drawer_teal)
    private val body = views.column()
    private var request: ActivityPreview? = null

    init {
        setView(views.column().apply {
            setBackgroundResource(R.color.drawer_surface)
            setPadding(views.dp(16), views.dp(6), views.dp(16), views.dp(12))
            addBelow(views.row().apply {
                addWide(views.text(context.getString(R.string.activity_preview), 16, isBold = true))
                addView(version)
                addView(views.iconButton(R.drawable.drawer_close, "关闭活动预告") { dismiss() })
            })
            addView(views.line())
            addBelow(body, views.dp(6))
        })
        setCanceledOnTouchOutside(true)
    }

    override fun onStart() {
        super.onStart()
        load()
    }

    override fun onStop() {
        request?.cancel()
        request = null
        super.onStop()
    }

    private fun load() {
        val query = ActivityPreview()
        request = query
        version.isVisible = false
        body.removeAllViews()
        val status = views.text("正在加载活动预告…", 13, R.color.drawer_muted).apply { minHeight = views.rowHeight }
        body.addBelow(status)
        thread(name = "activity-preview") {
            val result = runCatching {
                query.load { text -> main.post { if (request === query) status.text = text } }
            }
            main.post {
                if (request !== query) return@post
                request = null
                result.fold(::showEvents) { error ->
                    status.text = (error as? IOException)?.message ?: "获取活动预告失败，请稍后重试"
                    body.addBelow(views.button("重试", R.drawable.drawer_refresh, R.color.drawer_teal, onClick = ::load))
                }
            }
        }
    }

    private fun showEvents(result: ActivityPreview.Result) {
        version.text = result.version
        version.isVisible = true
        body.removeAllViews()
        if (result.events.isEmpty()) return body.addBelow(views.text("暂无即将开始的活动", 13, R.color.drawer_muted))
        body.addBelow(ListView(context).apply {
            divider = views.shape(views.color(R.color.drawer_line), 0)
            dividerHeight = views.dp(1)
            adapter = object : BaseAdapter() {
                override fun getCount() = result.events.size
                override fun getItem(position: Int) = result.events[position]
                override fun getItemId(position: Int) = position.toLong()
                override fun areAllItemsEnabled() = false
                override fun isEnabled(position: Int) = false
                override fun getView(position: Int, convertView: View?, parent: ViewGroup) =
                    (convertView as? EventRow ?: EventRow()).apply { show(getItem(position)) }
            }
        })
    }

    private inner class EventRow : LinearLayout(context) {
        private val name = views.text("", 14, isBold = true)
        private val start = views.text("", 12, R.color.drawer_muted)
        private val end = views.text("", 12, R.color.drawer_muted)

        init {
            orientation = VERTICAL
            setPadding(0, views.dp(8), 0, views.dp(8))
            addBelow(name)
            addBelow(views.chips(listOf(start, end)), views.dp(4))
        }

        fun show(event: ActivityPreview.Event) {
            name.text = event.name
            start.text = "开始时间　${event.start}"
            end.text = "结束时间　${event.end}"
        }
    }
}
