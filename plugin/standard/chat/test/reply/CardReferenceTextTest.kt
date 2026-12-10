package com.mindtravel.reduction.plugin.standard.chat.reply

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CardReferenceTextTest {
    private val screenshot = "已按要求在 personal 卡片「InSunday/智能调货」" +
        "（#card=16294234-15bb-3df8-b3aa-474cd6ce7cb2）末尾追加一节「经理提到的……"

    @Test fun aBareTargetDisappearsAndTheNameStays() {
        val shown = CardReferenceText.body(screenshot)
        assertFalse(shown.contains("#card="))
        assertFalse(shown.contains("16294234"))
        assertTrue(shown.contains("InSunday/智能调货"))

        val spoken = CardReferenceText.speech(screenshot)
        assertFalse(spoken.contains("#card="))
        assertFalse(spoken.contains("personal"))
        assertFalse(spoken.endsWith("…"))
        assertTrue(spoken.contains("智能调货"))
    }

    @Test fun aCanonicalLinkKeepsItsNameAndNeverItsTarget() {
        val text = "结果在[智能调货](#card=16294234-15bb-3df8-b3aa-474cd6ce7cb2)里。"
        assertEquals(text, CardReferenceText.body(text))
        assertEquals("结果在智能调货里。", CardReferenceText.speech(text))
    }

    @Test fun codeIsUntouchedInTheBodyAndDroppedFromSpeech() {
        val text = "说明 `#card=abc` 和\n```\n#card=inside\n```\n结束"
        assertTrue(CardReferenceText.body(text).contains("`#card=abc`"))
        assertTrue(CardReferenceText.body(text).contains("#card=inside"))
        assertFalse(CardReferenceText.speech(text).contains("#card="))
        assertFalse(CardReferenceText.speech(text).contains("```"))
    }

    @Test fun formulasMarkupAndTablesAreNotSpoken() {
        val text = "### 结果\n\n| 项 | 值 |\n|---|---|\n| a | 1 |\n\n公式 \$x^2\$ 和 `code`，**结论**是[链接](https://example.test)。"
        val spoken = CardReferenceText.speech(text)
        assertFalse(spoken.contains("$"))
        assertFalse(spoken.contains("|"))
        assertFalse(spoken.contains("http"))
        assertFalse(spoken.contains("**"))
        assertTrue(spoken.contains("链接"))
        assertTrue(spoken.contains("结论"))
    }

    @Test fun aTargetTypedInsideSquareBracketsStaysLiteralInTheBody() {
        assertEquals("普通文字 [#card=卡片]", CardReferenceText.body("普通文字 [#card=卡片]"))
    }

    @Test fun textWithoutACardTargetKeepsEveryByte() {
        for (text in listOf("一行\n", "两行\n\n", "无换行", "\n开头", "a\r\nb".replace("\r\n", "\n"), ""))
            assertEquals(text, CardReferenceText.body(text))
    }

    @Test fun textWithoutACardTargetKeepsCrlfTabsTrailingSpacesAndIndentation() {
        val cases = listOf(
            "第一行\r\n第二行\r\n",
            "a\r\nb\rc\n",
            "    leading = 1\r\n\r\n\t# tab indentation\r\n",
            "末尾保留双空格。  \r\n",
            "\ttab first\r\n尾随空格 \r\n"
        )
        for (text in cases) assertEquals(text, CardReferenceText.body(text))
    }

    @Test fun aTargetInTheMiddleOfACrlfDocumentChangesOnlyTheTargetSpan() {
        val text = "    leading = 1\r\n\r\n\t# tab indentation\r\n\r\n" +
            "正文（#card=abc）尾  \r\n\r\n末尾保留双空格。  \r\n"
        val expected = "    leading = 1\r\n\r\n\t# tab indentation\r\n\r\n" +
            "正文尾  \r\n\r\n末尾保留双空格。  \r\n"
        assertEquals(expected, CardReferenceText.body(text))
    }

    @Test fun aCanonicalLinkIsSpokenAsItsNameAndABareTargetSaysNothing() {
        assertEquals("名字", CardReferenceText.speech("[名字](#card=1)"))
        assertEquals("", CardReferenceText.speech("（#card=1）"))
    }
}
