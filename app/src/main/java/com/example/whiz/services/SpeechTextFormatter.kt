package com.example.whiz.services

import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableBody
import org.commonmark.ext.gfm.tables.TableHead
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.node.Block
import org.commonmark.node.Code
import org.commonmark.node.Document
import org.commonmark.node.Emphasis
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.LinkReferenceDefinition
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.Text
import org.commonmark.node.ThematicBreak
import org.commonmark.parser.Parser

/**
 * Turns a markdown reply into the plain words the text-to-speech engine should say.
 *
 * The reply is parsed with the same CommonMark parser the chat bubble renders with
 * (MarkdownText), and only the words are taken from the tree, so anything that renders as
 * formatting on screen is silent when spoken. A short clean-up pass then handles what is not
 * markdown but still reads badly aloud: web addresses, leftover marker characters, underscores.
 */
object SpeechTextFormatter {

    /** Spoken in place of a fenced code block, which is unintelligible read aloud. */
    const val CODE_BLOCK_PLACEHOLDER = "Code block, see the screen."

    private val parser: Parser = Parser.builder()
        .extensions(listOf(TablesExtension.create(), StrikethroughExtension.create()))
        .build()

    private val TASK_BOX = Regex("^\\[[ xX]]\\s+")
    private val HTML_LINE_BREAK = Regex("<br\\s*/?>", RegexOption.IGNORE_CASE)
    private val TABLE_DELIMITER_ROW = Regex("\\|?\\s*:?-{2,}:?\\s*(\\|\\s*:?-{2,}:?\\s*)*\\|?")
    private val URL = Regex("https?://[^\\s<>\"']+")
    private val URL_TRAILING_PUNCTUATION = Regex("[.,;:!?)\\]]+$")
    private val DISPLAY_MATH = Regex("\\$\\$([^$]+?)\\$\\$")
    // Pandoc's rule for $inline math$, which leaves prices such as "$5 and $10" alone.
    private val INLINE_MATH = Regex("\\$(?=[^\\s$])([^$\\n]*?[^\\s$])\\$(?!\\d)")
    private val TIMES_BETWEEN_DIGITS = Regex("(\\d)[ \\t]*\\*[ \\t]*(?=\\d)")
    private val TIMES_BETWEEN_SPACES = Regex("[ \\t]\\*(?=[ \\t])")
    private val TILDE_RUN = Regex("~{2,}")
    private val UNDERSCORE_INSIDE_WORD = Regex("(?<=[\\p{L}\\p{N}])_+(?=[\\p{L}\\p{N}])")
    private val SPACES = Regex("[ \\t]+")
    private val BLANK_LINES = Regex("\\n{3,}")

    fun toSpeech(markdown: String): String = cleanUp(block(parser.parse(markdown)))

    private fun children(node: Node): Sequence<Node> =
        generateSequence(node.firstChild) { it.next }

    private fun block(node: Node): String = when (node) {
        is Document -> joinBlocks(node, "\n\n")
        is Paragraph, is Heading -> inline(node)
        is FencedCodeBlock -> CODE_BLOCK_PLACEHOLDER
        // Not replaced like a fenced block: ordinary text that happens to be indented four
        // spaces parses as one of these, and it must still be spoken.
        is IndentedCodeBlock -> node.literal.trim()
        is ThematicBreak, is HtmlBlock, is LinkReferenceDefinition -> ""
        is OrderedList -> orderedList(node)
        is ListItem -> joinBlocks(node, "\n").replace(TASK_BOX, "")
        is TableBlock -> table(node)
        is Block -> joinBlocks(node, "\n")
        else -> inline(node)
    }

    private fun joinBlocks(parent: Node, separator: String): String =
        children(parent).map { block(it).trim() }.filter { it.isNotEmpty() }.joinToString(separator)

    /**
     * List numbers are not spoken. The exception is a "list" of one item that does not start
     * at 1, which is really a sentence opening with a number ("2026. That was a good year.").
     */
    private fun orderedList(list: OrderedList): String {
        val items = children(list).map { block(it).trim() }.filter { it.isNotEmpty() }.toList()
        val start = list.markerStartNumber
        return if (items.size == 1 && start != null && start != 1) {
            "$start. ${items[0]}"
        } else {
            items.joinToString("\n")
        }
    }

    /** One spoken line per row, each cell introduced by its column header. */
    private fun table(table: TableBlock): String {
        fun rows(section: Node): List<List<String>> =
            children(section).map { row -> children(row).map { inline(it).trim() }.toList() }.toList()

        val headers = children(table).filterIsInstance<TableHead>().flatMap { rows(it) }
            .firstOrNull().orEmpty()
        val bodyRows = children(table).filterIsInstance<TableBody>().flatMap { rows(it) }.toList()
        if (bodyRows.isEmpty()) return headers.filter { it.isNotEmpty() }.joinToString(", ")

        return bodyRows.map { cells ->
            val spoken = cells.mapIndexedNotNull { index, cell ->
                val header = headers.getOrNull(index).orEmpty()
                when {
                    cell.isEmpty() -> null
                    header.isEmpty() -> cell
                    else -> "$header: $cell"
                }
            }.joinToString(", ")
            if (spoken.isEmpty() || spoken.last() in ".!?") spoken else "$spoken."
        }.filter { it.isNotEmpty() }.joinToString("\n")
    }

    private fun inline(parent: Node): String {
        val out = StringBuilder()
        for (child in children(parent)) {
            when (child) {
                is Text -> out.append(child.literal)
                is Code -> out.append(child.literal)
                is SoftLineBreak, is HardLineBreak -> out.append('\n')
                is HtmlInline -> if (HTML_LINE_BREAK.matches(child.literal)) out.append('\n')
                is Emphasis ->
                    if (isMultiplication(child)) {
                        out.append(" times ").append(inline(child)).append(" times ")
                    } else {
                        out.append(inline(child))
                    }
                else -> out.append(inline(child))
            }
        }
        return out.toString()
    }

    /** "2*3*4" parses as an italic 3 between a 2 and a 4; it is arithmetic, not emphasis. */
    private fun isMultiplication(emphasis: Emphasis): Boolean {
        if (emphasis.openingDelimiter != "*") return false
        val before = (emphasis.previous as? Text)?.literal?.lastOrNull()
        val after = (emphasis.next as? Text)?.literal?.firstOrNull()
        val inside = inline(emphasis)
        return before?.isDigit() == true && after?.isDigit() == true &&
            inside.firstOrNull()?.isDigit() == true && inside.last().isDigit()
    }

    private fun cleanUp(text: String): String {
        var result = text.lines()
            .filterNot { '|' in it && TABLE_DELIMITER_ROW.matches(it.trim()) }
            .joinToString("\n") { speakPipeRow(it) }
        result = URL.replace(result) { speakUrl(it.value) }
        result = DISPLAY_MATH.replace(result) { it.groupValues[1] }
        result = INLINE_MATH.replace(result) { it.groupValues[1] }
        result = TIMES_BETWEEN_DIGITS.replace(result) { "${it.groupValues[1]} times " }
        result = TIMES_BETWEEN_SPACES.replace(result, " times")
        // Whatever marker characters are left were never formatting (an unclosed "**", an
        // escaped "\*"); the engine would pronounce them by name.
        result = result.replace("*", "").replace("`", "")
        result = TILDE_RUN.replace(result, "")
        result = UNDERSCORE_INSIDE_WORD.replace(result, " ")
        result = result.replace("_", "")
        result = SPACES.replace(result, " ")
        result = result.lines().joinToString("\n") { it.trim() }
        result = BLANK_LINES.replace(result, "\n\n")
        return result.trim()
    }

    /** A pipe-delimited line that did not parse as a table: speak the cells, not the pipes. */
    private fun speakPipeRow(line: String): String {
        val trimmed = line.trim()
        if (!trimmed.startsWith("|")) return line
        return trimmed.split("|").map { it.trim() }.filter { it.isNotEmpty() }.joinToString(", ")
    }

    /** A web address is spoken as its site name; the rest is noise read aloud. */
    private fun speakUrl(url: String): String {
        val trailing = URL_TRAILING_PUNCTUATION.find(url)?.value.orEmpty()
        val host = url.substringAfter("://").takeWhile { it !in "/?#:" }.removePrefix("www.")
        return host.trimEnd('.', ',', ';', '!', ')', ']') + trailing
    }
}
