package org.example.suiji

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class VoiceDraftTest {
    private val now = LocalDate.of(2026, 12, 2)
    private val categories = listOf(
        Category("meals", "餐饮", "expense", 1),
        Category("food", "餐饮 / 正餐", "expense", 1),
        Category("drink", "餐饮 / 奶茶咖啡", "expense", 1),
        Category("taxi", "交通 / 打车", "expense", 1),
        Category("parttime", "兼职", "income", 1),
    )

    private fun draft(text: String, selected: LocalDate? = null) =
        VoiceDraftParser.parse(text, now, selected, categories)

    @Test fun parsesSpokenMoneyWithDateAndCategory() {
        val draft = draft("昨天午饭花了三十八块五")
        assertEquals(3850L, draft.cents)
        assertEquals(now.minusDays(1), draft.date)
        assertEquals("expense", draft.kind)
        assertEquals("food", draft.category)
    }

    @Test fun recognizesRefundAndIncome() {
        val refund = draft("昨天打车，平台退了十二块")
        assertEquals("refund", refund.kind)
        assertEquals(1200L, refund.cents)
        assertEquals("taxi", refund.category)
        val income = draft("今天收到兼职费八百元")
        assertEquals("income", income.kind)
        assertEquals(80_000L, income.cents)
        assertEquals("parttime", income.category)
    }

    @Test fun detectsMultipleEntriesAndAllowsAnExplicitSingleTotal() {
        val multiple = draft("午饭三十，奶茶十八")
        assertTrue(multiple.hasSeveralEntries)
        assertNull(multiple.cents)
        val subtotal = draft("两杯奶茶，每杯十八，一共三十六")
        assertFalse(subtotal.hasSeveralEntries)
        assertEquals(3600L, subtotal.cents)
        assertEquals("drink", subtotal.category)
        assertTrue(draft("午饭三十，奶茶十八，一共四十八").hasSeveralEntries)
        assertNull(draft("两杯奶茶，每杯十八").cents)
    }

    @Test fun rejectsUnclearAmountsAndDoesNotSelectAGenericLeaf() {
        assertNull(draft("午饭花了三十八会我").cents)
        assertNull(draft("午饭一百二").cents)
        assertNull(draft("午饭负五元").cents)
        val category = draft("餐饮28.5元")
        assertEquals("", category.category)
        assertEquals("餐饮", category.parent)
        assertEquals(2850L, category.cents)
    }

    @Test fun respectsCalendarFallbackAndExplicitDates() {
        val selected = now.minusDays(5)
        assertEquals(selected, draft("午饭十八块", selected).date)
        assertEquals(now, draft("午饭十八块").date)
        assertEquals(now.minusDays(1), draft("昨天午饭十八块", selected).date)
        assertEquals(LocalDate.of(2026, 11, 27), draft("上周五午饭十八块").date)
        assertEquals(LocalDate.of(2026, 11, 30), draft("11月30日午饭十八块").date)
    }
}
