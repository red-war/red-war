package com.redwar.flashbrowser

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PointF
import android.net.Uri
import android.os.Build
import android.util.AttributeSet
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import androidx.core.content.edit
import androidx.core.view.doOnNextLayout
import androidx.core.view.isVisible
import com.redwar.core.Action
import com.redwar.core.Clicker
import com.redwar.core.Flow
import com.redwar.core.FlowLibrary
import com.redwar.core.FlowProgram
import com.redwar.core.FlowRecorder
import com.redwar.core.FlowRunner
import com.redwar.core.FlowText
import com.redwar.core.FlowYaml
import com.redwar.core.Step
import com.redwar.flashbrowser.SheetViews.Companion.addWide
import com.redwar.flashbrowser.databinding.AutomationViewBinding
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONException

/** One of the things that the panel of an [AutomationView] can show. */
abstract class SheetPage(protected val host: AutomationView) {
    protected val views get() = host.views
    abstract val title: String
    open val note get() = ""

    /** Tells it apart from the others, so that it can be opened again the next time. */
    open val place get() = ""

    /** What else can be done, for a list. */
    open val options: List<Pair<String, () -> Unit>> get() = emptyList()

    /** Takes back the last change, if there was any. */
    open val undo: (() -> Unit)? get() = null

    /** How far it's scrolled, for when it's shown again. */
    var scroll = 0

    /** Fills the panel. This is called again whenever something has changed. */
    abstract fun show(list: LinearLayout)

    /** Fills the bar at the bottom. */
    open fun showActions(bar: LinearLayout) {}

    /** A flow that runs has got to this line of a file. */
    open fun onStep(flow: String, file: String, line: Int) {}

    /** It couldn't go on there. The file isn't known if it's about the game itself. */
    open fun onProblem(flow: String, text: String, file: String?, line: Int) {}
    open fun onEnd() {}
}

/**
 * The panel next to the game with everything about flows. It has a page to begin with, which leads to the presets to run with a tap and to
 * the library with all flows, and from there to a single flow. Each page has a way back to the one before, and the first one has a way back
 * to the main menu. Once the player has opened the panel, it stays there until they close it, whatever goes on in the game, and leaves the
 * rest of the screen to that. What there is to choose or to enter comes up in front of it, see [PopupLayer].
 */
class AutomationView(context: Context, attrs: AttributeSet) : SideSheet(context, attrs) {
    private enum class Mode { IDLE, RECORDING, PICKING, RUNNING, CAPTURING, CLICKING }

    lateinit var game: GameView
    lateinit var pickFile: () -> Unit
    lateinit var createFile: (String) -> Unit
    lateinit var isOnLeft: () -> Boolean
    lateinit var openMenu: () -> Unit

    /** The button for the menu, which can always be used. */
    lateinit var menuButton: View

    /** Called when flows begin to run, and when they have ended. Returns the size that the player has chosen for the game, in percent. */
    lateinit var onRun: () -> Int

    private val binding = AutomationViewBinding.inflate(LayoutInflater.from(context), this)
    override val scrim get() = binding.scrim
    override val sheet get() = binding.sheet
    override val isModal get() = false
    val popups get() = binding.popups

    val dialogs = FlowDialogs(context)
    val files = FlowFiles(context)
    val library by lazy { FlowLibrary.open(context.filesDir) }
    val prefs = context.getSharedPreferences("automation", Context.MODE_PRIVATE)

    private val home by lazy { HomePage(this) }
    private val clickerPage by lazy { ClickerPage(this) }
    private var clicker: Clicker? = null
    lateinit var canClick: () -> Boolean
    val harvest by lazy { HarvestPage(this) }
    val flows by lazy { LibraryPage(this) }

    /** The flows that have been open, along with what can be undone about them. */
    private val editors = mutableListOf<FlowPage>()

    /** The way to the page that is shown, which is the last one. */
    private val pages = ArrayDeque<SheetPage>()
    private val page get() = pages.lastOrNull()

    /** The pages that have something to tell about a run. */
    private val listeners get() = editors + harvest

    /** Whether the player wants everything to be at the left side of the screen, if they have ever said so. */
    var side: Boolean?
        get() = if ("left" in prefs) prefs.getBoolean("left", false) else null
        set(value) = prefs.edit { if (value == null) remove("left") else putBoolean("left", value) }

    /** The panel can only be there along with the game, but it comes back with the next one if the player hasn't closed it. */
    private var hasGame = false
    private val isWanted get() = prefs.getBoolean("open", false)

    /** Whether this is what the player had closed last, which makes it what they are most likely to open next. */
    var isNext = false

    private var mode = Mode.IDLE
    private var runner: FlowRunner? = null

    /** Whether the game had to get another size for the current run. */
    private var isResized = false

    /** What has happened in the current run, or the last one. It can be seen even if the panel is closed. */
    private val log = LogWindow(context, views)

    /** Changes with everything that begins, so that what comes later can tell whether it's still wanted. */
    private var generation = 0
    private var editor: FlowEditor? = null
    private var onOther: () -> Unit = {}
    private var exported = ""

    /** Whether something goes on in the game that has to be ended first. */
    val isBusy get() = mode != Mode.IDLE
    val isClicking get() = mode == Mode.CLICKING
    val isRunning get() = mode == Mode.RUNNING

    init {
        binding.run {
            back.setOnClickListener { goBack() }
            undo.setOnClickListener { page?.undo?.invoke() }
            more.setOnClickListener { button -> page?.let { menu(button, it.title, it.options) } }
            dismiss.setOnClickListener { dismiss() }
            side.setOnClickListener { changeSide() }
            finish.setOnClickListener { finish() }
            other.setOnClickListener { onOther() }
        }
        log.onStop = ::interrupt
        log.onMoved = { prefs.edit { putFloat("log_x", it.x).putFloat("log_y", it.y) } }
        addView(log, LayoutParams(views.dp(270), -2, Gravity.TOP or Gravity.LEFT).apply { views.dp(8).let { setMargins(it, it, it, it) } })
    }

    fun openClicker() {
        if (isBusy || !canClick()) return dialogs.message("请先进入游戏并结束当前操作")
        leave()
        pages.clear()
        pages += clickerPage
        if (isOpen) showPage(isForward = true) else show(isInPlace = true)
    }

    /** Opens the first page, which is where the main menu leads to. */
    fun openHome() {
        leave()
        pages.clear()
        home.scroll = 0
        pages += home
        if (isOpen) showPage(isForward = true) else show(isInPlace = true)
    }

    /** Opens the page that was there last, the way that it was. With [isInPlace], it takes the place of the main menu. */
    fun show(isInPlace: Boolean = false) {
        prefs.edit { putBoolean("open", true) }
        isNext = false
        if (isOpen) return
        if (pages.isEmpty()) findPages()
        refresh()
        slideIn(isOnLeft(), isInPlace)
        if (isInPlace) turn(isForward = true)
    }

    /** Finds the way to the page that was open when the app was last used. */
    private fun findPages() {
        pages += home
        val last = prefs.getString("page", null).orEmpty()
        if (last == ClickerPage.PLACE) {
            pages.clear()
            pages += clickerPage
            return
        }
        val isFlow = runCatching { '/' in last && last in library }.getOrDefault(false)
        if (last == HarvestPage.PLACE) pages += harvest
        if (last == LibraryPage.PLACE || isFlow) pages += flows
        if (isFlow) pages += pageOf(last)
    }

    private fun pageOf(path: String) = editors.find { it.editor.path == path } ?: FlowPage(this, FlowEditor(this, path)).also { editors += it }

    /** Opens a page from its beginning. */
    fun open(new: SheetPage) {
        leave()
        // It can also be further up the way
        pages -= new
        new.scroll = 0
        pages += new
        if (isOpen) showPage(isForward = true) else show()
    }

    /** Opens a flow. With a line, that's where to look first. It can also take the place of the one that is open. */
    fun openFlow(path: String, line: Int? = null, isInstead: Boolean = false): FlowEditor {
        val page = pageOf(path)
        if (line != null) page.editor.showTrouble(line, "问题在这里")
        if (isInstead && this.page is FlowPage) pages.removeLast()
        open(page)
        return page.editor
    }

    /** Goes to the page before, or to the main menu. */
    private fun goBack() {
        val left = page
        leave()
        // If nothing was recorded, the flow for that has already been left along with it
        if (page !== left) return
        if (pages.size < 2) return goToMenu()
        pages.removeLast()
        showPage(isForward = false)
    }

    /** What was begun on a page ends along with it, but a flow that runs goes on. */
    private fun leave() {
        popups.closeAll()
        if (page is ClickerPage) stopClicker() else if (mode == Mode.RECORDING || mode == Mode.PICKING) finish()
        if (isOpen) page?.scroll = binding.scroll.scrollY
    }

    private fun showPage(isForward: Boolean) {
        val new = page ?: return
        refresh()
        turn(isForward)
        binding.content.doOnNextLayout { binding.scroll.scrollTo(0, new.scroll) }
    }

    /** There's nothing to show about a flow that has been deleted. */
    fun onDeleted(path: String) {
        val last = page
        editors.removeAll { it.editor.path == path }
        pages.removeAll { it.place == path }
        if (isOpen) if (page === last) refresh() else showPage(isForward = false)
    }

    /** Has the main menu take the place of the panel. */
    private fun goToMenu() {
        prefs.edit { putBoolean("open", false) }
        isNext = false
        close(animate = false)
        openMenu()
    }

    /** Only the player does that. */
    private fun dismiss() {
        popups.closeAll()
        if (page is ClickerPage) stopClicker() else if (mode == Mode.RECORDING || mode == Mode.PICKING) finish()
        prefs.edit { putBoolean("open", false) }
        isNext = page !is ClickerPage
        close()
    }

    /** There's another game now, or none at all. What was going on in the last one has ended with it. */
    fun onGameChange(isThere: Boolean) {
        hasGame = isThere
        if (isThere) {
            if (isWanted && !isOpen) show()
            return
        }
        runner?.stop()
        runner = null
        clicker?.stop()
        clicker = null
        game.recorder = null
        log.isVisible = false
        switchTo(Mode.IDLE)
        close(animate = false)
    }

    override fun close(animate: Boolean) {
        stopClicker()
        mark.show(emptyList())
        super.close(animate)
    }

    /** Does what the back button is for, and returns whether there was something to do. */
    fun back(): Boolean {
        if (!isOpen) return false
        if (popups.back()) return true
        if (isBusy && !isRunning) finish() else goBack()
        return true
    }

    /** Stops what goes on in the game. */
    fun interrupt() {
        if (isBusy) finish()
    }

    /** The player leaves the app. A flow goes on without them, but nothing else does. */
    fun onLeave() {
        if (!isRunning) interrupt()
    }

    /** Shows everything again after something has changed. */
    fun refresh() {
        val page = page ?: return
        prefs.edit { putString("page", page.place) }
        binding.run {
            title.text = page.title
            note.text = page.note
            note.isVisible = page.note.isNotEmpty()
            undo.isVisible = page.undo != null
            more.isVisible = page.options.isNotEmpty()
            content.removeAllViews()
            actions.removeAllViews()
            page.show(content)
            if (isRunning) {
                actions.addWide(views.button("停止", tint = R.color.drawer_danger, onClick = ::interrupt))
            } else if (!isBusy) {
                // A recording has its own buttons, and needs the room
                page.showActions(actions)
            }
            actions.isVisible = actions.childCount > 0
        }
        popups.refresh()
        mark.show(emptyList())
        updateStatus()
    }

    fun popup(popup: SheetPopup, anchor: View? = null) = popups.open(popup, anchor)
    fun menu(anchor: View?, title: String, items: List<Pair<String, () -> Unit>>) = popups.open(MenuPopup(this, title, items), anchor)
    fun choose(anchor: View?, title: String, items: List<String>, onChoose: (Int) -> Unit) =
        menu(anchor, title, items.mapIndexed { index, item -> item to { onChoose(index) } })

    /** Has a step be dropped here to get rid of it, instead of the usual buttons. */
    fun showBin(isThere: Boolean, isReached: Boolean = false) = binding.actions.run {
        removeAllViews()
        if (!isThere) return@run refresh()
        isVisible = true
        val caption = if (isReached) "松手就删除" else "拖到这里删除"
        val label = views.button(caption, R.drawable.sheet_delete, R.color.drawer_danger, isMain = isReached) {}
        addView(label, LinearLayout.LayoutParams(0, -2, 1f))
    }
    val bin get() = binding.actions
    val body get() = binding.body
    val scroll get() = binding.scroll

    fun safely(action: () -> Unit) = try {
        action()
        true
    } catch (e: Exception) {
        dialogs.message(e.message ?: "没有成功")
        false
    }

    private fun finish() {
        when (mode) {
            Mode.RECORDING -> finishRecording()
            Mode.PICKING -> switchTo(Mode.IDLE)
            Mode.RUNNING -> runner?.stop()
            Mode.CLICKING -> clicker?.stop()
            Mode.CAPTURING -> {
                val id = generation
                val recorder = game.recorder ?: return
                game.recorder = null
                recorder.finish { if (generation == id) switchTo(Mode.IDLE) }
            }
            Mode.IDLE -> {}
        }
    }

    private fun switchTo(newMode: Mode) {
        if (mode == Mode.PICKING || newMode == Mode.PICKING) game.recorder = null
        generation++
        val wasRunning = isRunning
        mode = newMode
        if (isRunning != wasRunning) onRun().let { size -> if (isRunning) isResized = size != 100 }
        onVisibility(isOpen)
        if (isOpen) refresh()
    }

    private fun updateStatus() = binding.run {
        status.isVisible = isBusy && !isRunning
        other.isVisible = mode == Mode.RECORDING || mode == Mode.PICKING && other.text.isNotEmpty()
        step.isVisible = step.text.isNotEmpty()
        finish.text = when (mode) {
            Mode.CAPTURING, Mode.RECORDING -> "完成"
            Mode.CLICKING -> "停止"
            else -> "取消"
        }
        state.setTextColor(views.color(if (mode == Mode.RECORDING) R.color.drawer_danger else R.color.drawer_gold))
    }

    /** Leaving the tool also stops its picker. A normal flow can keep running with the panel closed. */
    fun stopClicker() {
        if (page !is ClickerPage || !isBusy) return
        clicker?.stop()
        clicker = null
        game.recorder = null
        switchTo(Mode.IDLE)
    }

    fun recordClicks(pointsOnly: Boolean, append: (FlowRecorder.Tap) -> String) {
        if (page !is ClickerPage || isBusy || !canClick()) return
        switchTo(Mode.CAPTURING)
        val id = generation
        binding.state.text = "正在录制"
        binding.step.text = "请按顺序点击游戏，录好后点完成"
        updateStatus()
        game.recorder = FlowRecorder(false, { post(it) }, pointsOnly) { tap ->
            if (id == generation) binding.step.text = append(tap)
        }
    }

    fun repeatClicks(targets: List<Clicker.Target>, interval: Int, rounds: Int, onEnd: (String?) -> Unit) {
        val player = game.player ?: return
        if (page !is ClickerPage || isBusy || !canClick()) return dialogs.message("当前无法连点")
        // Unlike a flow, the clicker must keep the layout and zoom that were used to pick the points.
        switchTo(Mode.CLICKING)
        val id = generation
        binding.state.text = "正在连点"
        binding.step.text = "正在检查目标"
        updateStatus()
        clicker = Clicker(player, targets, interval, rounds, { round, point ->
            post { if (id == generation) binding.step.text = "第 $round 轮 · 第 $point / ${targets.size} 点" }
        }, { reason ->
            post {
                if (id != generation) return@post
                clicker = null
                onEnd(reason)
                switchTo(Mode.IDLE)
            }
        }).also { it.start() }
    }

    /** Has the player show what to do. Everything that they tap on in the game becomes a step of the flow at once. */
    fun record(editor: FlowEditor) {
        if (isBusy) return
        if (game.player == null) return dialogs.message("请先进入游戏")
        popups.closeAll()
        this.editor = editor
        binding.other.text = "去掉上一步"
        onOther = {
            editor.dropRecorded()
            showRecorded("已去掉。游戏里已经点过的不会撤回")
        }
        switchTo(Mode.RECORDING)
        showRecorded("在游戏里点一遍要做的事，点一下记一步。拖动画面不会记")
        val id = generation
        game.recorder = FlowRecorder(pickOnly = false, post = { post(it) }) { tap ->
            if (id != generation) return@FlowRecorder
            val best = tap.choices.firstOrNull() ?: return@FlowRecorder showRecorded("刚才点的东西认不出来，没有记下。可以手动补上")
            // The next time, something on the ground can be outside of the screen
            val actions = if (tap.isOnMap) listOf(Action.CENTER, Action.CLICK) else listOf(Action.CLICK)
            editor.addRecorded(actions.map { action ->
                Step(action, mutableMapOf(action.word to best.selector)).apply { tap.name?.let(::nameAfter) }
            })
            // The player could know something better about it than its number
            val warning = if (best.rule.startsWith(":nth")) " ⚠ 只能按第几个来选，顺序变了会选错" else ""
            showRecorded(listOfNotNull(tap.name, best.selector).joinToString("　") + warning)
        }
    }

    @SuppressLint("SetTextI18n")
    private fun showRecorded(detail: String) {
        binding.state.text = "● 正在录制 · ${editor?.recordedCount ?: 0} 步"
        binding.step.text = detail
        updateStatus()
    }

    private fun finishRecording() {
        val recorder = game.recorder
        game.recorder = null
        val id = generation
        fun end() {
            if (id != generation) return
            switchTo(Mode.IDLE)
            editor?.endRecording()
        }
        recorder?.finish(::end) ?: end()
    }

    /**
     * Has the player tap on something in the game. Unless it [clicks], the game doesn't get to know about it. Everything else can still be
     * used, and moving the base doesn't count. [onManual] is for when they would rather write down what it is.
     */
    fun pick(prompt: String, clicks: Boolean = false, onManual: (() -> Unit)? = null, acceptsPoint: Boolean = false, onPicked: (FlowRecorder.Tap) -> Unit) {
        if (isClicking || mode == Mode.CAPTURING || isRunning) return
        if (game.player == null) return dialogs.message("请先进入游戏")
        binding.other.text = if (onManual == null) "" else "手动填写"
        onOther = {
            switchTo(Mode.IDLE)
            onManual?.invoke()
        }
        switchTo(Mode.PICKING)
        binding.state.text = prompt
        binding.step.text = if (clicks) "这一下会真的点到游戏里" else "只是指给我看，游戏不会有反应。可以先拖动画面"
        updateStatus()
        val id = generation
        game.recorder = FlowRecorder(pickOnly = !clicks, post = { post(it) }, pointsOnly = acceptsPoint) { tap ->
            if (id != generation) return@FlowRecorder
            if (tap.choices.isEmpty() && !(acceptsPoint && tap.point != null)) {
                binding.step.text = "认不出这个东西，请换个地方点"
            } else {
                switchTo(Mode.IDLE)
                onPicked(tap)
            }
        }
    }

    /** What was asked for isn't needed any more, for example because its popup has been closed. */
    fun cancelPicking() {
        if (mode == Mode.PICKING) switchTo(Mode.IDLE)
    }

    /** Finds what fits a selector at the moment. The lambda gets their number, or null if that isn't known. */
    fun locate(selector: String, showsPlaces: Boolean, onFound: (Int?) -> Unit) {
        val player = game.player ?: return onFound(null)
        val id = generation
        player.find(selector).whenComplete { answer, _ ->
            post {
                if (id != generation || !isOpen) return@post
                val found = try {
                    answer?.let(::JSONArray)
                } catch (_: JSONException) {
                    null
                }
                val count = found?.length()
                onFound(count)
                if (!showsPlaces) return@post
                val places = List(count ?: 0) { found!!.getJSONObject(it).getJSONArray("rect") }
                mark.show(places.map { place -> List(4) { place.getInt(it) } })
            }
        }
    }

    /** Has the player choose something from their bag. */
    val items = ItemChooser(this)

    /** Gets a flow ready to run, or tells what's wrong with it. The flow itself only has to be given if it's not in the library like this. */
    fun compile(path: String, flow: Flow? = null): FlowProgram? {
        val player = game.player ?: return null.also { dialogs.message("请先进入游戏") }
        return try {
            FlowProgram.compile(path, { if (flow != null && it == path) flow else library.load(it) }, player::selectorError)
        } catch (e: FlowProgram.Error) {
            dialogs.explain("流程有错", e.message!!, "去修改") {
                if (e.file in library) openFlow(e.file, e.line)
            }
            null
        }
    }

    /** With [isTrial], nothing is taken. */
    fun run(tasks: List<FlowRunner.Task>, isTrial: Boolean) {
        val player = game.player
        if (isRunning || page is ClickerPage || tasks.isEmpty() || player == null) return
        if (mode == Mode.RECORDING) finish()
        // It's where the panel isn't, unless the player has found another place for it
        val usual = if (isLeft) PointF(1f, 0.6f) else PointF(0f, 0.85f)
        log.position = PointF(prefs.getFloat("log_x", usual.x), prefs.getFloat("log_y", usual.y))
        log.begin()
        switchTo(Mode.RUNNING)
        if (isResized) log.add("画面先改成 100%，结束后恢复", R.color.drawer_muted)
        val id = generation
        var problems = 0
        var reason: String? = null
        var current = tasks.first().program.name
        val listener = object : FlowRunner.Listener {
            private fun show(change: () -> Unit) {
                post { if (id == generation) change() }
            }

            override fun onTask(number: Int) = show {
                current = tasks[number].program.name
                val name = FlowLibrary.nameOf(current)
                val progress = if (tasks.size > 1) " ${number + 1}/${tasks.size}" else ""
                log.showState((if (isTrial) "预览" else "执行") + "$progress　$name")
                if (tasks.size > 1) log.add(name, R.color.drawer_teal, isHeading = true)
                listeners.forEach { it.onStep(current, current, 0) }
            }

            override fun onStep(order: FlowProgram.Order) {
                val title = order.title
                // With a single flow, it's about how that works
                val isWorthNoting = tasks.size == 1 && order.action.canFail
                if (DetailLog.isRecording) DetailLog.note(order.logStep)
                show {
                    log.showStep(title)
                    if (isWorthNoting) log.add("› $title", R.color.drawer_muted)
                    listeners.forEach { it.onStep(current, order.file, order.step.line) }
                }
            }

            override fun onCondition(order: FlowProgram.Order, matched: Boolean) {
                if (DetailLog.isRecording) DetailLog.note("condition: ${order.file}:${order.step.line} = $matched")
            }

            override fun onNote(text: String) = show { log.add(text) }

            override fun onReason(text: String) = show { reason = text }

            override fun onProblem(text: String, file: String?, line: Int) = show {
                problems++
                log.add(text, R.color.drawer_danger)
                listeners.forEach { it.onProblem(current, text, file, line) }
            }

            override fun onFound(rect: List<Int>) = show { mark.show(listOf(rect)) }

            override fun onEnd(message: String?) = show {
                runner = null
                val failed = if (problems > 0 && tasks.size > 1) " · $problems 项没做成" else ""
                log.end(when {
                    message != null -> "已停止"
                    tasks.size == 1 && problems > 0 -> "没有做完"
                    tasks.size == 1 && reason != null -> (if (isTrial) "预览结束：" else "已结束：") + reason
                    isTrial -> "预览结束，没有领取$failed"
                    else -> "已完成$failed"
                })
                listeners.forEach { it.onEnd() }
                switchTo(Mode.IDLE)
            }
        }
        runner = FlowRunner(player, tasks, isTrial, if (isResized) LAYOUT_TIME else 0, ErrorReport::note, listener).also { it.start() }
    }

    /** What has happened so far, for tests. */
    val report get() = log.report

    /** The names of the flows that somebody with this one needs as well. */
    private fun callsOf(flow: Flow) = flow.allSteps.filter { it.action == Action.CALL }.mapNotNull { it.text() }.distinct()

    /** Has the player get a flow from somebody else. */
    fun import() = dialogs.import(pickFile) { text ->
        val (name, flow) = FlowText.read(text)
        adopt(name ?: "导入的流程", flow)
    }

    /** A flow from elsewhere is only shown, not run. */
    private fun adopt(name: String, flow: Flow) {
        val path = library.freePath(FlowLibrary.OTHERS, name)
        library.save(path, FlowYaml.write(flow))
        openFlow(path, isInstead = true)
        val missing = callsOf(flow).filterNot { runCatching { it in library }.getOrDefault(false) }
        if (missing.isEmpty()) return dialogs.message("已导入到“${FlowLibrary.OTHERS}”。运行前请看一下它会做什么")
        dialogs.explain("还缺少流程", "“${FlowLibrary.nameOf(path)}”已经导入，但它要调用的这些还没有，请让对方也发过来：\n" + missing.joinToString("\n") { "· $it" })
    }

    /** Reading a file from another app can take a while. */
    fun readFrom(uri: Uri) {
        thread(name = "flow-import") {
            val result = runCatching { files.import(uri) { library.load("${FlowLibrary.BUILT_IN}/$it") } }
            post { safely { result.getOrThrow().let { (name, flow) -> adopt(name, flow) } } }
        }
    }

    /** Has the player send a flow to somebody else. */
    fun export(path: String, text: String) {
        val name = FlowLibrary.nameOf(path)
        val others = try {
            callsOf(FlowYaml.read(text)).filter { !library.isBuiltIn(it) || library.isChanged(it) }
        } catch (_: FlowYaml.Error) {
            emptyList()
        }
        val note = if (others.isEmpty()) "" else "它还会调用 ${others.joinToString("、", transform = FlowLibrary::nameOf)}，对方也需要这些流程。"
        dialogs.export("导出“$name”", note, FlowText.pack(name, text)) { saveFile(name, text) }
    }

    private fun saveFile(name: String, text: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            exported = text
            return createFile(name + FlowLibrary.EXTENSION)
        }
        thread(name = "flow-export") {
            val result = runCatching { files.download(name + FlowLibrary.EXTENSION, text) }
            post { safely { dialogs.message("已导出到 ${result.getOrThrow()}") } }
        }
    }

    fun writeTo(uri: Uri) {
        val text = exported
        thread(name = "flow-export") {
            val result = runCatching { files.export(uri, text) }
            post { safely { result.getOrThrow().also { dialogs.message("已导出") } } }
        }
    }

    /** What the player does would get in the way of a flow, so it doesn't get to the game in the meantime. */
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (super.onTouchEvent(event)) return true
        val (left, top) = IntArray(2).also(menuButton::getLocationOnScreen)
        val isOnButton = menuButton.isVisible && event.rawX.toInt() - left in 0..menuButton.width && event.rawY.toInt() - top in 0..menuButton.height
        return (isRunning || isClicking) && !isOnButton
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        generation++
        runner?.stop()
        clicker?.stop()
        clicker = null
        game.recorder = null
    }

    /** Frames things in the game. */
    private inner class Mark : View(context) {
        private var places = emptyList<List<Int>>()
        private val paint = Paint().apply {
            style = Paint.Style.STROKE
            color = 0xFF00E676.toInt()
            strokeWidth = views.dp(2).toFloat()
        }
        private val clear = Runnable { show(emptyList()) }

        fun show(places: List<List<Int>>) {
            this.places = places
            invalidate()
            removeCallbacks(clear)
            if (places.isNotEmpty()) postDelayed(clear, 5_000)
        }

        override fun onDraw(canvas: Canvas) {
            if (places.isEmpty()) return
            val own = IntArray(2).also(::getLocationInWindow)
            val other = IntArray(2).also(game::getLocationInWindow)
            canvas.translate((other[0] - own[0]).toFloat(), (other[1] - own[1]).toFloat())
            for ((left, top, width, height) in places) {
                canvas.drawRect(left.toFloat(), top.toFloat(), (left + width).toFloat(), (top + height).toFloat(), paint)
            }
        }
    }

    private val mark = Mark().also { addView(it, 1, LayoutParams(-1, -1)) }

    private companion object {
        /** How long the game takes to lay itself out again, in milliseconds. */
        const val LAYOUT_TIME = 2_000L
    }
}
