package com.redwar.flashbrowser

import android.view.View
import android.widget.LinearLayout
import androidx.core.content.edit
import com.redwar.core.Flow
import com.redwar.core.FlowLibrary
import com.redwar.core.FlowLibrary.Companion.BUILT_IN
import com.redwar.core.FlowLibrary.Companion.OTHERS
import com.redwar.core.FlowYaml
import com.redwar.flashbrowser.SheetViews.Companion.addBelow
import com.redwar.flashbrowser.SheetViews.Companion.addWide
import com.redwar.flashbrowser.SheetViews.Companion.shortenTo

/** Where everything begins that uses the game for the player. */
class HomePage(host: AutomationView) : SheetPage(host) {
    override val title = "自动化"

    override fun show(list: LinearLayout) {
        val harvest = card(R.drawable.drawer_harvest, R.color.drawer_teal, "一键收菜", "勾选要做的事，按顺序自动做完") { host.open(host.harvest) }
        val flows = card(R.drawable.drawer_flow, R.color.drawer_violet, "运行流程", "选一个流程来运行，也可以创建") { host.open(host.flows) }
        val clicker = card(R.drawable.drawer_clicker, R.color.drawer_blue, "连点器", "记下要点的位置，按顺序反复点", host::openClicker)
        list.addBelow(harvest, views.dp(6))
        list.addBelow(flows, views.dp(10))
        list.addBelow(clicker, views.dp(10))
    }

    private fun card(icon: Int, tint: Int, title: String, about: String, onClick: () -> Unit) = views.row().apply {
        background = views.ripple(views.color(R.color.drawer_raised), 12)
        setPadding(views.dp(14), views.dp(14), views.dp(12), views.dp(14))
        val badge = views.row(views.symbol(icon, tint, 24)).apply {
            background = views.shape(views.faint(tint), 11)
            setPadding(views.dp(10), 0, 0, 0)
        }
        addView(badge, views.dp(44), views.dp(44))
        val texts = views.column().apply {
            addView(views.text(title, 16, isBold = true))
            addBelow(views.text(about, 12, R.color.drawer_muted), views.dp(3))
        }
        addWide(texts, views.dp(12))
        addView(views.symbol(R.drawable.drawer_next, R.color.drawer_muted, 18))
        contentDescription = title
        setOnClickListener { onClick() }
    }
}

/** All of the flows in their groups, to choose the one to run or to change. There's also a way to create more of them. */
class LibraryPage(host: AutomationView) : SheetPage(host) {
    override val title = "运行流程"
    override val place = PLACE
    private val library = host.library

    /** The groups that only show their name. */
    private var folded: Set<String>
        get() = host.prefs.getStringSet("folded_groups", null).orEmpty()
        set(value) = host.prefs.edit { putStringSet("folded_groups", value) }

    override fun show(list: LinearLayout) {
        for (group in library.groups) {
            val names = library.namesIn(group)
            val isFolded = group in folded
            list.addBelow(headOf(group, names.size, isFolded), views.dp(4))
            if (isFolded) continue
            if (names.isEmpty()) list.addBelow(views.hint("还没有流程").apply { setPadding(views.dp(28), 0, 0, views.dp(6)) })
            for (name in names) list.addBelow(rowFor("$group/$name", name))
        }
    }

    override fun showActions(bar: LinearLayout) {
        val button = views.button("创建流程", R.drawable.sheet_add, R.color.drawer_teal) {}
        button.setOnClickListener { host.menu(it, "创建流程", waysTo(OTHERS) + ("新建分组　把流程分开放" to ::addGroup)) }
        bar.addWide(button, views.dp(3))
    }

    private fun waysTo(group: String): List<Pair<String, () -> Unit>> = listOf(
        "录制　在游戏里点一遍，自动记成步骤" to { record(group) },
        "空白流程　自己一步一步添加" to { create(group) },
        "导入　别人发来的文本或者文件" to { host.import() },
    )

    private fun headOf(group: String, count: Int, isFolded: Boolean) = views.row().apply {
        minimumHeight = views.rowHeight
        background = views.ripple()
        setPadding(views.dp(4), 0, 0, 0)
        addView(views.symbol(if (isFolded) R.drawable.drawer_next else R.drawable.sheet_open, R.color.drawer_gold, 15))
        addWide(views.text("$group　$count", 13, R.color.drawer_gold, isBold = true).shortenTo(1), views.dp(8))
        if (group != BUILT_IN) {
            val more = views.iconButton(R.drawable.sheet_more, "“$group”分组操作") {}
            more.setOnClickListener { host.menu(it, group, optionsOf(group)) }
            addView(more)
        }
        contentDescription = "$group，$count 个流程，${if (isFolded) "已收起" else "已展开"}"
        setOnClickListener {
            folded = if (isFolded) folded - group else folded + group
            host.refresh()
        }
    }

    private fun rowFor(path: String, name: String): View = views.row().apply {
        minimumHeight = views.rowHeight
        background = views.ripple()
        setPadding(views.dp(10), 0, views.dp(8), 0)
        addView(views.symbol(R.drawable.drawer_flow, R.color.drawer_violet, 16))
        addWide(views.text(name, 14).shortenTo(1), views.dp(10))
        if (library.isChanged(path)) addView(views.tag("已修改", R.color.drawer_gold))
        addView(views.symbol(R.drawable.drawer_next, R.color.drawer_muted, 15))
        contentDescription = name
        setOnClickListener { host.openFlow(path) }
    }

    private fun addGroup() = host.dialogs.prompt("新建分组", "", "分组的名字") {
        library.addGroup(it)
        host.refresh()
    }

    private fun optionsOf(group: String): List<Pair<String, () -> Unit>> = buildList {
        add("录制到这个分组" to { record(group) })
        add("在这个分组里新建空白流程" to { create(group) })
        if (group == OTHERS) return@buildList
        add("分组改名" to {
            host.dialogs.prompt("分组改名", group) {
                library.renameGroup(group, it)
                host.refresh()
            }
        })
        add("删除分组" to {
            val count = library.namesIn(group).size
            val rest = if (count == 0) "" else "里面的 $count 个流程会移到“$OTHERS”。"
            host.dialogs.confirm("删除分组", "将删除“$group”。$rest", "删除") {
                host.safely { library.deleteGroup(group) }
                host.refresh()
            }
        })
    }

    private fun create(group: String) = host.dialogs.prompt("空白流程", FlowLibrary.nameOf(library.freePath(group, "新流程")), "流程的名字") {
        require(FlowLibrary.isValid(it)) { "名称不能有 / \\ : * ? \" < > |，最多 40 个字" }
        val path = "$group/$it"
        require(path !in library) { "已经有同名的流程了" }
        library.save(path, FlowYaml.write(Flow()))
        host.openFlow(path)
    }

    /** What's recorded goes into the new flow right away, so it can be seen what there is of it. */
    private fun record(group: String) {
        val path = library.freePath(group, "录制的流程")
        host.safely {
            library.save(path, FlowYaml.write(Flow()))
            host.openFlow(path).record(isNew = true)
        }
    }

    companion object {
        const val PLACE = "flows"
    }
}
