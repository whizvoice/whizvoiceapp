package com.example.whiz.services

import com.example.whiz.services.SpeechTextFormatter.CODE_BLOCK_PLACEHOLDER
import com.example.whiz.services.SpeechTextFormatter.toSpeech
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * What the text-to-speech engine is handed for a markdown reply: the words, with no markup
 * characters left for it to pronounce ("asterisk", "underscore", "vertical bar").
 */
class SpeechTextFormatterTest {

    @Test
    fun plainTextIsUnchanged() {
        assertEquals("Sure, it's 5 o'clock.", toSpeech("Sure, it's 5 o'clock."))
    }

    @Test
    fun emptyTextStaysEmpty() {
        assertEquals("", toSpeech(""))
    }

    @Test
    fun inlineStylingMarkersAreDropped() {
        assertEquals(
            "bold, italic, also bold, also italic, gone and code",
            toSpeech("**bold**, *italic*, __also bold__, _also italic_, ~~gone~~ and `code`")
        )
    }

    @Test
    fun boldAndItalicTogetherAreDropped() {
        assertEquals("both", toSpeech("***both***"))
    }

    @Test
    fun boldThatWrapsAcrossLinesIsDropped() {
        assertEquals("Bold that\nwraps lines", toSpeech("**Bold that\nwraps lines**"))
    }

    @Test
    fun underscoreItalicsNextToPunctuationAreDropped() {
        assertEquals(
            "I really, truly mean it (honest).",
            toSpeech("I _really_, truly mean it (_honest_).")
        )
    }

    @Test
    fun unclosedBoldLeavesNoAsterisks() {
        assertEquals("Note: be careful", toSpeech("**Note: be careful"))
    }

    @Test
    fun escapedMarkersAreNotSpoken() {
        assertEquals("literal and this.", toSpeech("\\*literal\\* and \\_this\\_."))
    }

    @Test
    fun starBulletsContainingItalicsLeaveNoAsterisks() {
        assertEquals(
            "first important point\nsecond",
            toSpeech("* first *important* point\n* second")
        )
    }

    @Test
    fun nestedListItemsAreSpokenOnePerLine() {
        assertEquals("a\nb c", toSpeech("- a\n  - b **c**"))
    }

    @Test
    fun orderedListNumbersAreDropped() {
        assertEquals("one\ntwo", toSpeech("1. one\n2. two"))
    }

    @Test
    fun sentenceStartingWithNumberAndPeriodKeepsTheNumber() {
        assertEquals("2026. That was a good year.", toSpeech("2026. That was a good year."))
    }

    @Test
    fun taskListBoxesAreDropped() {
        assertEquals("buy milk\ndone", toSpeech("- [ ] buy milk\n- [x] done"))
    }

    @Test
    fun headersAndHorizontalRulesAreDropped() {
        assertEquals(
            "Header\n\ntext\n\nmore",
            toSpeech("### Header\n\ntext\n\n---\n\nmore")
        )
    }

    @Test
    fun nestedBlockquoteMarkersAreDropped() {
        assertEquals("nested quote", toSpeech("> > nested quote"))
    }

    @Test
    fun labelFollowedByKeyValueLinesKeepsItsLineBreaks() {
        assertEquals(
            "Phone A\nprice: \$5\nsize: big",
            toSpeech("**Phone A**\nprice: \$5\nsize: big")
        )
    }

    @Test
    fun spacedMultiplicationIsSpokenAsTimes() {
        assertEquals("2 times 3 times 4 = 24", toSpeech("2 * 3 * 4 = 24"))
    }

    @Test
    fun unspacedMultiplicationIsSpokenAsTimes() {
        assertEquals("2 times 3 times 4 = 24", toSpeech("2*3*4 = 24"))
    }

    @Test
    fun linkIsSpokenAsItsText() {
        assertEquals(
            "See Foo now",
            toSpeech("See [Foo](https://en.wikipedia.org/wiki/Foo_(bar)) now")
        )
    }

    @Test
    fun imageIsSpokenAsItsAltText() {
        assertEquals("a cat", toSpeech("![a cat](http://example.com/cat.png)"))
    }

    @Test
    fun bareUrlIsSpokenAsItsSiteName() {
        assertEquals(
            "Check example.com.",
            toSpeech("Check https://www.example.com/a_b?x=1.")
        )
    }

    @Test
    fun angleBracketUrlIsSpokenAsItsSiteName() {
        assertEquals("Go to example.com now", toSpeech("Go to <https://example.com/x> now"))
    }

    @Test
    fun fencedCodeBlockIsReplacedByAShortNotice() {
        assertEquals(
            "Run this:\n\n$CODE_BLOCK_PLACEHOLDER\n\nDone.",
            toSpeech("Run this:\n\n```c++\nint x;\n```\n\nDone.")
        )
    }

    @Test
    fun snakeCaseNamesAreSpokenAsSeparateWords() {
        assertEquals(
            "Use agent set volume now",
            toSpeech("Use `agent_set_volume` now")
        )
    }

    @Test
    fun tableIsSpokenRowByRowUsingItsHeaders() {
        assertEquals(
            "Name: A, Price: \$5.\nName: B, Price: \$7.",
            toSpeech("| Name | Price |\n|---|---|\n| A | \$5 |\n| B | \$7 |")
        )
    }

    @Test
    fun pipeRowsWithoutATableHeaderLeaveNoPipes() {
        assertEquals("a, b\nc, d", toSpeech("| a | b |\n| c | d |"))
    }

    @Test
    fun mathDollarDelimitersAreDropped() {
        assertEquals("The area is x^2 here", toSpeech("The area is \$x^2\$ here"))
    }

    @Test
    fun dollarPricesAreKept() {
        assertEquals("Between \$5 and \$10", toSpeech("Between \$5 and \$10"))
    }

    @Test
    fun htmlLineBreakBecomesALineBreak() {
        assertEquals("line one\nline two", toSpeech("line one<br>line two"))
    }
}
