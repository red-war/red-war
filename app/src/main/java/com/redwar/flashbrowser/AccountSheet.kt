package com.redwar.flashbrowser

import android.app.AlertDialog
import android.content.Context
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import com.redwar.core.Account
import com.redwar.core.Accounts
import com.redwar.core.Login
import com.redwar.flashbrowser.SheetViews.Companion.addBelow
import com.redwar.flashbrowser.SheetViews.Companion.addWide
import com.redwar.flashbrowser.SheetViews.Companion.shortenTo
import com.redwar.flashbrowser.databinding.AccountSheetBinding

/** The player's logins, each with the servers that they play on. A tap on one of those opens it, in place of the one that is open. */
class AccountSheet(context: Context, attrs: AttributeSet) : SideSheet(context, attrs) {
    private val binding = AccountSheetBinding.inflate(LayoutInflater.from(context), this)
    override val scrim get() = binding.scrim
    override val sheet get() = binding.sheet
    override val maxWidth = 344
    private val dialogs = FlowDialogs(context)

    lateinit var accounts: Accounts
    lateinit var onOpen: (Account) -> Unit

    /** Has the player log in, either again or as somebody else. */
    lateinit var onLogIn: (Login?) -> Unit
    lateinit var onRemove: (Login) -> Unit
    lateinit var openMenu: () -> Unit

    /** The one that is open, if there is any. */
    lateinit var findOpen: () -> Account?

    init {
        binding.run {
            back.setOnClickListener { goBack() }
            dismiss.setOnClickListener { close() }
            actions.addWide(views.button("登录另一个 QQ", R.drawable.sheet_add, R.color.drawer_teal) { leaveFor { onLogIn(null) } })
        }
    }

    /** With [isInPlace], it takes the place of the main menu. */
    fun open(fromLeft: Boolean, isInPlace: Boolean) {
        if (isOpen) return
        refresh()
        binding.scroll.scrollTo(0, 0)
        slideIn(fromLeft, isInPlace)
        if (isInPlace) turn(isForward = true)
    }

    fun goBack() = leaveFor(openMenu)

    private fun leaveFor(action: () -> Unit) {
        close(animate = false)
        action()
    }

    private fun refresh(): Unit = binding.content.run {
        removeAllViews()
        if (accounts.logins.isEmpty()) addBelow(views.hint("还没有登录过。登录一次之后，QQ 和玩过的区都会列在这里，点一下就能进。").apply { setPadding(views.dp(6), views.dp(14), 0, 0) })
        for (login in accounts.logins) {
            addBelow(headOf(login), views.dp(6))
            for (account in accounts.of(login)) addBelow(rowFor(account))
            addBelow(views.link("添加区服", R.drawable.sheet_add) { addServer(login) }.apply { setPadding(views.dp(29), 0, 0, 0) })
        }
    }

    private fun headOf(login: Login): View = views.row().apply {
        minimumHeight = views.rowHeight
        setPadding(views.dp(4), 0, 0, 0)
        addView(views.symbol(R.drawable.drawer_account, R.color.drawer_gold, 16))
        addWide(views.text(login.name, 13, R.color.drawer_gold, isBold = true).shortenTo(1), views.dp(8))
        if (login.hasToLogIn) addView(views.link("重新登录", tint = R.color.drawer_danger) { leaveFor { onLogIn(login) } })
        addMore(login.name, listOf(
            "重新登录" to { leaveFor { onLogIn(login) } },
            "改名" to {
                dialogs.prompt("改名", login.name) {
                    accounts.rename(login, it)
                    refresh()
                }
            },
            "删除" to {
                val message = "将删除“${login.name}”的登录状态和它的区服列表。游戏里的角色不受影响，重新登录就能再玩。"
                dialogs.confirm("删除账号", message, "删除") {
                    onRemove(login)
                    refresh()
                }
            },
        ))
    }

    private fun rowFor(account: Account): View = views.row().apply {
        val isPlayed = account === findOpen()
        minimumHeight = views.rowHeight
        background = views.ripple(if (isPlayed) views.faint(R.color.drawer_teal, 0x1C) else 0)
        setPadding(views.dp(29), 0, 0, 0)
        val title = account.name.ifEmpty { account.serverName }
        val about = listOfNotNull(account.serverName.takeIf { account.name.isNotEmpty() }, account.level?.let { "$it 级" }).joinToString("　")
        addView(views.text(title, 14, isBold = isPlayed).shortenTo(1))
        addWide(views.text(about, 12, R.color.drawer_muted).shortenTo(1), views.dp(10))
        if (isPlayed) addView(views.tag("正在玩", R.color.drawer_teal))
        val rename: Pair<String, () -> Unit> = "改名" to {
            dialogs.prompt("改名", account.name, "例如：大号。不填就只显示几区") {
                accounts.change(account, it)
                refresh()
            }
        }
        val remove: Pair<String, () -> Unit> = "从列表里去掉" to {
            accounts.remove(account)
            refresh()
        }
        addMore(title, if (isPlayed) listOf(rename) else listOf(rename, remove))
        contentDescription = "$title，$about" + if (isPlayed) "，正在玩" else ""
        setOnClickListener { if (isPlayed) close() else leaveFor { onOpen(account) } }
    }

    private fun LinearLayout.addMore(title: String, items: List<Pair<String, () -> Unit>>) {
        val button: View = views.iconButton(R.drawable.sheet_more, "“$title”的更多操作") {
            AlertDialog.Builder(context).setTitle(title).setItems(items.map { it.first }.toTypedArray()) { _, index -> items[index].second() }.show()
        }
        addView(button)
    }

    private fun addServer(login: Login) = dialogs.prompt("添加区服", "", "几区，只写数字。没玩过的区会从头开始", isNumber = true) {
        accounts.add(login, requireNotNull(it.toIntOrNull()) { "请写数字，例如 36" })
        refresh()
    }
}
