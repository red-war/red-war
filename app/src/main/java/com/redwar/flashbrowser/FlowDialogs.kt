package com.redwar.flashbrowser

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.text.InputType
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
import android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.widget.doAfterTextChanged
import com.redwar.core.FlowText
import com.redwar.core.FlowYaml

/** What [AutomationView] asks the player for. */
@Suppress("DEPRECATION") // For windows with the usual borders, there's no other way to make room for the keyboard.
class FlowDialogs(private val context: Context) {
    private val clipboard = context.getSystemService(ClipboardManager::class.java)

    private fun dp(size: Int) = (size * context.resources.displayMetrics.density).toInt()

    fun message(text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()

    /** For something that's more than a few words. */
    fun explain(title: String, text: String, action: String? = null, onAction: () -> Unit = {}) {
        val builder = AlertDialog.Builder(context).setTitle(title).setMessage(text).setPositiveButton("知道了", null)
        if (action != null) builder.setNeutralButton(action) { _, _ -> onAction() }
        val dialog = builder.show()
        dialog.findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
    }

    fun confirm(title: String, message: String, action: String, onConfirm: () -> Unit) {
        AlertDialog.Builder(context).setTitle(title).setMessage(message)
            .setPositiveButton(action) { _, _ -> onConfirm() }.setNegativeButton("取消", null).show()
    }

    /** Stays open if the text can't be used, which is when the lambda throws an exception. */
    fun prompt(
        title: String, text: String, hint: String = "", isNumber: Boolean = false, isCode: Boolean = false, lines: Int = 1, onEnter: (String) -> Unit,
    ) {
        val input = EditText(context).apply {
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            val multiline = if (lines > 1) InputType.TYPE_TEXT_FLAG_MULTI_LINE else 0
            inputType = when {
                isNumber -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                isCode -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or multiline
                else -> InputType.TYPE_CLASS_TEXT or multiline
            }
            // Otherwise, the keyboard would cover the whole screen in this orientation
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
            minLines = lines
            maxLines = if (lines > 1) 9 else 3
            if (isCode) typeface = Typeface.MONOSPACE
            textSize = 15f
            this.hint = hint
            setText(text)
            setSelection(if (lines > 1) 0 else text.length)
        }
        val content = FrameLayout(context).apply {
            setPadding(dp(18), 0, dp(18), 0)
            addView(input)
        }
        val dialog = AlertDialog.Builder(context).setTitle(title).setView(content)
            .setPositiveButton("确定", null).setNegativeButton("取消", null).create()
        dialog.window!!.setSoftInputMode(SOFT_INPUT_STATE_ALWAYS_VISIBLE or SOFT_INPUT_ADJUST_RESIZE)
        dialog.show()
        input.requestFocus()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            try {
                onEnter(input.text.toString().trim())
                dialog.dismiss()
            } catch (e: Exception) {
                input.error = e.message
            }
        }
    }

    /** Shows a text along with the ways to get it to somebody else. */
    fun export(title: String, note: String, text: String, onSave: () -> Unit) {
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(6), dp(22), 0)
            if (note.isNotEmpty()) addView(TextView(context).apply {
                this.text = note
                textSize = 14f
                setPadding(0, 0, 0, dp(8))
            })
            addView(TextView(context).apply {
                this.text = text
                typeface = Typeface.MONOSPACE
                textSize = 11f
                setTextIsSelectable(true)
            })
        }
        AlertDialog.Builder(context).setTitle(title).setView(ScrollView(context).apply { addView(list) })
            .setPositiveButton("复制") { _, _ ->
                clipboard.setPrimaryClip(ClipData.newPlainText(title, text))
                message("已复制。对方在“运行流程”里点“创建流程”，选“导入”，粘贴就行")
            }
            .setNegativeButton("分享") { _, _ ->
                val message = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
                context.startActivity(Intent.createChooser(message, title))
            }
            .setNeutralButton("存成文件") { _, _ -> onSave() }
            .show()
    }

    /** Has the player paste the text of a flow, or choose a file with one instead. What they have copied is often there already. */
    fun import(onFile: () -> Unit, onText: (String) -> Unit) {
        fun paste() = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty().let(FlowText::clean)
        val input = codeField(paste().takeIf(FlowText::isLikely).orEmpty()).apply { hint = "把流程的文本粘贴到这里" }
        val button = showCode("导入流程", input, "导入", "选择文件" to onFile) {
            val isPasting = input.text.isBlank()
            val text = if (isPasting) paste() else FlowText.clean(input.text.toString())
            require(text.isNotEmpty()) { "还没有复制文字" }
            // A mistake is given by its line in this
            if (text != input.text.toString()) input.setText(text)
            if (!isPasting) onText(text)
            !isPasting
        }
        fun update() {
            button.text = if (input.text.isBlank()) "粘贴" else "导入"
        }
        input.doAfterTextChanged { update() }
        update()
    }

    /** Shows the text of a flow on the whole screen. A mistake is marked by its line. */
    fun edit(title: String, text: String, onSave: (String) -> Unit) {
        val input = codeField(text)
        showCode(title, input, "保存") {
            onSave(input.text.toString())
            true
        }
    }

    private fun codeField(text: String) = EditText(context).apply {
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
            setHorizontallyScrolling(true)
            typeface = Typeface.MONOSPACE
            textSize = 13f
            gravity = android.view.Gravity.TOP
            background = null
            // As much as there is
            minimumHeight = resources.displayMetrics.heightPixels
            setPadding(dp(18), dp(2), dp(18), dp(2))
            setText(text)
            setSelection(0)
        }

    /** The lambda returns whether it's done, or throws an exception about what's wrong with the text. Returns the button for that. */
    private fun showCode(title: String, input: EditText, action: String, other: Pair<String, () -> Unit>? = null, onAction: () -> Boolean): Button {
        val builder = AlertDialog.Builder(context).setTitle(title).setView(input).setPositiveButton(action, null).setNegativeButton("取消", null)
        other?.let { (name, onOther) -> builder.setNeutralButton(name) { _, _ -> onOther() } }
        val dialog = builder.create()
        dialog.window!!.setSoftInputMode(SOFT_INPUT_ADJUST_RESIZE)
        // A touch beside it would lose everything
        dialog.setCanceledOnTouchOutside(false)
        dialog.show()
        dialog.window!!.setLayout(MATCH_PARENT, MATCH_PARENT)
        val button = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        button.setOnClickListener {
            try {
                if (onAction()) dialog.dismiss()
            } catch (e: FlowYaml.Error) {
                message(e.message!!)
                val start = input.text.lineSequence().take(e.line - 1).sumOf { it.length + 1 }.coerceAtMost(input.length())
                val end = input.text.indexOf('\n', start).takeIf { it >= 0 } ?: input.length()
                input.requestFocus()
                input.setSelection(start, end)
            } catch (e: Exception) {
                message(e.message ?: "没有成功")
            }
        }
        return button
    }
}
