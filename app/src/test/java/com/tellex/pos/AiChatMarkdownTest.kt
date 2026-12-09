package com.tellex.pos

import androidx.compose.ui.text.font.FontWeight
import com.tellex.pos.ui.ai.markdown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The chat shows model text as plain styled text: no links, no HTML, tables flattened. */
class AiChatMarkdownTest {
    @Test fun boldBulletsTablesAndUnclosedMarks() {
        val a = markdown("Sales were **₹1,200.00** today.\n- Dal: 12\n* Roti: 40\n| Item | Qty |\n|---|---|\n| Dal | 12 |\n**unclosed and `x")
        assertEquals("Sales were ₹1,200.00 today.\n•  Dal: 12\n•  Roti: 40\nItem   Qty\nDal   12\n**unclosed and `x", a.text)
        val bold = a.spanStyles.single { it.item.fontWeight == FontWeight.SemiBold }
        assertEquals("₹1,200.00", a.text.substring(bold.start, bold.end))
    }

    @Test fun markupIsNeverInterpreted() {
        val a = markdown("<script>alert(1)</script> [link](https://x.y) ## not heading")
        assertEquals("<script>alert(1)</script> [link](https://x.y) ## not heading", a.text)
        assertTrue(markdown("## Summary").text == "Summary")
        assertEquals("", markdown("").text)
    }
}
