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
        val source = "昨天午饭花了三十八块五"
        val draft = draft(source)
        assertEquals(3850L, draft.cents)
        assertEquals(now.minusDays(1), draft.date)
        assertEquals("expense", draft.kind)
        assertEquals("food", draft.category)
        assertEquals("午饭", draft.note)
        assertEquals(source, draft.source)
    }

    @Test fun recognizesRefundAndIncome() {
        val refund = draft("昨天打车，平台退了十二块")
        assertEquals("refund", refund.kind)
        assertEquals(1200L, refund.cents)
        assertEquals("taxi", refund.category)
        assertEquals("打车", refund.note)
        val income = draft("今天收到兼职费八百元")
        assertEquals("income", income.kind)
        assertEquals(80_000L, income.cents)
        assertEquals("兼职 / 其他", income.fallbackCategory?.name)
        assertEquals("income", income.fallbackCategory?.type)
        assertEquals("兼职费", income.note)
    }

    @Test fun detectsMultipleEntriesAndAllowsAnExplicitSingleTotal() {
        val multiple = draft("午饭三十，奶茶十八")
        assertTrue(multiple.hasSeveralEntries)
        assertNull(multiple.cents)
        val subtotal = draft("两杯奶茶，每杯十八，一共三十六")
        assertFalse(subtotal.hasSeveralEntries)
        assertEquals(3600L, subtotal.cents)
        assertEquals("drink", subtotal.category)
        assertEquals("两杯奶茶", subtotal.note)
        assertTrue(draft("午饭三十，奶茶十八，一共四十八").hasSeveralEntries)
        assertNull(draft("两杯奶茶，每杯十八").cents)
    }

    @Test fun rejectsUnclearAmounts() {
        assertNull(draft("午饭花了三十八会我").cents)
        assertNull(draft("午饭一百二").cents)
        assertNull(draft("午饭负五元").cents)
    }

    @Test fun automaticallySavesOnlyUnambiguousLedgerEntries() {
        val ride = draft("今天叫滴滴用了二十八块五分").toEntry("voice-id")
        assertEquals(Entry("voice-id", now, "expense", 2805L, "taxi", "叫滴滴"), ride)
        assertEquals(1800L, draft("午饭十八").toEntry("voice-id")?.cents)
        assertEquals("transfer", draft("转账一百元").toEntry("voice-id")?.kind)
        val other = draft("手工制作花了二十元")
        assertEquals(other.fallbackCategory?.id, other.toEntry("voice-id")?.category)

        assertEquals(1800L, draft("十八块买了点零食").toEntry("voice-id")?.cents)
        for (text in listOf("", "坐高铁", "我今年三十", "午饭三十，奶茶十八", "今天没花二十元",
            "明天打车三十元", "2月30日午饭二十元", "午饭花了二十元吗？", "两杯奶茶，每杯十八", "买了三块蛋糕")) {
            assertNull(text, draft(text).toEntry("voice-id"))
        }
    }

    @Test fun recordsInsuranceWithOrWithoutTheCurrencyUnit() {
        val health = Category("health", "医疗健康", "expense", 1)
        val available = categories + health
        for (text in listOf("保险25.02", "保险25.02元", "保险二十五点零二")) {
            val result = VoiceDraftParser.parse(text, now, null, available)
            assertEquals(text, 2502L, result.toEntry("insurance")?.cents)
            assertEquals(text, "保险", result.note)
            assertEquals(text, "医疗健康 / 其他", result.fallbackCategory?.name)
        }

        val other = Category("health-other", "医疗健康 / 其他", "expense", 1)
        val insurance = Category("insurance", "医疗健康 / 保险", "expense", 1)
        assertEquals("health-other", VoiceDraftParser.parse("保险25.02", now, null, available + other).toEntry("entry")?.category)
        assertEquals("insurance", VoiceDraftParser.parse("保险25.02", now, null, available + insurance).toEntry("entry")?.category)
    }

    @Test fun fillsTheOtherSubcategoryWhenTheParentIsKnown() {
        val meals = draft("餐饮28.5元")
        assertEquals("餐饮", meals.parent)
        assertEquals("餐饮 / 其他", meals.fallbackCategory?.name)
        assertEquals(meals.fallbackCategory?.id, meals.category)
        assertEquals(2850L, meals.cents)
        assertEquals("交通 / 其他", draft("坐高铁花了一百元").fallbackCategory?.name)
        val taxi = draft("昨天打车去高铁站二十七块5")
        assertEquals("taxi", taxi.category)
        assertNull(taxi.fallbackCategory)
    }

    @Test fun distinguishesPublicTransportFromATaxiRideToTheStation() {
        val available = categories + Category("restored-bus", "交通 / 公共交通", "expense", 1)
        fun parse(text: String) = VoiceDraftParser.parse(text, now, null, available)
        for (mode in listOf("高铁", "动车", "火车", "地铁", "公交车")) {
            assertEquals(mode, "restored-bus", parse("坐${mode}花了二十元").category)
            assertEquals(mode, "taxi", parse("打车去${mode}站花了二十元").category)
        }
        assertEquals("restored-bus", parse("从高铁站坐地铁花了五元").category)
        assertEquals("交通 / 其他", draft("坐地铁花了五元").fallbackCategory?.name)
    }

    @Test fun parsesADidiRideWithExplicitFen() {
        val ride = draft("今天叫滴滴用了二十八块五分")
        assertEquals("expense", ride.kind)
        assertEquals(now, ride.date)
        assertEquals(2805L, ride.cents)
        assertEquals("taxi", ride.category)
        assertEquals("叫滴滴", ride.note)
        assertEquals(2850L, draft("今天叫滴滴用了二十八块五").cents)
    }

    @Test fun reusesTheOtherSubcategoryAndPreservesSpecificChildren() {
        val available = categories + listOf(
            Category("meals-other", "餐饮/其他", "expense", 1),
            Category("pet", "其他 / 宠物", "expense", 1),
        )
        fun parse(text: String) = VoiceDraftParser.parse(text, now, null, available)
        assertEquals("meals-other", parse("餐饮28.5元").category)
        assertEquals("food", parse("午饭28.5元").category)
        assertEquals("pet", parse("给宠物花了二十元").category)
    }

    @Test fun fillsBothLevelsWithOtherWhenTheParentIsUnknown() {
        val available = categories + listOf(
            Category("old-other", "其他支出", "expense", 1),
            Category("income-other", "其他 / 其他", "income", 1),
        )
        fun parse(text: String) = VoiceDraftParser.parse(text, now, null, available)
        val expense = parse("手工制作花了二十元")
        assertEquals("其他 / 其他", expense.fallbackCategory?.name)
        assertEquals("expense", expense.fallbackCategory?.type)
        assertEquals(expense.category, expense.withCategoryFallback(available).category)
        assertEquals("income-other", parse("收到一笔款二十元").category)
        val transfer = parse("转账100元")
        assertEquals("", transfer.category)
        assertNull(transfer.fallbackCategory)
    }

    @Test fun modelChoicesRequireEvidenceInTheText() {
        for (source in listOf("餐饮开销二十八块五", "坐高铁花了一百元", "手工制作花了二十元")) {
            assertTrue(source, VoiceDraftParser.categoryChoices(draft(source), categories).isEmpty())
        }
        val ambiguous = draft("午饭和打车一共花了二十元")
        assertEquals(setOf("food", "taxi"), VoiceDraftParser.categoryChoices(ambiguous, categories).map(Category::id).toSet())
    }

    @Test fun respectsCalendarFallbackAndExplicitDates() {
        val selected = now.minusDays(5)
        assertEquals(selected, draft("午饭十八块", selected).date)
        assertEquals(now, draft("午饭十八块").date)
        assertEquals(now.minusDays(1), draft("昨天午饭十八块", selected).date)
        assertEquals(LocalDate.of(2026, 11, 27), draft("上周五午饭十八块").date)
        assertEquals(LocalDate.of(2026, 11, 30), draft("11月30日午饭十八块").date)
    }

    @Test fun respectsExplicitJiaoAndFenInSpokenAmounts() {
        val cases = mapOf(
            "早餐花了三元五分" to 305L,
            "早餐花了三元零五分" to 305L,
            "早餐花了3元5角6分" to 356L,
            "早餐花了三块五" to 350L,
            "早餐花了五角" to 50L,
            "早餐花了五分" to 5L,
            "早餐花了3.5角" to 35L,
        )
        for ((text, cents) in cases) {
            val result = draft(text)
            assertEquals(text, cents, result.cents)
            assertEquals(text, "早餐", result.note)
        }
        assertNull(draft("等了三分").cents)
        assertNull(draft("早餐花了5.5分").cents)
    }

    @Test fun keepsProductModelNumbersInTheNote() {
        val withoutPrice = draft("买了 iPhone 15")
        assertNull(withoutPrice.cents)
        assertEquals("iPhone 15", withoutPrice.note)
        assertFalse(withoutPrice.hasSeveralEntries)
        assertEquals("型号15", draft("买了型号15").note)
        val withPrice = draft("买了 iPhone 15，花了 4999 元")
        assertEquals(499900L, withPrice.cents)
        assertEquals("iPhone 15", withPrice.note)
        val shortEntry = draft("午饭 18")
        assertEquals(1800L, shortEntry.cents)
        assertEquals("午饭", shortEntry.note)
    }

    @Test fun keepsTheActivityWithoutTheHeadingOrPaymentDetails() {
        val source = "交通：今天乘坐市区有轨电车，花了6.73元。"
        val transit = categories + Category("bus", "交通 / 公共交通", "expense", 1)
        assertEquals("乘坐市区有轨电车", VoiceDraftParser.parse(source, now, null, transit).note)
        assertEquals("在 Blue Bottle 咖啡", draft("今天在 Blue Bottle 咖啡，刷卡付了20元").note)
        assertEquals("维修 MacBook", draft("今天维修 MacBook，最后花了人民币20元.").note)
        assertEquals("买面包", draft("今天花了四块钱买面包").note)
        assertEquals("", draft("今天花了十八元").note)
    }
}
