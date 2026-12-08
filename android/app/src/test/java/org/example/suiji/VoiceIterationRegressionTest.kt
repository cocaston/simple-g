package org.example.suiji

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate

class VoiceIterationRegressionTest {
    private val today = LocalDate.of(2026, 12, 8)
    private val categories = listOf(
        Category("food", "餐饮 / 正餐", "expense", 1),
        Category("bus", "交通 / 公共交通", "expense", 1),
        Category("taxi", "交通 / 打车", "expense", 1),
        Category("gift", "礼金 / 红包", "income", 1),
        Category("salary", "工资", "income", 1),
    )

    private fun draft(text: String) = VoiceDraftParser.parse(text, today, null, categories)

    @Test fun doesNotSaveFutureExpensesOrEstimates() {
        for (text in listOf("我明天打车40元", "我打算明天打车40元", "预计地铁费5元", "12月10日打车20元",
            "今天我打算打车40元", "退款30元还没到账", "预备明天打车去机场，费用大概85元")) {
            assertNull(text, draft(text).toEntry("draft"))
        }
        assertEquals(4000L, draft("今天买了明天的车票40元").toEntry("draft")?.cents)
        assertEquals(180_000L, draft("给下个月交了房租1800元").toEntry("draft")?.cents)
    }

    @Test fun resolvesCalendarAndAlternativeFactsBeforeBooking() {
        assertEquals(today.minusDays(3), draft("大前天打车20元").date)
        assertEquals(today.minusDays(1), draft("这周一打车20元").date)
        assertEquals(LocalDate.of(2026, 12, 4), draft("二零二六年十二月四日打车20元").date)
        val corrected = requireNotNull(draft("12月7日不是打车花了20元，实际是坐地铁花了5元").toEntry("draft"))
        assertEquals(500L, corrected.cents)
        assertEquals(today.minusDays(1), corrected.date)
        assertEquals("bus", corrected.category)
        assertEquals("坐地铁", corrected.note)
        assertEquals("transfer", draft("不是退款，是转账五十块").toEntry("draft")?.kind)
        assertEquals("bus", draft("昨晚不是打车实际是坐公交花了5元").toEntry("draft")?.category)
    }

    @Test fun recognizesArrivalAsIncomeUnlessTheUtteranceStatesATransfer() {
        val received = requireNotNull(draft("今早朋友发的红包到账92块1角9分").toEntry("draft"))
        assertEquals("income", received.kind)
        assertEquals("gift", received.category)
        assertEquals(9219L, received.cents)
        assertEquals("transfer", draft("从储蓄卡转账到日用卡五十元，已到账").toEntry("draft")?.kind)
    }

    @Test fun savesSettledIncomeAndKeepsTheDestinationOutsideTheTransferAmount() {
        val salary = requireNotNull(draft("今天银行把工资打进来了，实收4550元").toEntry("draft"))
        assertEquals("income", salary.kind)
        assertEquals(455_000L, salary.cents)
        assertEquals("工资 / 其他", draft("银行把工资打进来了，实收4550元").fallbackCategory?.name)

        val transfer = requireNotNull(draft("从我的工资卡转账一千四百五十块到信用卡").toEntry("draft"))
        assertEquals("transfer", transfer.kind)
        assertEquals(145_000L, transfer.cents)
        assertEquals("从我的工资卡转账到信用卡", transfer.note)
        assertEquals(64_600L, draft("从备用账户转了六百四十六块到余额，记作转账").toEntry("draft")?.cents)
        assertNull(draft("买了三块到店自提的蛋糕").toEntry("draft"))
    }

    @Test fun preservesModelNumbersAndActuallyMatchesAnExistingDeviceCategory() {
        val devices = categories + Category("devices", "购物 / 数码", "expense", 1)
        for ((phrase, model) in listOf("买iPhone 15 5800元" to "iPhone 15", "买GALAXY S24 3500元" to "GALAXY S24",
            "买Canon EOS R6 9000元" to "Canon EOS R6", "买MacBook M3 8500元" to "MacBook M3")) {
            val parsed = requireNotNull(VoiceDraftParser.parse(phrase, today, null, devices).toEntry("device"))
            val expected = phrase.substringAfterLast(' ').removeSuffix("元").toLong() * 100
            assertEquals(phrase, expected, parsed.cents)
            assertEquals(phrase, "买$model", parsed.note)
            if ("Canon" !in phrase) assertEquals(phrase, "devices", parsed.category)
        }
        assertEquals("devices", VoiceDraftParser.parse("付了新手机尾款3900元", today, null, devices).toEntry("device")?.category)
        assertEquals("其他 / 其他", VoiceDraftParser.parse("交手机话费50元", today, null, devices).fallbackCategory?.name)
        assertNull(VoiceDraftParser.parse("买了iPhone 15", today, null, devices).toEntry("device"))
        assertEquals("其他 / 其他", draft("买手机3000元").fallbackCategory?.name)
    }

    @Test fun anchorsNotesToThePaidActivityAndPreservesTripDetails() {
        val ride = requireNotNull(draft("上星期一高架上有点堵，从机场打车到家总共花了八十三元").toEntry("ride"))
        assertEquals("从机场打车回家", ride.note)
        assertEquals(8_300L, ride.cents)
        assertEquals(today.minusDays(8), ride.date)
        assertEquals("taxi", ride.category)
        assertEquals("晚出门我坐地铁", normalizeVoiceTravel("晚出门我坐地铁"))
        assertEquals("从酒店乘公交回家", normalizeVoiceTravel("从酒店乘公交到家"))
        assertEquals("快递到家", normalizeVoiceTravel("快递到家"))
        assertEquals("外卖到家", normalizeVoiceTravel("外卖到家"))
        assertEquals("打车到公司", normalizeVoiceTravel("打车到公司"))
        assertEquals("坐地铁去会展中心", draft("晚出门，坐地铁去会展中心，车费2.5元").note)

        val car = categories + Category("charging", "交通 / 电车充电", "expense", 1)
        val charge = VoiceDraftParser.parse("今天给电车充电花了83元，原来那个充电站没开门", today, null, car)
        assertEquals("给电车充电", charge.note)
        assertEquals("charging", charge.category)
        assertEquals(charge, VoiceDraftParser.withVerifiedActivity(charge, "原来那个充电站没开门", car))
    }

    @Test fun removesOnlyPaymentChannelsAndDoesNotNarrowACombinedTotal() {
        assertEquals("买菜", draft("买菜付的是现金，一共十九块五毛").note)
        assertEquals("交电费", draft("上周三支付宝交电费扣了五十五块一").note)
        assertEquals("打车到车站", draft("打车到车站，我付了司机45元现金").note)
        assertEquals("支付宝会员续费", draft("支付宝会员续费30元").note)
        assertEquals("银行卡年费", draft("银行卡年费20元").note)
        assertEquals("给小王转账", draft("给小王转账20元").note)

        val withDrinks = categories + Category("drink", "餐饮 / 奶茶咖啡", "expense", 1)
        val total = VoiceDraftParser.parse("早餐吃饭，再喝咖啡，合计40元", today, null, withDrinks)
        assertEquals(4000L, total.cents)
        assertEquals("早餐吃饭，再喝咖啡", total.note)
    }

    @Test fun attachesSpecificFareAndRemovesPaymentProcedureWithoutDeletingThePurpose() {
        val home = categories + Category("house", "居住 / 房租水电", "expense", 1)
        val water = VoiceDraftParser.parse("家里交水费时物业换了收款码，最终付了84元", today, null, home)
        assertEquals("家里交水费", water.note)
        assertEquals("house", water.category)
        assertEquals("缴电费", VoiceDraftParser.parse("缴电费的时候物业改了支付方式，最终支付了110元", today, null, home).note)
        assertEquals("从机场打车回来", draft("从机场打车回来，高架上有点堵，车费一共115.6元").note)
        assertEquals("坐高铁去南京", draft("坐高铁去南京，临时换了站台，车费一共110元").note)
        assertEquals("从机场打车回来，然后坐地铁，车费", draft("从机场打车回来，然后坐地铁，车费一共60元").note)
        assertEquals("在菜店买菜", draft("在菜店买菜，我用微信付了22元").note)
        assertEquals("更换收款码", draft("更换收款码20元").note)
    }

    @Test fun distinguishesCompletedCashPaymentsFromCashItemCounts() {
        val taxi = requireNotNull(draft("昨天打车到车站，我付了司机十五块现金").toEntry("ride"))
        assertEquals(1500L, taxi.cents)
        assertEquals("打车到车站", taxi.note)
        assertEquals(3280L, draft("昨天打车到车站，我付了司机三十二块八现金").toEntry("ride")?.cents)
        assertEquals(3208L, draft("昨天打车到车站，我付了司机三十二块零八现金").toEntry("ride")?.cents)
        assertEquals("打车去机场", draft("打车去机场，给司机付了60元现金").note)
        assertNull(draft("买了三块现金券").toEntry("item"))
        assertNull(draft("买了三块零食").toEntry("item"))
        assertEquals("现金券", draft("买了现金券30元").note)
    }

    @Test fun doesNotBookBudgetQuotesOrExplicitlyPendingPayments() {
        for (source in listOf(
            "下个月房租估计要三千五百元，先做预算",
            "外卖申请退款25元，平台还没退",
            "计划从工资卡转账500元到余额，还没转",
            "这台电脑预算5000元，暂时不下单",
            "看了下药店标价28元，先不买",
            "优惠前显示188元，我还在看，没有下单",
            "商品页面说会员还有3天到期，续费39元，先别续",
        )) assertNull(source, draft(source).toEntry("pending"))

        assertEquals(7800L, draft("昨天买好后天的火车票了，付了78元").toEntry("paid")?.cents)
        assertEquals(9000L, draft("我看了标价，今天还是买了车票付了90元").toEntry("paid")?.cents)
        assertEquals(3900L, draft("今天已经支付了会员续费39元，下月先别续").toEntry("paid")?.cents)
        assertEquals(3000L, draft("孩子还没退烧，今天买药30元").toEntry("paid")?.cents)
        assertEquals(2800L, draft("今天午餐28元，在预算内").toEntry("paid")?.cents)
    }

    @Test fun respectsDenialsOfQuotedOrDisputedPaymentsAndPendingRefunds() {
        for (source in listOf(
            "外卖38元的单已经退了，钱还没到",
            "换电瓶报了260块钱，今天没换",
            "银行短信说扣款123元，我查了下其实没扣",
            "实际没有扣123元",
        )) assertNull(source, draft(source).toEntry("pending"))

        assertEquals(3800L, draft("外卖账单退了38元，钱已经到账").toEntry("paid")?.cents)
        assertEquals(26000L, draft("换电瓶前问了价格，今天换好了，实际付了260元").toEntry("paid")?.cents)
        assertEquals(12300L, draft("银行短信说扣款123元，我查了下已经扣了").toEntry("paid")?.cents)
        assertEquals(10000L, draft("这张卡没扣钱，另一张卡实际付了100元").toEntry("paid")?.cents)
    }

    @Test fun distinguishesImplicitDecimalDigitsFromTheStartOfAnItemName() {
        assertEquals(305L, draft("打车三块零五").toEntry("fare")?.cents)
        assertEquals(305L, draft("打车3块05").toEntry("fare")?.cents)
        assertEquals(325L, draft("打车三块二五").toEntry("fare")?.cents)
        assertEquals(305L, draft("打车三块零五分").toEntry("fare")?.cents)
        assertEquals(350L, draft("打车三块五").toEntry("fare")?.cents)
        assertEquals(350L, draft("今天花了三块五买咖啡").toEntry("coffee")?.cents)
        assertNull(draft("买了三块零食").toEntry("count"))
        assertNull(draft("买了三块九层糕").toEntry("count"))
        assertEquals(1100L, draft("买了三块五香豆干，花了11元").toEntry("paid")?.cents)
        assertNull(draft("打车负三块零五").toEntry("negative"))
        val several = draft("打车三块零五，又坐公交两元")
        assertEquals(true, several.hasSeveralEntries)
        assertNull(several.toEntry("multiple"))
    }

    @Test fun verifiesSemanticGroceryEvidenceWithoutCreatingOrGuessingCategories() = runBlocking {
        val forFood = categories + Category("produce", "餐饮 / 生鲜", "expense", 1)
        suspend fun interpret(source: String, item: String): VoiceDraft {
            val original = VoiceDraftParser.parse(source, today, null, forFood)
            return original.withSemanticParent(forFood, inferPurpose = { "食品" }, extractObject = { item })
        }
        assertEquals("餐饮 / 其他", interpret("给家里买了两斤西红柿，花了22元", "番茄").fallbackCategory?.name)
        assertEquals("餐饮 / 其他", interpret("今天去菜店买菜花了30元", "食物").fallbackCategory?.name)
        assertEquals("两斤西红柿", interpret("买了两斤西红柿22元", "番茄").note)
        val groceries = interpret("昨天老摊主没出摊，我换一家买菜花了38元", "菜")
        assertEquals("买菜", groceries.note)
        assertEquals("餐饮 / 其他", groceries.fallbackCategory?.name)
        assertEquals(3800L, groceries.cents)
        assertEquals(today.minusDays(1), groceries.date)
        assertEquals("买笔记本", draft("原来那家店没开，我只好买笔记本付了20元").note)
        assertEquals("从机场打车回家", draft("上星期一高架上有点堵，从机场打车到家总共花了八十三元").note)
        assertEquals("其他 / 其他", interpret("买菜刀45元", "食品").fallbackCategory?.name)
        assertEquals("其他 / 其他", interpret("买菜刀45元", "菜").fallbackCategory?.name)
        assertEquals("其他 / 其他", interpret("先买菜再买菜刀一起付了60元", "食品").fallbackCategory?.name)
        assertEquals("其他 / 其他", interpret("给猫买鸡胸肉25元", "食物").fallbackCategory?.name)
        assertEquals("其他 / 其他", interpret("买洋葱12元", "番茄").fallbackCategory?.name)
    }

    @Test fun treatsTheExplicitBeneficiaryAsEvidenceOfPurpose() = runBlocking {
        val groceries = Category("produce", "餐饮 / 生鲜", "expense", 1)
        val pets = Category("pet-supplies", "宠物 / 用品", "expense", 1)
        suspend fun interpret(source: String, available: List<Category>): VoiceDraft {
            val all = categories + groceries + available
            val original = VoiceDraftParser.parse(source, today, null, all)
            return original.withSemanticParent(all, inferPurpose = { "食品" }, extractObject = { "鸡胸肉" })
        }
        val meal = "今天给猫买了三块鸡胸肉，一共30元"
        assertEquals("其他 / 其他", interpret(meal, emptyList()).fallbackCategory?.name)
        assertEquals("宠物 / 其他", interpret(meal, listOf(pets)).fallbackCategory?.name)
        assertEquals("宠物 / 其他", interpret("给我家狗买了罐头35元", listOf(pets)).fallbackCategory?.name)
        assertEquals("宠物 / 其他", interpret("今天给狗打了疫苗，花了120元", listOf(pets)).fallbackCategory?.name)
        assertEquals("其他 / 其他", interpret("给家里的小猫接种了狂犬疫苗，付了85元", emptyList()).fallbackCategory?.name)
        assertEquals("餐饮 / 其他", interpret("给猫咖馆买了鸡胸肉30元", listOf(pets)).fallbackCategory?.name)
        assertEquals("餐饮 / 其他", interpret("给自己买了鸡胸肉30元", listOf(pets)).fallbackCategory?.name)
    }

    @Test fun attachesOnlyConfirmedLexicalCorrectionToAnExistingExactChild() = runBlocking {
        val charging = Category("charging", "交通 / 电车充电", "expense", 1)
        val available = categories + charging
        val draft = VoiceDraftParser.parse("电米车充电25.02元", today, null, available)
        val choices = VoiceDraftParser.parentChoices(draft, available)
        suspend fun corrected(rewrite: String, withCategories: List<Category> = available) =
            draft.withModelParent(withCategories, choices, predict = { "1" }) { rewrite }

        val verified = corrected("电车充电")
        assertEquals("电车充电", verified.note)
        assertEquals(charging.id, verified.category)
        assertNull(verified.fallbackCategory)
        assertEquals(2502L, verified.cents)
        assertEquals("交通 / 其他", corrected("电车充电", categories).fallbackCategory?.name)
        assertEquals("交通 / 其他", corrected("电米车充电").fallbackCategory?.name)
        assertEquals("电米车充电", corrected("电瓶车充电").note)
        assertEquals("交通 / 其他", corrected("电瓶车充电").fallbackCategory?.name)
    }
}
