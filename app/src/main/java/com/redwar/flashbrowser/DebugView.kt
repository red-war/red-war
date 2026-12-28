package com.redwar.flashbrowser

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Typeface
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.AttributeSet
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.CheckedTextView
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.graphics.withTranslation
import androidx.core.text.inSpans
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.widget.doAfterTextChanged
import com.redwar.core.ElementInfo
import com.redwar.core.Question
import com.redwar.flashbrowser.databinding.DebugViewBinding
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Tells what the [VirtualMouse] points at, in front of the game, and helps to find a selector for it.
 *
 * At first, a small panel follows the mouse. Once the user has picked an element, a larger one lists everything that a selector
 * could ask for, and shows what the current one finds. Touches go through all of this, except for the panels.
 */
class DebugView(context: Context, attrs: AttributeSet) : FrameLayout(context, attrs) {
    /** Something to draw a frame around, in pixels of the game's surface. */
    private class Mark(val rect: List<Int>, val label: String?, val isReachable: Boolean = true)

    /** An entry in the list of what a selector can ask for. Levels count from the element to the outside. */
    private class Row(val level: Int, val text: String, val isCondition: Boolean)

    lateinit var game: GameView
    lateinit var mouse: VirtualMouse

    private val binding = DebugViewBinding.inflate(LayoutInflater.from(context), this)
    private val keyboard = context.getSystemService(InputMethodManager::class.java)
    private val clipboard = context.getSystemService(ClipboardManager::class.java)
    private val density = resources.displayMetrics.density

    /** Reads what the game answers, which can be long. */
    private val reader = Executors.newSingleThreadExecutor()
    private var isWaiting = false

    /** Where the mouse was when the game was last asked about it, and when that was. */
    private var askedPlace = PointF()
    private var askedAt = 0L

    private var marks = emptyList<Mark>()
    private val linePaint = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = 2 * density
    }
    private val labelBackground = Paint()
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11 * density
        typeface = Typeface.DEFAULT_BOLD
    }

    /** What the mouse points at, along with the answer that this is from. */
    private var pointedAt: ElementInfo? = null
    private var answer = ""

    /** What the user has picked, and which of its two lists of objects is shown. */
    private var picked: ElementInfo? = null
    private var levels = emptyList<ElementInfo.Level>()
    private val rows = mutableListOf<Row>()

    /** What the selector consists of, unless the user has written it. */
    private val checked = linkedSetOf<Row>()
    private var isWritten = false
    private var isComposing = false

    /** Where a click gets to the first thing that the selector finds. */
    private var clickPoint: Pair<Float, Float>? = null

    var isActive = false
        set(value) {
            if (field == value) return
            field = value
            isVisible = value
            removeCallbacks(update)
            isWaiting = false
            if (value) post(update) else unpick()
        }

    private val update = object : Runnable {
        override fun run() {
            postDelayed(this, if (picked == null) POINTING_INTERVAL else SEARCH_INTERVAL)
            if (!isWaiting) ask()
        }
    }

    private val adapter = object : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getViewTypeCount() = 2
        override fun getItemViewType(position: Int) = if (rows[position].isCondition) 1 else 0
        override fun areAllItemsEnabled() = false
        override fun isEnabled(position: Int) = rows[position].isCondition

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = rows[position]
            val layout = if (row.isCondition) R.layout.debug_condition else R.layout.debug_level
            val view = convertView ?: LayoutInflater.from(parent.context).inflate(layout, parent, false)
            (view as TextView).text = row.text
            (view as? CheckedTextView)?.isChecked = row in checked
            return view
        }
    }

    init {
        setWillNotDraw(false)
        binding.run {
            pickButton.setOnClickListener { pointedAt?.let(::pick) }
            backButton.setOnClickListener { unpick() }
            copyButton.setOnClickListener { copy(selector.text) }
            clickButton.setOnClickListener { clickPoint?.let { (x, y) -> game.click(x, y) } ?: toast("没有可以点击的匹配元素") }
            otherSideButton.setOnClickListener { setSide(if (pickedSide == Gravity.LEFT) Gravity.RIGHT else Gravity.LEFT) }
            allDataButton.setOnClickListener { showAllData() }
            otherPlaceButton.setOnClickListener {
                picked?.run { showLevels(if (levels === target) picture else target) }
                // It can have parts that aren't in this list
                isWritten = selector.text.isNotEmpty()
            }
            conditions.adapter = adapter
            conditions.setOnItemClickListener { _, _, position, _ -> use(rows[position]) }
            selector.doAfterTextChanged { if (!isComposing) onWritten() }
            // With a type for several lines, keyboards have a key for a new one in place of that for being done
            selector.setHorizontallyScrolling(false)
            selector.maxLines = MAX_LINES
            selector.setOnEditorActionListener { _, _, _ ->
                stopTyping()
                true
            }
        }
    }

    private fun ask() {
        val player = game.player
        if (player == null || !game.isVisible) {
            binding.pointingPanel.isVisible = false
            return showMarks(emptyList())
        }
        if (picked == null) {
            val position = mouse.positionIn(game)
            val now = SystemClock.elapsedRealtime()
            // The game has to stop for each answer, which takes a phone about as long as half a frame
            if (position == askedPlace && now - askedAt < RESTING_INTERVAL) return
            askedPlace = position
            askedAt = now
            read(player.ask(Question.At(position.x, position.y)), { answer -> answer to ElementInfo.parse(answer) }) { (answer, element) ->
                if (picked == null) showPointedAt(answer, element)
            }
        } else {
            val selector = binding.selector.text.toString()
            read(player.find(selector), { JSONTokener(it).nextValue() }) { found ->
                // The user can have changed it in the meantime
                if (picked != null && selector == binding.selector.text.toString()) showFound(found)
            }
        }
    }

    /** Passes on what the game answers once it has been made sense of. */
    private fun <T> read(answer: CompletableFuture<String?>, parse: (String) -> T, show: (T) -> Unit) {
        isWaiting = true
        answer.thenAcceptAsync({ text ->
            val result = try {
                text?.let(parse)
            } catch (e: JSONException) {
                Log.e("DebugView", "Can't read what the game says", e)
                null
            }
            post {
                isWaiting = false
                if (isActive) result?.let(show)
            }
        }, reader)
    }

    private fun showPointedAt(answer: String, element: ElementInfo?) {
        this.answer = answer
        pointedAt = element
        binding.pointingPanel.isVisible = element != null
        if (element == null) return showMarks(emptyList())
        showMarks(listOf(Mark(element.rect, null)))
        binding.pointingText.text = SpannableStringBuilder().apply {
            inSpans(StyleSpan(Typeface.BOLD), ForegroundColorSpan(TITLE_COLOR)) { append(element.title) }
            element.facts.forEach { (name, value) -> append("\n").inSpans(ForegroundColorSpan(NAME_COLOR)) { append("$name ") }.append(value) }
            append("\n")
            inSpans(ForegroundColorSpan(SELECTOR_COLOR)) { append(element.selector) }
            append(if (element.number == 1) "\n唯一" else "\n共 ${element.number} 个，靠顺序选中第 ${element.position} 个，游戏更新后可能变")
        }
        // The panel would hide what the mouse gets close to
        val x = mouse.positionIn(this).x
        val edge = binding.pointingPanel.width + PANEL_DISTANCE * density
        val isOnLeft = (binding.pointingPanel.layoutParams as LayoutParams).gravity and Gravity.HORIZONTAL_GRAVITY_MASK == Gravity.LEFT
        if (isOnLeft && x < edge) setSide(binding.pointingPanel, Gravity.RIGHT)
        if (!isOnLeft && x > width - edge) setSide(binding.pointingPanel, Gravity.LEFT)
    }

    private var pickedSide = Gravity.RIGHT

    private fun setSide(side: Int) {
        pickedSide = side
        setSide(binding.pickedPanel, side)
    }

    private fun setSide(panel: View, side: Int) = panel.updateLayoutParams<LayoutParams> { gravity = Gravity.TOP or side }

    /** Keeps this element, and lists what can be used to select it. */
    private fun pick(element: ElementInfo) {
        picked = element
        binding.pointingPanel.isVisible = false
        binding.pickedPanel.isVisible = true
        val center = element.rect.let { (left, _, width, _) -> left + width / 2 }
        setSide(if (center + game.x < width / 2) Gravity.RIGHT else Gravity.LEFT)
        binding.pickedTitle.text = SpannableStringBuilder().apply {
            inSpans(StyleSpan(Typeface.BOLD), ForegroundColorSpan(TITLE_COLOR)) { append(element.title) }
            val facts = element.facts.joinToString("  ") { (name, value) -> "$name $value" }
            if (facts.isNotEmpty()) append("\n").append(facts)
        }
        showLevels(element.main)
        setSelector(element.selector)
        checkParts(element.selector)
    }

    private fun unpick() {
        if (picked == null) return
        stopTyping()
        picked = null
        levels = emptyList()
        clickPoint = null
        binding.pickedPanel.isVisible = false
        showMarks(emptyList())
        if (isActive) restart()
    }

    /** Asks again right away. */
    private fun restart() {
        isWaiting = false
        askedAt = 0
        removeCallbacks(update)
        post(update)
    }

    private fun showLevels(shown: List<ElementInfo.Level>) {
        levels = shown
        val picked = picked ?: return
        binding.otherPlaceButton.isVisible = picked.target.isNotEmpty() && picked.picture.isNotEmpty() &&
            picked.target.first().title != picked.picture.first().title
        binding.otherPlaceButton.text = if (shown === picked.target) "画面" else "目标"
        rows.clear()
        checked.clear()
        shown.forEachIndexed { i, level ->
            val details = listOfNotNull(
                level.events.takeIf { it.isNotEmpty() }?.joinToString(prefix = "事件 "),
                level.state.takeIf { it.isNotEmpty() }?.joinToString(prefix = "状态 "),
            )
            val place = if (i == 0) "元素本身" else "外面第 $i 层"
            rows += Row(i, (listOf("$place  ${level.title}") + details).joinToString("\n"), isCondition = false)
            level.conditions.mapTo(rows) { Row(i, it, isCondition = true) }
        }
        adapter.notifyDataSetChanged()
        binding.conditions.setSelection(0)
    }

    /** Checks the conditions that a selector consists of. If there's something else in it, it's like one that the user has written. */
    private fun checkParts(selector: String) {
        var level = 0
        for (part in selector.replace(PLACE, "").split(" ").reversed()) {
            val row = rows.firstOrNull { it.isCondition && it.text == part && it.level >= level }
            if (row == null) {
                checked.clear()
                isWritten = true
                break
            }
            checked += row
            level = row.level + 1
        }
        adapter.notifyDataSetChanged()
    }

    private fun onWritten() {
        isWritten = binding.selector.text.isNotEmpty()
        checked.clear()
        adapter.notifyDataSetChanged()
        search()
    }

    /** Has the selector ask for this or not. If the user has written it, this is added where they are. */
    private fun use(row: Row) {
        if (isWritten) {
            binding.selector.run { text.replace(selectionStart, selectionEnd, row.text) }
            return
        }
        if (!checked.remove(row)) checked += row
        adapter.notifyDataSetChanged()
        val levels = checked.groupBy { it.level }.toSortedMap(reverseOrder())
        // The name of a class in Flash has nothing in front of it, so it has to come first
        setSelector(levels.values.joinToString(" ") { level -> level.map { it.text }.sortedBy { it[0] in "#.[" }.joinToString("") })
    }

    private fun setSelector(selector: String) {
        isWritten = false
        isComposing = true
        binding.selector.setText(selector)
        binding.selector.setSelection(selector.length)
        isComposing = false
        search()
    }

    private fun search() {
        clickPoint = null
        binding.found.text = ""
        restart()
    }

    /** Takes an array of what was found, or a string with the part of the selector from a mistake on. */
    private fun showFound(found: Any) {
        val elements = (found as? JSONArray)?.run { List(length()) { getJSONObject(it) } }
        val points = elements?.map { it.optJSONArray("point") }
        clickPoint = points?.firstNotNullOfOrNull { it }?.let { it.getDouble(0).toFloat() to it.getDouble(1).toFloat() }
        val reachable = points?.count { it != null } ?: 0
        binding.found.setTextColor(if (elements.isNullOrEmpty()) ERROR_COLOR else Color.WHITE)
        binding.found.text = when {
            elements == null && (found as String).isBlank() -> "选择器不完整"
            elements == null -> "从“$found”开始看不懂"
            elements.isEmpty() -> "没有匹配的元素"
            elements.size == 1 -> "唯一，" + if (reachable == 1) "可以点击" else "被挡住或在屏幕外"
            else -> "匹配 ${elements.size} 个，其中 $reachable 个可以点击"
        }
        showMarks(elements.orEmpty().take(MAX_MARKS).mapIndexed { i, element ->
            val rect = element.getJSONArray("rect")
            Mark(List(4) { rect.getInt(it) }, "${i + 1}".takeIf { elements!!.size > 1 }, points!![i] != null)
        })
    }

    private fun showMarks(marks: List<Mark>) {
        if (marks.isEmpty() && this.marks.isEmpty()) return
        this.marks = marks
        invalidate()
    }

    // The panels are drawn after this, and have to stay where they are
    override fun onDraw(canvas: Canvas) = canvas.withTranslation(game.x - x, game.y - y) {
        for (mark in marks) {
            val (left, top, width, height) = mark.rect.map(Int::toFloat)
            linePaint.color = if (picked == null) POINTED_COLOR else if (mark.isReachable) FOUND_COLOR else UNREACHABLE_COLOR
            drawRect(left, top, left + width, top + height, linePaint)
            val label = mark.label ?: continue
            val room = labelPaint.measureText(label) + 6 * density
            drawRect(left, top, left + room, top + 16 * density, labelBackground.apply { color = linePaint.color })
            drawText(label, left + 3 * density, top + 12 * density, labelPaint)
        }
    }

    @SuppressLint("SetTextI18n")
    private fun showAllData() {
        val name = if (levels === picked?.target) "target" else "picture"
        val data = JSONObject(answer).getJSONArray(name).toString(2)
        val text = TextView(context).apply {
            this.text = data
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextIsSelectable(true)
            setPadding(20 * density.toInt(), 12 * density.toInt(), 20 * density.toInt(), 0)
        }
        AlertDialog.Builder(context)
            .setView(android.widget.ScrollView(context).apply { addView(text) })
            .setPositiveButton("复制") { _, _ -> copy(data) }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun copy(text: CharSequence) {
        clipboard.setPrimaryClip(ClipData.newPlainText(null, text.toString()))
        toast("已复制")
    }

    private fun toast(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()

    private fun stopTyping() {
        keyboard.hideSoftInputFromWindow(windowToken, 0)
        binding.selector.clearFocus()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        reader.shutdown()
    }

    private companion object {
        const val POINTING_INTERVAL = 150L
        const val RESTING_INTERVAL = 600L
        const val SEARCH_INTERVAL = 500L
        const val MAX_MARKS = 100
        const val MAX_LINES = 3

        /** What a selector ends with if it only fits because of the order of things. */
        val PLACE = Regex(":nth\\(\\d+\\)$")

        /** How close the mouse has to get to the small panel for that to change sides, in dp. */
        const val PANEL_DISTANCE = 40

        const val TITLE_COLOR = 0xFFFFD54F.toInt()
        const val NAME_COLOR = 0xFFB0BEC5.toInt()
        const val SELECTOR_COLOR = 0xFF80D8FF.toInt()
        const val ERROR_COLOR = 0xFFFF8A80.toInt()
        const val POINTED_COLOR = 0xFF00E676.toInt()
        const val FOUND_COLOR = 0xFFFF9100.toInt()
        const val UNREACHABLE_COLOR = 0xFF90A4AE.toInt()
    }
}
