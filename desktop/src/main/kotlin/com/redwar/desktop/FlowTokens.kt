package com.redwar.desktop

import org.fife.ui.rsyntaxtextarea.RSyntaxDocument
import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea
import org.fife.ui.rsyntaxtextarea.Token
import org.fife.ui.rsyntaxtextarea.TokenMakerBase
import org.fife.ui.rsyntaxtextarea.TokenTypes
import java.awt.Color
import javax.swing.text.Segment

/** Colors the text of a flow. What the editor has for YAML by itself only knows keys in Latin letters. */
class FlowTokens : TokenMakerBase() {
    override fun getTokenList(line: Segment, startType: Int, startOffset: Int): Token {
        resetTokenList()
        val text = line.toString()
        var done = 0
        fun add(end: Int, type: Int) {
            if (end > done) addToken(line, line.offset + done, line.offset + end - 1, type, startOffset + done)
            done = end
        }
        KEY.find(text)?.groups?.get(1)?.range?.let {
            add(it.first, PLAIN)
            add(it.last + 1, NAME)
        }
        for (part in PARTS.findAll(text, done)) {
            add(part.range.first, PLAIN)
            add(part.range.last + 1, when (part.value.first()) {
                '#' -> COMMENT
                '$' -> VARIABLE
                else -> QUOTED
            })
        }
        add(text.length, PLAIN)
        addNullToken()
        return firstToken
    }

    /** For the shortcut that switches lines off. */
    override fun getLineCommentStartAndEnd(languageIndex: Int): Array<String?> = arrayOf("# ", null)

    companion object {
        private const val PLAIN = TokenTypes.IDENTIFIER
        private const val NAME = TokenTypes.RESERVED_WORD
        private const val QUOTED = TokenTypes.LITERAL_STRING_DOUBLE_QUOTE
        private const val VARIABLE = TokenTypes.VARIABLE
        private const val COMMENT = TokenTypes.COMMENT_EOL

        /** What's before the colon at the beginning of a line, maybe within a list. */
        private val KEY = Regex("""^[ \-]*([^\s'"#\-][^:#'"]*)(?=:(\s|$))""")
        private val PARTS = Regex("""(?<=^|\s)#.*|'(?:[^']|'')*'|"(?:[^"\\]|\\.)*"|\$\{[^}]*\}""")

        fun applyTo(area: RSyntaxTextArea) {
            (area.document as RSyntaxDocument).setSyntaxStyle(FlowTokens())
            val scheme = area.syntaxScheme
            // The bold ones of the theme are made from a font without Chinese characters
            for (style in scheme.styles.filterNotNull()) style.font = null
            val colors = mapOf(PLAIN to Look.TEXT, NAME to Look.TEAL, QUOTED to Look.GOLD, VARIABLE to Look.VIOLET, COMMENT to Color(0x71859E))
            for ((type, color) in colors) scheme.getStyle(type).foreground = color
            area.revalidate()
        }
    }
}
