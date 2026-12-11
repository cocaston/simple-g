package org.example.suiji

import kotlinx.coroutines.runBlocking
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

    @Test fun classifiesSpokenHealthInsuranceUsingExistingCategories() {
        val health = Category("health", "医疗健康", "expense", 1)
        val other = Category("health-other", "医疗健康 / 其他", "expense", 1)
        val insurance = Category("insurance", "医疗健康 / 保险", "expense", 1)
        val criticalIllness = Category("critical", "医疗健康 / 重疾险", "expense", 1)
        for (text in listOf("重疾险25.02", "重疾险25.02元", "重疾险二十五点零二")) {
            val result = VoiceDraftParser.parse(text, now, null, categories + health)
            assertEquals(text, 2502L, result.toEntry("entry")?.cents)
            assertEquals(text, "重疾险", result.note)
            assertEquals(text, "医疗健康 / 其他", result.fallbackCategory?.name)
        }
        assertEquals("health-other",
            VoiceDraftParser.parse("重大疾病险25.02元", now, null, categories + other).toEntry("entry")?.category)
        assertEquals("insurance",
            VoiceDraftParser.parse("重疾险25.02元", now, null, categories + insurance).toEntry("entry")?.category)
        assertEquals("critical",
            VoiceDraftParser.parse("重疾险25.02元", now, null, categories + insurance + criticalIllness).toEntry("entry")?.category)
        assertEquals("其他 / 其他", draft("重疾险25.02元").fallbackCategory?.name)
        for (text in listOf("车险25.02元", "出门探险花了25.02元")) {
            val result = VoiceDraftParser.parse(text, now, null, categories + health + insurance)
            assertEquals(text, "其他 / 其他", result.fallbackCategory?.name)
        }
    }

    @Test fun acceptsTheModelsHealthcarePurposeWhenTheUserMentionsHealthCoverage() = runBlocking {
        val health = Category("health", "医疗健康", "expense", 1)
        val available = categories + health
        suspend fun classify(source: String, item: String): VoiceDraft {
            val original = VoiceDraftParser.parse(source, now, null, available)
            assertEquals("其他 / 其他", original.fallbackCategory?.name)
            return original.withSemanticParent(available, inferPurpose = { "医疗" }, extractObject = { item })
        }
        assertEquals("医疗健康 / 其他", classify("防癌保障225元", "防癌保障").fallbackCategory?.name)
        assertEquals("医疗健康 / 其他", classify("医疗险225元", "医疗险").fallbackCategory?.name)
        assertEquals("医疗健康 / 其他", classify("续了住院补充保障225元", "保险").fallbackCategory?.name)
        assertEquals("其他 / 其他", classify("车险225元", "保险").fallbackCategory?.name)
        assertEquals("其他 / 其他", classify("宠物险225元", "保险").fallbackCategory?.name)
        assertEquals("其他 / 其他", classify("宠物医疗险225元", "保险").fallbackCategory?.name)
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

    @Test fun recognizesSpokenFenAfterJiaoWithoutTheUnit() {
        for (amount in listOf("两块六毛一", "两块六毛一分", "2块6毛1", "两元六角一")) {
            val ride = draft("今天骑共享单车花了$amount")
            assertFalse(amount, ride.hasSeveralEntries)
            val entry = requireNotNull(ride.toEntry("bike-ride"))
            assertEquals(amount, 261L, entry.cents)
            assertEquals(amount, "骑共享单车", entry.note)
        }
        assertEquals(61L, draft("骑车花了六毛一").cents)
        assertEquals(260L, draft("骑共享单车花了两块六毛一小时").cents)
        assertTrue(draft("骑车花了两块六毛，停车又付了一元").hasSeveralEntries)
        assertTrue(draft("骑车花了两块六毛一块钱停车").hasSeveralEntries)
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

    @Test fun correctsCategorySpellingAgainstAccountVocabulary() {
        val charge = Category("car-charge", "交通 / 电车充电", "expense", 1)
        val utterance = "今天给电米车充电花了25元"
        val typo = VoiceDraftParser.parse(utterance, now, null, categories + charge)
        val entry = requireNotNull(typo.toEntry("charge"))
        assertEquals("交通 / 其他", typo.fallbackCategory?.name)
        assertEquals(2500L, entry.cents)
        assertEquals("给电米车充电", entry.note)
        assertEquals("交通 / 其他", VoiceDraftParser.parse("交通：$utterance", now, null, categories + charge).fallbackCategory?.name)
        assertEquals("交通 / 其他", VoiceDraftParser.parse("给电车电花了25元", now, null, categories + charge).fallbackCategory?.name)
        assertEquals("给电瓶车充电", VoiceDraftParser.parse("给电瓶车充电花了25元", now, null, categories + charge).note)
        val homophone = VoiceDraftParser.parse("给电车冲电花了25元", now, null, categories + charge) { char ->
            if (char == '充' || char == '冲') "chong" else char.toString()
        }
        assertEquals("car-charge", homophone.category)
        assertEquals("给电车充电", homophone.note)

        val parent = Category("charging", "电车充电", "expense", 1)
        val child = Category("fast-charge", "电车充电 / 快充", "expense", 1)
        val parentMatch = VoiceDraftParser.parse(utterance, now, null, categories + listOf(parent, child))
        assertEquals("电车充电 / 其他", parentMatch.fallbackCategory?.name)

        val exact = Category("exact", "交通 / 电米车充电", "expense", 1)
        assertEquals("exact", VoiceDraftParser.parse(utterance, now, null, categories + listOf(charge, exact)).category)
        val competing = Category("battery-charge", "生活 / 电瓶充电", "expense", 1)
        val ambiguous = VoiceDraftParser.parse("电车瓶充电花了25元", now, null, categories + listOf(charge, competing))
        assertEquals("其他 / 其他", ambiguous.fallbackCategory?.name)
        val short = Category("short", "生活 / 充电", "expense", 1)
        assertEquals("其他 / 其他", VoiceDraftParser.parse("充米电25元", now, null, categories + short).fallbackCategory?.name)
        val phone = VoiceDraftParser.parse("买手机充电器25元", now, null, listOf(charge))
        assertEquals("其他 / 其他", phone.fallbackCategory?.name)
        assertTrue(VoiceDraftParser.parentChoices(phone, listOf(charge)).isEmpty())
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

    @Test fun modelChoicesUseExistingParentsWithEvidenceInTheText() {
        for (source in listOf("餐饮开销二十八块五", "坐高铁花了一百元", "手工制作花了二十元")) {
            assertTrue(source, VoiceDraftParser.parentChoices(draft(source), categories).isEmpty())
        }
        val ambiguous = draft("午饭和打车一共花了二十元")
        assertEquals(setOf("餐饮", "交通"), VoiceDraftParser.parentChoices(ambiguous, categories).map(VoiceParentChoice::name).toSet())
    }

    @Test fun acceptsOnlyConsistentModelParentAndItsSpelling() = runBlocking {
        val car = Category("car", "交通 / 电车充电", "expense", 1)
        val battery = Category("battery", "生活 / 电瓶充电", "expense", 1)
        val available = categories + listOf(car, battery)
        val original = VoiceDraftParser.parse("电车瓶充电花了25元", now, null, available)
        val choices = VoiceDraftParser.parentChoices(original, available)
        assertEquals(setOf("交通", "生活"), choices.map(VoiceParentChoice::name).toSet())

        val chooseTransport: (String) -> String = { input ->
            input.lineSequence().first { it.contains(". 交通（") }.substringBefore('.')
        }
        val corrected = original.withModelParent(available, choices, predict = chooseTransport) { "电车充电" }
        assertEquals(car.id, corrected.category)
        assertNull(corrected.fallbackCategory)
        assertEquals("电车充电", corrected.note)
        assertEquals(original.cents, corrected.cents)
        assertEquals(original.date, corrected.date)
        assertEquals(original.kind, corrected.kind)
        val parentOnly = original.withModelParent(available, choices, predict = chooseTransport) { "完全不同的备注" }
        assertEquals("交通 / 其他", parentOnly.fallbackCategory?.name)
        assertEquals(original.note, parentOnly.note)

        for (output in listOf("1", "0", "9")) {
            assertEquals(original, original.withModelParent(available, choices, predict = { output }) { error("不应校正") })
        }
        assertEquals(original, original.withModelParent(available, listOf(VoiceParentChoice("新大类", "测试")),
            predict = { "1" }) { error("不应校正") })
        assertEquals("其他 / 其他", corrected.withCategoryFallback(available.filterNot { it.parentName == "交通" }).fallbackCategory?.name)
    }

    @Test fun acceptsSpellingCorrectionsAndSynonymsWhenTheParentIsAlreadyKnown() = runBlocking {
        val available = listOf(Category("charging", "电车充电", "expense", 1))
        val badSpeech = VoiceDraftParser.parse("给电米车充电花了25元", now, null, available)
        val fixed = badSpeech.withModelParent(available, VoiceDraftParser.parentChoices(badSpeech, available),
            predict = { error("已有大类") }) { "给电车充电" }
        assertEquals("电车充电 / 其他", fixed.fallbackCategory?.name)
        assertEquals("给电车充电", fixed.note)

        val colloquial = VoiceDraftParser.parse("给电瓶车充电花了25元", now, null, available)
        val choices = VoiceDraftParser.parentChoices(colloquial, available)
        suspend fun withRewrite(rewrite: String) = colloquial.withModelParent(available, choices,
            predict = { error("已有大类") }) { rewrite }
        val equivalent = withRewrite("给电动自行车充电。")
        assertEquals("给电动自行车充电", equivalent.note)
        assertEquals(colloquial.category, equivalent.category)
        assertEquals(colloquial.cents, equivalent.cents)
        assertEquals(colloquial.date, equivalent.date)

        for (different in listOf("给电车充电", "给电动汽车充电", "给电瓶车换电池")) {
            assertEquals(different, colloquial.note, withRewrite(different).note)
        }
    }

    @Test fun validatesEquivalentNoteTermsWithoutLosingDetails() {
        assertEquals("买两斤番茄", acceptedVoiceNote("买两斤西红柿", "买两斤西红柿", "买两斤番茄"))
        assertEquals("叫出租车去高铁站", acceptedVoiceNote("叫的士去高铁站", "叫的士去高铁站", "叫出租车去高铁站"))
        assertNull(acceptedVoiceNote("买两斤西红柿", "买两斤西红柿", "买三斤番茄"))
        assertNull(acceptedVoiceNote("给小王买土豆", "给小王买土豆", "给小李买马铃薯"))
        assertNull(acceptedVoiceNote("叫的士去高铁站", "叫的士去高铁站", "叫出租车"))
        assertNull(acceptedVoiceNote("买手机充电器", "买手机充电器", "买充电器"))
    }

    @Test fun infersAnExistingParentWhenRulesFindNoCandidates() = runBlocking {
        val available = categories + Category("produce", "餐饮 / 生鲜", "expense", 1)
        val original = VoiceDraftParser.parse("买菜12.9元", now, null, available)
        assertTrue(VoiceDraftParser.parentChoices(original, available).isEmpty())
        assertTrue(original.canInferParent(available))
        val resolved = original.withSemanticParent(available, inferPurpose = { "食品" }, extractObject = { "菜" })
        assertEquals("餐饮 / 其他", resolved.fallbackCategory?.name)
        assertEquals("买菜", resolved.note)
        assertEquals(1290L, resolved.cents)
        assertEquals(original.date, resolved.date)

        val remaining = available.filterNot { it.parentName == "餐饮" }
        assertEquals(original, original.withSemanticParent(remaining, inferPurpose = { "食品" }, extractObject = { "菜" }))
        assertEquals(original, original.withSemanticParent(available, inferPurpose = { "公益" }, extractObject = { "菜" }))
    }

    @Test fun rejectsSemanticGuessesWithoutAnUnambiguousGroundedObject() = runBlocking {
        val available = categories + Category("grocery-store", "食材 / 蔬果", "expense", 1)
        val knife = VoiceDraftParser.parse("买菜刀20元", now, null, available)
        assertEquals(knife, knife.withSemanticParent(available, inferPurpose = { "食品" }, extractObject = { "菜" }))
        val pet = VoiceDraftParser.parse("支付猫咪绝育费用100元", now, null, available)
        assertEquals(pet, pet.withSemanticParent(available, inferPurpose = { "出行" }, extractObject = { "绝育" }))
        val ambiguous = VoiceDraftParser.parse("买菜20元", now, null, available)
        assertEquals(ambiguous, ambiguous.withSemanticParent(available, inferPurpose = { "食品" }, extractObject = { "菜" }))
        assertFalse(draft("今天花了25元").canInferParent(available))
        assertFalse(draft("午饭25元").canInferParent(available))
    }

    @Test fun distinguishesAnItemCountFromThePaymentAmount() {
        val entry = requireNotNull(draft("今天给猫买了三块鸡胸肉，一共30元").toEntry("food"))
        assertEquals(3000L, entry.cents)
        assertEquals("给猫买了三块鸡胸肉", entry.note)
        assertTrue(draft("给猫买鸡胸肉30元，又买猫砂25元").hasSeveralEntries)
    }

    @Test fun omitsPaymentOnlyAndExplicitlyCorrectedPhrases() {
        for (source in listOf("微信付了18元", "支付宝扣了18元", "微信支付18元")) {
            val entry = requireNotNull(draft(source).toEntry("payment"))
            assertEquals(source, "", entry.note)
        }
        val bus = Category("bus", "交通 / 公共交通", "expense", 1)
        val subway = VoiceDraftParser.parse("不是打车，是坐地铁，花了5元", now, null, categories + bus)
        assertEquals("坐地铁", subway.note)
        assertEquals("bus", subway.category)
        assertEquals(500L, subway.cents)
        assertEquals("坐地铁", VoiceDraftParser.parse("不是打车而是坐地铁花了5元", now, null, categories + bus).note)
    }

    @Test fun confirmsTheModelActivityAgainstAnOriginalFragment() = runBlocking {
        val source = "帮我记一下，今天下班路过便利店，顺手买了一瓶牛奶，微信付了12元"
        val original = draft(source)
        val fragments = original.activityFragments()
        assertEquals(listOf("下班路过便利店", "顺手买了一瓶牛奶"), fragments)
        val unpunctuated = draft("帮我记一下今天下班路过便利店顺手买了一瓶牛奶微信付了12元")
        assertEquals(fragments, unpunctuated.activityFragments())
        val activity = original.selectActivity(fragments, describe = { "便利店买牛奶" }) { prompt ->
            if ("1. 顺手买了一瓶牛奶" in prompt) "1. 顺手买了一瓶牛奶"
            else "1. 下班路过便利店\n2. 顺手买了一瓶牛奶"
        }
        assertEquals("顺手买了一瓶牛奶", activity)
        val stored = VoiceDraftParser.withVerifiedActivity(original, requireNotNull(activity), categories)
        assertEquals(original.cents, stored.cents)
        assertEquals(original.date, stored.date)
        assertEquals(original.kind, stored.kind)

        val ride = draft("今早打车去医院复诊，医生说下次再来，最后付了31元")
        assertEquals("打车去医院复诊", ride.selectActivity(ride.activityFragments(), describe = { "打车" }) { "打车去医院复诊" })
        assertNull(ride.selectActivity(ride.activityFragments(), describe = { "乘高铁" }) { "打车去医院复诊" })
        val split = draft("先去买药，再去坐地铁，总共花了20元")
        assertNull(split.selectActivity(split.activityFragments(), describe = { "坐地铁" }) { "先去买药" })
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
