package org.example.suiji

import java.math.BigDecimal
import java.text.Normalizer
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters
import java.util.UUID

internal const val OTHER_CATEGORY = "其他"

internal data class VoiceDraft(
    val source: String,
    val kind: String,
    val cents: Long?,
    val date: LocalDate,
    val category: String = "",
    val parent: String? = null,
    val note: String,
    val hasSeveralEntries: Boolean = false,
    val fallbackCategory: Category? = null,
    val readyToSave: Boolean = false,
) {
    fun toEntry(id: String): Entry? = cents?.takeIf { readyToSave && (kind == "transfer" || category.isNotBlank()) }
        ?.let { Entry(id, date, kind, it, category, note) }

    fun withCategoryFallback(categories: List<Category>, preferredParent: String? = parent): VoiceDraft {
        val type = VoiceDraftParser.categoryType(kind)
        val group = preferredParent?.takeIf { name ->
            name.length in 1..77 && categories.any { it.type == type && it.parentName == name }
        } ?: OTHER_CATEGORY
        val existing = categories.firstOrNull {
            it.type == type && it.parentName == group && it.childName == OTHER_CATEGORY
        }
        val name = "$group / $OTHER_CATEGORY".takeIf { it.length <= 80 } ?: "$group/$OTHER_CATEGORY"
        val staged = fallbackCategory?.takeIf { it.version == 0 && it.name == name && it.type == type }
        val fallback = existing ?: staged ?: Category(UUID.randomUUID().toString(), name, type, version = 0)
        return copy(category = fallback.id, parent = group.takeUnless { it == OTHER_CATEGORY }, fallbackCategory = fallback)
    }
}

internal object VoiceDraftParser {
    private const val CN_DIGITS = "零〇一二两三四五六七八九"
    private const val NUMERALS = "0-9零〇一二两三四五六七八九十百千万亿"
    private const val INTEGER = "[$NUMERALS]+"
    private const val NUMBER = "$INTEGER(?:[.点][0-9$CN_DIGITS]+)?"
    private const val AMOUNT_END = "(?=(?:左右|整|吧)?(?:[,。;、!?]|又|再|$))"
    private const val PAYMENT_CHANNEL = "(?:微信(?:支付)?|支付宝|云闪付|银行卡|信用卡|现金|刷卡|扫码)"
    private const val PAYMENT_RECIPIENT = "(?:司机|商家|店主|对方|平台)"
    private const val CASH_END = "现金(?:[,。;、!?]|$)"
    private const val PURCHASE_FOLLOWS = "(?:买|购买|购入)(?=[\\p{IsHan}A-Za-z])"
    // 口语金额在末尾可省略“分”，例如“两块六毛一”。
    private const val CHANGE = "(?:$NUMBER[角毛](?:${NUMBER}分|[0-9$CN_DIGITS]$AMOUNT_END)?|${NUMBER}分)钱?"
    private const val IMPLIED_CHANGE = "[0-9$CN_DIGITS]{1,2}(?:$AMOUNT_END|(?=$CASH_END|$PURCHASE_FOLLOWS))"
    private const val MONEY_VERB = "(?:花了?|支出|实付|实收|付了|收到|收入|退款|退了|到了|一共|总共|合计|总额|转了)"
    private val digits = mapOf('零' to 0, '〇' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3,
        '四' to 4, '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9)
    private val units = mapOf('十' to 10, '百' to 100, '千' to 1000)
    private val datePattern = Regex(
        """(?:[0-9$CN_DIGITS]{4}年)?[$NUMERALS]{1,3}月[$NUMERALS]{1,3}[号日]|\d{4}-\d{1,2}-\d{1,2}|(?:上|本|这)个?(?:周|星期|礼拜)[一二三四五六日天]|大前天|前天|昨天|昨晚|今天|今早|今晚"""
    )
    private val yuan = Regex("""¥?($NUMBER)(?:元|块钱?)(?:($CHANGE)|(?<spoken>$IMPLIED_CHANGE))?|¥($NUMBER)(?![$NUMERALS.点角毛分])""")
    private val bareBlockTail = Regex("^(?:[\\s,。;、!?]|$|左右|整|吧|又|再|然后|[买购吃喝坐打给转])")
    private val change = Regex("(?<![$NUMERALS.点])¥?$CHANGE$AMOUNT_END")
    private val changeUnit = Regex("($NUMBER)([角毛分])")
    private val transferAmountLead = Regex("(?:转账了?|转了|转入了?|转出了?)$")
    private val cashAmountLead = Regex("(?:(?:实付|车费|费用|支出)|(?:付给|支付|付款|花|付|给|扣|交)了$PAYMENT_RECIPIENT?)$")
    private val cashAmountTail = Regex("^$CASH_END")
    private val purchaseAfterAmount = Regex("^$PURCHASE_FOLLOWS")
    private val bare = Regex("$NUMBER$AMOUNT_END")
    private val modelPrefix = Regex("[A-Za-z][A-Za-z0-9._+#-]*$|型号$")
    private val modelBeforePrice = Regex("[A-Za-z][A-Za-z0-9._+#-]*(?:\\s+[0-9]+)?\\s+(?=$NUMBER(?:元|块钱?))")
    private val moneyLead = Regex("$MONEY_VERB($NUMBER)")
    private val moneyBefore = Regex("$MONEY_VERB$")
    private val combinedCost = Regex("一共|总共|合计|总额|总计|加起来")
    private val totalWords = Regex("${combinedCost.pattern}|实付")
    private val explicitSeveral = Regex("[两二三四五六七八九十2-9]笔")
    private val perUnit = Regex("每[杯份件个张人斤]|单价")
    private val uncertainPayment = Regex(
        "没(?:有)?(?:花|付|买|收到|到账|入账)|未(?:支付|付款|到账|入账)|多少钱|要不要|吗[?。]?$|[?]$"
    )
    private val plannedPayment = Regex(
        "(?:^|[,。;、])(?:${datePattern.pattern})?(?:我(?:们)?|咱们)?" +
            "(?:(?:打算|准备|预备|计划)?(?:明天|明早|明晚|后天|大后天|下周|下星期)|" +
            "预计|预估|(?:打算|计划|准备|预备)(?:要|会|去|购买|买|乘|坐|打车|骑|用|花|支付|付|交|转账|收到|收))"
    )
    private val pendingPayment = Regex(
        "估计(?:要|得|会)|预算(?:为|是|大概)?$NUMBER|(?:先做|设定)预算|标价|申请(?:了)?退款|" +
            "(?:没(?:有)?|尚未|还未)(?:退款|退回|退钱|转账|转给|[退转](?=[,。;、!?]|$|成功)|下单|续费|叫车|支付|扣款|交费)|" +
            "(?:先|暂时)(?:不|别)(?:买|续|下单|付|转|支付)"
    )
    private val settledPayment = Regex(
        "(?:付给|支付|付款|花|买|交|缴|扣|退|转账|转入|转出|到账)了|" +
            "实付|实收|已经(?:到账|支付|付款|转账)|(?:转账|退款|付款|支付)(?:成功|已?完成)"
    )
    private val incomingFundsNotSettled = Regex("(?:退款|款项|钱|款)(?:还|仍|暂时)?(?:没(?:有)?|尚未|还未)(?:到账|到卡|到(?=[,。;、!?]|$))")
    private val debitDenied = Regex("(?:没(?:有)?|并未|尚未|还未)(?:实际)?扣(?:款|钱|(?=[,。;、!?]|$|$NUMBER))")
    private val debitCorrection = Regex("(?:其实|实际上?|确认|发现)(?:并)?${debitDenied.pattern}")
    private val quoteLead = Regex("(?:报价(?:为|是|了)?|报了(?:价)?)$")
    private val replacementNotPerformed = Regex("(?:没(?:有)?|并未|尚未|还未)(?:换|更换)(?=[,。;、!?]|$)")
    private val noteSeparators = Regex("[,。;、!?\\r\\n]+")
    private val noteBoundary = charArrayOf(',', '。', ';', '、', '!', '?')
    private val spokenCorrection = Regex(
        "(^|[,。;、!?\\n])\\s*((?:${datePattern.pattern})\\s*)?不是[^,。;、!?\\r\\n]+?" +
            "(?:[,。;、!?\\r\\n]+\\s*(?:实际上?|其实)?(?:而是|是)|而是|(?:实际上?|其实)是|是(?=[买付坐打骑给去收交转退]))"
    )
    private val paymentOnly = Regex("^(?:(?:用|通过)?$PAYMENT_CHANNEL)(?:支付了?|付款了?|扣了|扣款|结账)?$")
    private val channelBeforeActivity = Regex(
        "^(?:我)?(?:用|通过)?$PAYMENT_CHANNEL(?=\\s*(?:(?:交|缴)(?:了)?(?:水费|电费|燃气费|话费|网费|房租|物业费|保费|费用|医保)|买(?:了)?|购买|购入|付了|支付了|结账))"
    )
    private val channelAfterActivity = Regex("(?:我)?(?:付的是|给的是|给的|付的|用的是|用的)\\s*$PAYMENT_CHANNEL$")
    private val paymentToMerchant = Regex("^(?:我)?(?:付了|给了|付给了|支付了|给)$PAYMENT_RECIPIENT\\s*$PAYMENT_CHANNEL$")
    private val activityLeadIn = Regex(
        "^(?:我(?:们)?\\s*)?(?:只好|顺手|顺便|干脆|就|换了?(?:一家|另外?一家))+\\s*" +
            "(?=买|采购|打车|坐|乘|骑|付|交|缴|充|订|租)"
    )
    private val explicitPurchaseCost = Regex("(?:买|购入|采购|下单)[^,。;、!?]+(?:花了|用了|付了|实付)$")
    private val noteIntro = Regex("^(?:(?:(?:帮我|给我)?记(?:一笔|一下|个账)|刚才|刚刚|早上|上午|中午|下午|晚上|收到|收了|买了)[\\s:]*)+")
    private val noteAmountPrefix = Regex(
        "(?:(?:一共|总共|合计|总额|每[杯份件个张人斤]|单价|人民币|" +
            "(?:平台|商家)?(?:给我)?(?:退款|退了|退回|退给我)|" +
            "(?:后来|然后|最后)?(?:(?:用|通过)?$PAYMENT_CHANNEL)?" +
            "(?:花费了?|花了|用了|支付了?|付款了?|付了|扣了|扣款|实付|实收|收到|转了))[:\\s]*)+[-−负]?$"
    )
    private val noteAmountSuffix = Regex("^(?:左右|整|吧)")
    private val publicTransport = listOf("公交", "公交车", "地铁", "高铁", "动车", "火车")
    private val healthInsurance = listOf("重疾险", "重大疾病险")
    private val healthActivities = listOf("看病", "挂号", "买药", "保险", "保费", "医保") + healthInsurance
    private val transitStations = Regex("(?:公交车?|地铁|高铁|动车|火车)站")
    private val telecomCharges = Regex("话费|流量(?:费|包)|通信费|通话费|充值卡|电话卡")
    private val aliases = mapOf(
        "food" to listOf("早饭", "早餐", "午饭", "午餐", "晚饭", "晚餐", "吃饭", "聚餐", "堂食", "外卖"),
        "drink" to listOf("奶茶", "咖啡", "饮料"), "snack" to listOf("零食", "薯片"),
        "bus" to publicTransport, "taxi" to listOf("打车", "出租车", "网约车", "滴滴"),
        "grocery" to listOf("日用品", "纸巾", "洗衣液"), "clothes" to listOf("衣服", "鞋子"),
        "digital" to listOf("数码配件", "手机", "平板电脑", "笔记本电脑", "相机", "耳机", "iPhone", "iPad", "MacBook", "AirPods", "Galaxy", "Pixel"),
        "house" to listOf("房租", "水费", "电费"), "fun" to listOf("电影", "娱乐"),
        "health" to healthActivities, "health-insurance" to healthInsurance, "salary" to listOf("工资", "薪水"),
        "bonus" to listOf("奖金", "年终奖"), "parttime" to listOf("兼职", "稿费"),
    )
    private val parentAliases = mapOf(
        "交通" to publicTransport + listOf("机票", "停车", "过路费"),
        "医疗健康" to healthActivities,
    )

    private data class Amount(val range: IntRange, val cents: Long?, val total: Boolean, val hasCurrency: Boolean)
    private data class ActivityNote(val full: String, val paidFragment: String?, val explicitLink: Boolean, val explicitHeading: Boolean)

    fun parse(source: String, today: LocalDate, selectedDay: LocalDate?, categories: List<Category>,
        pronunciation: ((Char) -> String)? = null,
    ): VoiceDraft {
        val normalized = affirmedText(Normalizer.normalize(source, Normalizer.Form.NFKC))
        val text = normalized.filterNot(Char::isWhitespace)
        val dates = datePattern.findAll(text).toList()
        val withoutDates = StringBuilder(text).apply {
            for (match in dates) for (i in match.range) setCharAt(i, ' ')
            for (match in modelBeforePrice.findAll(normalized)) {
                var index = normalized.take(match.range.first).count { !it.isWhitespace() }
                for (char in match.value) {
                    if (char.isWhitespace()) continue
                    if (char in '0'..'9') setCharAt(index, ' ')
                    index++
                }
            }
        }.toString()
        val amounts = findAmounts(withoutDates)
        val totals = amounts.filter(Amount::total)
        val hasMultiple = explicitSeveral.containsMatchIn(text) || (amounts.size > 1 &&
            (totals.size != 1 || !perUnit.containsMatchIn(text) ||
                categories.count { category -> aliases[category.id].orEmpty().any(text::contains) } > 1))
        val amount = if (hasMultiple) null else when {
            totals.size == 1 -> totals.single()
            perUnit.containsMatchIn(text) -> null
            else -> amounts.singleOrNull()
        }
        val date = dates.singleOrNull()?.let { dateOf(it.value, today) }
        val explicitKind = explicitKind(text)
        val kind = explicitKind ?: "expense"
        val activity = activityNote(normalized, text, dates, amounts, amount.takeIf { amounts.size == 1 }, categories)
        val paid = activity.paidFragment?.let { removePaymentProcedure(it.replace(activityLeadIn, "")) }
        val paidCategory = paid?.let {
            matchCategory(it.filterNot(Char::isWhitespace), kind, categories).takeIf { (category, parent) ->
                category != null || parent != null
            }
        }
        val note = if (paid != null && (paidCategory != null || activity.explicitLink)) paid else activity.full
        val (exactCategory, exactParent) = if (paidCategory != null && !activity.explicitHeading) paidCategory
            else matchCategory(text, kind, categories)
        val eligible = categories.filter { it.type == categoryType(kind) && (exactParent == null || exactParent == it.parentName) }
        val spelling = if (kind == "transfer" || exactCategory != null) null
            else voiceSpellings(note, eligible.flatMap { listOf(it.parentName, it.childName) }, pronunciation).singleOrNull()
        val corrected = spelling?.apply(note)
        val (correctedCategory, correctedParent) = if (corrected == null) null to null
            else matchCategory(corrected.filterNot(Char::isWhitespace), kind, eligible)
        val selected = exactCategory ?: correctedCategory.takeIf { spelling?.sameSound == true }
        val parent = exactParent ?: correctedParent ?: correctedCategory?.parentName.takeIf { selected == null }
        val noteToSave = if (spelling?.sameSound == true && (correctedCategory != null || correctedParent != null)) corrected ?: note else note
        val draft = VoiceDraft(source, kind, amount?.cents, date ?: selectedDay ?: today,
            selected?.id.orEmpty(), parent, noteToSave,
            hasSeveralEntries = hasMultiple,
            readyToSave = amount?.cents != null && (dates.isEmpty() || date != null) &&
                (amount.hasCurrency || explicitKind != null || selected != null || parent != null) &&
                date?.isAfter(today) != true && !uncertainPayment.containsMatchIn(text) && !plannedPayment.containsMatchIn(text) &&
                !hasPendingPayment(text, amount, kind),
        )
        return if (kind != "transfer" && !hasMultiple && selected == null) draft.withCategoryFallback(categories) else draft
    }

    fun parentChoices(draft: VoiceDraft, categories: List<Category>, pronunciation: ((Char) -> String)? = null): List<VoiceParentChoice> {
        if (draft.fallbackCategory == null || draft.note.isBlank()) return emptyList()
        val type = categoryType(draft.kind)
        val text = draft.note.filterNot(Char::isWhitespace)
        val eligible = categories.filter {
            it.type == type && isSpecificParent(it.parentName) && (draft.parent == null || it.parentName == draft.parent)
        }
        val ranked = eligible.groupBy(Category::parentName).flatMap { (name, members) ->
            val names = listOf(name) + members.map(Category::childName).filter { it.isNotBlank() && it != OTHER_CATEGORY }
            val spellings = voiceSpellings(draft.note, names, pronunciation)
            if (spellings.isNotEmpty()) return@flatMap spellings.map { spelling ->
                (20 + spelling.replacement.length) to VoiceParentChoice(name, "${spelling.original}可能是${spelling.replacement}", spelling)
            }
            if (draft.parent != null) return@flatMap emptyList()
            val terms = (names + parentAliases[name].orEmpty() + members.flatMap { categoryWords(it).second }).distinct()
            val clues = terms.filter { it.length >= 2 }.mapNotNull { term ->
                val exact = term in text
                val overlap = if (term.length >= 3) term.windowed(2).count(text::contains) else 0
                when {
                    exact -> (10 + term.length) to term
                    overlap >= 2 -> overlap to term
                    else -> null
                }
            }.sortedByDescending { it.first }
            val top = clues.firstOrNull() ?: return@flatMap emptyList()
            listOf(top.first to VoiceParentChoice(name, clues.take(3).joinToString("、") { it.second }))
        }.sortedByDescending { it.first }
        if (ranked.size > 4 && ranked[3].first == ranked[4].first) return emptyList()
        return ranked.take(4).map { it.second }
    }

    private fun activityNote(
        normalized: String,
        text: String,
        dates: List<MatchResult>,
        amounts: List<Amount>,
        singleAmount: Amount?,
        categories: List<Category>,
    ): ActivityNote {
        val removed = BooleanArray(text.length)
        for (date in dates) removed.fill(true, date.range.first, date.range.last + 1)
        for (amount in amounts) {
            val range = amount.range
            val start = noteAmountPrefix.find(text.substring(0, range.first))?.range?.first ?: range.first
            val end = range.last + 1
            val suffixLength = noteAmountSuffix.find(text.substring(end))?.value?.length ?: 0
            removed.fill(true, start, end + suffixLength)
        }
        val remaining = buildString {
            var index = 0
            for (character in normalized) {
                if (character.isWhitespace() || !removed[index++]) append(character)
            }
        }.trim()
        fun headingOf(phrase: String): String? {
            val heading = phrase.substringBefore(':', "").trim()
            return heading.takeIf { it in kinds.values || categories.any { category -> heading == category.name || heading == category.parentName } }
        }
        fun cleanFragment(phrase: String): String {
            val cleaned = phrase.trim().replace(noteIntro, "").trim { it.isWhitespace() || it == '.' }
            val withoutChannel = cleaned.replace(channelBeforeActivity, "").replace(channelAfterActivity, "").trim()
            val compact = withoutChannel.filterNot(Char::isWhitespace)
            return normalizeVoiceTravel(withoutChannel).takeUnless {
                compact == "我" || compact == "我们" || paymentOnly.matches(compact) || paymentToMerchant.matches(compact)
            }.orEmpty()
        }
        val heading = headingOf(remaining)
        val activity = if (heading != null) remaining.substringAfter(':') else remaining
        val fragments = activity.split(noteSeparators).map(::cleanFragment).filter(String::isNotEmpty)
        val payment = singleAmount?.takeIf { it.hasCurrency && fragments.size > 1 }?.let { amount ->
            fun cleanedRange(start: Int, end: Int): String {
                val content = buildString { for (i in start until end) if (!removed[i]) append(text[i]) }
                return cleanFragment(if (headingOf(content) != null) content.substringAfter(':') else content)
            }
            val start = text.lastIndexOfAny(noteBoundary, amount.range.first - 1) + 1
            val end = text.indexOfAny(noteBoundary, amount.range.last + 1).takeIf { it >= 0 } ?: text.length
            val paid = cleanedRange(start, end)
            val paymentLead = text.substring(start, amount.range.first)
            val isCombined = combinedCost.containsMatchIn(paymentLead)
            val ride = if (paid == "车费") fragments.takeWhile { it != paid }.singleOrNull(::isFareActivity) else null
            val specific = ride?.filterNot(Char::isWhitespace) ?: if (isGenericVoiceActivity(paid) && start > 0 && !isCombined) {
                cleanedRange(text.lastIndexOfAny(noteBoundary, start - 2) + 1, start - 1)
            } else paid
            fragments.singleOrNull { it.filterNot(Char::isWhitespace) == specific }?.let {
                it to (ride != null || (!isCombined && specific == paid && explicitPurchaseCost.containsMatchIn(paymentLead)))
            }
        }
        val full = fragments.joinToString("，")
            .take(MAX_VOICE_NOTE_LENGTH)
            .trimEnd { it.isWhitespace() || it == '，' || it.isHighSurrogate() }
        return ActivityNote(full, payment?.first?.takeIf { it.length <= MAX_VOICE_NOTE_LENGTH }, payment?.second == true, heading != null)
    }

    private fun affirmedText(text: String) = spokenCorrection.replace(text) { it.groupValues[1] + it.groupValues[2] }

    private fun hasPendingPayment(text: String, amount: Amount, kind: String): Boolean {
        if ((kind == "income" || kind == "refund") && incomingFundsNotSettled.containsMatchIn(text)) return true
        val start = text.lastIndexOfAny(noteBoundary, amount.range.first - 1) + 1
        val next = text.indexOfAny(noteBoundary, amount.range.last + 1)
        val end = if (next < 0) text.length else next
        val clause = text.substring(start, end)
        val lead = text.substring(start, amount.range.first)
        if (debitDenied.containsMatchIn(clause)) return true
        if ("扣款" in lead) {
            val following = text.substring(end).trimStart(*noteBoundary)
            if (debitDenied.matches(following) || debitCorrection.containsMatchIn(following)) return true
        }
        if (quoteLead.containsMatchIn(lead) && replacementNotPerformed.find(text, end) != null) return true
        if (!pendingPayment.containsMatchIn(text)) return false
        val paid = settledPayment.findAll(text, start).lastOrNull { it.range.first < end }
        return paid == null || pendingPayment.findAll(text, paid.range.last + 1).any { it.range.first < end }
    }

    fun withVerifiedActivity(draft: VoiceDraft, note: String, categories: List<Category>): VoiceDraft {
        val updated = draft.copy(note = note)
        if (updated.kind == "transfer") return updated
        val heading = Normalizer.normalize(draft.source, Normalizer.Form.NFKC).substringBefore(':', "").trim()
        val (selected, parent) = matchCategory(note.filterNot(Char::isWhitespace), draft.kind, categories)
        if (draft.fallbackCategory == null && selected?.id != draft.category) return draft
        if (categories.any { it.type == categoryType(draft.kind) && (it.name == heading || it.parentName == heading) }) return updated
        return if (selected == null) updated.withCategoryFallback(categories, parent)
        else updated.copy(category = selected.id, parent = null, fallbackCategory = null)
    }

    fun explicitKind(text: String): String? = when {
        Regex("退款|退回|退了|退给我").containsMatchIn(text) -> "refund"
        Regex("收到|入账|收入|(?:工资|薪水|奖金).*到账|到账.*(?:工资|薪水|奖金)").containsMatchIn(text) -> "income"
        Regex("转账|转入|转出").containsMatchIn(text) -> "transfer"
        "到账" in text || "实收" in text -> "income"
        Regex("花了|花费|付了|支出|买了|实付").containsMatchIn(text) -> "expense"
        else -> null
    }

    fun categoryType(kind: String) = if (kind == "income") "income" else "expense"

    fun isSpecificParent(name: String): Boolean =
        name.isNotBlank() && name !in listOf(OTHER_CATEGORY, "其他收入", "其他支出")

    private fun categoryWords(category: Category): Pair<String, List<String>> {
        val exact = category.childName.ifBlank { category.name }
        val aliasKey = when {
            category.parentName == "交通" && exact == "公共交通" -> "bus"
            category.parentName == "交通" && exact == "打车" -> "taxi"
            category.parentName == "购物" && exact == "数码" -> "digital"
            category.parentName == "医疗健康" && exact == "保险" -> "health-insurance"
            exact == "医疗健康" -> "health"
            else -> category.id
        }
        return aliasKey to (listOf(exact) + aliases[aliasKey].orEmpty())
    }

    private fun categoryMatchLength(category: Category, text: String): Int? {
        val (aliasKey, words) = categoryWords(category)
        val matchText = if (aliasKey == "bus") transitStations.replace(text, " ") else text
        val availableWords = if (aliasKey == "digital" && telecomCharges.containsMatchIn(text)) words.take(1) else words
        return availableWords.filter { it.length >= 2 && matchText.contains(it, ignoreCase = true) }
            .maxOfOrNull(String::length)
    }

    private fun matchCategory(text: String, kind: String, categories: List<Category>): Pair<Category?, String?> {
        if (kind == "transfer") return null to null
        val eligible = categories.filter { it.type == categoryType(kind) }
        val groupsWithChildren = eligible.filter { it.childName.isNotEmpty() }.map(Category::parentName).toSet()
        val exact = eligible.mapNotNull { category ->
            if (category.childName == OTHER_CATEGORY) return@mapNotNull null
            if (category.childName.isEmpty() &&
                (!isSpecificParent(category.parentName) || category.parentName in groupsWithChildren)) {
                return@mapNotNull null
            }
            categoryMatchLength(category, text)?.let { category to it }
        }
        val exactLeaves = exact.filter { it.first.childName.isNotEmpty() }
        val candidates = exactLeaves.ifEmpty { exact }
        val best = candidates.maxOfOrNull { it.second }
        val bestMatches = candidates.filter { it.second == best }
        val matched = bestMatches.singleOrNull()?.first ?: bestMatches.singleOrNull { (category, length) ->
            val label = category.childName.ifBlank { category.name }
            label.length == length && text.contains(label, ignoreCase = true) &&
                bestMatches.all { it.first.parentName == category.parentName }
        }?.first
        if (matched != null && matched.childName.isNotBlank()) return matched to null

        val parents = eligible.map(Category::parentName).distinct().filter(::isSpecificParent)
        val parent = matched?.parentName ?: parents.singleOrNull(text::contains)
            ?: parents.singleOrNull { parentAliases[it].orEmpty().any(text::contains) }
        return null to parent
    }

    private fun findAmounts(text: String): List<Amount> {
        val matches = mutableListOf<Amount>()
        fun add(range: IntRange, value: BigDecimal?, hasCurrency: Boolean = false) {
            if (matches.any { it.range.first <= range.last && range.first <= it.range.last }) return
            val start = (range.first - 6).coerceAtLeast(0)
            val before = text.substring(start, range.first).trimEnd()
            val nonNegative = before.lastOrNull()?.let { it !in "-−负" } ?: true
            val cents = value?.takeIf { nonNegative }
                ?.let { runCatching { parseAmount(it.stripTrailingZeros().toPlainString()) }.getOrNull() }
            matches += Amount(range, cents, totalWords.findAll(before).lastOrNull()?.range?.last == before.lastIndex, hasCurrency)
        }
        yuan.findAll(text).forEach { match ->
            // “三块蛋糕” contains an item count, even if the sentence mentions buying it.
            val tail = text.substring(match.range.last + 1)
            val lead = text.substring(0, match.range.first).trimEnd()
            val cashTail = cashAmountTail.containsMatchIn(tail)
            val confirmedCash = cashTail && cashAmountLead.containsMatchIn(lead)
            val bareBlock = match.value.endsWith("块")
            val impliedChange = match.groups["spoken"] != null
            val hasCurrency = when {
                cashTail && (impliedChange || bareBlock) -> confirmedCash
                impliedChange && purchaseAfterAmount.containsMatchIn(tail) -> moneyBefore.containsMatchIn(lead)
                !bareBlock -> true
                else -> bareBlockTail.containsMatchIn(tail) ||
                    ((tail.startsWith('到') || tail.startsWith('至')) && transferAmountLead.containsMatchIn(lead))
            }
            if (hasCurrency) add(match.range, yuanValue(match), hasCurrency = true)
        }
        change.findAll(text).forEach { match ->
            val before = text.substring(0, match.range.first).trimEnd()
            if (before.isEmpty() || moneyBefore.containsMatchIn(before) || match.value.startsWith('¥') ||
                match.value.endsWith("钱") || match.value.any { it == '角' || it == '毛' }) {
                add(match.range, changeValue(match.value), hasCurrency = true)
            }
        }
        bare.findAll(text).forEach { match ->
            // A trailing number can be part of a product name, such as iPhone 15.
            if (!modelPrefix.containsMatchIn(text.substring(0, match.range.first).trimEnd())) {
                add(match.range, number(match.value))
            }
        }
        moneyLead.findAll(text).forEach { match ->
            val value = requireNotNull(match.groups[1])
            // An unfinished currency phrase can be a transcription error.
            if (text.getOrNull(value.range.last + 1)?.let { it in "买吃喝坐打给转" } == true) {
                add(value.range, number(value.value))
            }
        }
        return matches
    }

    private fun yuanValue(match: MatchResult): BigDecimal? {
        val (whole, change, spoken, prefixed) = match.destructured
        val value = number(whole.ifEmpty { prefixed }) ?: return null
        if (change.isEmpty() && spoken.isEmpty()) return value
        if (value.scale() > 0) return null
        val fraction = if (change.isNotEmpty()) changeValue(change) else number(spoken)?.movePointLeft(spoken.length)
        return fraction?.add(value)
    }

    private fun changeValue(text: String): BigDecimal? {
        var value = BigDecimal.ZERO
        for (match in changeUnit.findAll(text)) {
            val (amount, unit) = match.destructured
            val unitValue = number(amount) ?: return null
            value += unitValue.movePointLeft(if (unit == "分") 2 else 1)
        }
        val implicitFen = text.lastOrNull()?.let(::digit) ?: 0
        return value + BigDecimal.valueOf(implicitFen.toLong(), 2)
    }

    private fun digit(ch: Char): Int? = ch.digitToIntOrNull() ?: digits[ch]

    private fun number(value: String): BigDecimal? {
        value.toBigDecimalOrNull()?.let { return it }
        val parts = value.replace('点', '.').split('.')
        if (parts.size > 2) return null
        val whole = integer(parts[0]) ?: return null
        if (parts.size == 1) return BigDecimal.valueOf(whole)
        val fraction = parts[1].map { digit(it) ?: return null }.joinToString("")
        return "$whole.$fraction".toBigDecimalOrNull()
    }

    internal fun integer(value: String): Long? {
        val decimal = value.map { digit(it) }
        if (decimal.all { it != null }) return decimal.joinToString("").toLongOrNull()
        if (Regex("[百千万亿][一二两三四五六七八九]$").containsMatchIn(value)) return null
        var number = 0L
        var section = 0L
        var pending: Long? = null
        var previousUnit = 10_000
        for (ch in value) {
            val current = digit(ch)
            val unit = units[ch]
            when {
                current != null -> {
                    if (pending != null && pending != 0L) return null
                    pending = current.toLong()
                }
                unit != null -> {
                    if (unit >= previousUnit) return null
                    section += (pending ?: 1) * unit
                    pending = null
                    previousUnit = unit
                }
                ch == '万' || ch == '亿' -> {
                    val scale = if (ch == '万') 10_000L else 100_000_000L
                    val block = section + (pending ?: 0)
                    if (block == 0L || (ch == '万' && number % 100_000_000L != 0L)) return null
                    number = if (ch == '亿') (number + block) * scale else number + block * scale
                    if (number > 9_999_999_999L) return null
                    section = 0
                    pending = null
                    previousUnit = 10_000
                }
                else -> return null
            }
        }
        return number + section + (pending ?: 0)
    }

    private fun dateOf(text: String, today: LocalDate): LocalDate? = when {
        text == "大前天" -> today.minusDays(3)
        text == "前天" -> today.minusDays(2)
        text.startsWith("昨") -> today.minusDays(1)
        text.startsWith("今") -> today
        text.first() in "上本这" -> {
            val offset = "一二三四五六日天".indexOf(text.last()).coerceAtMost(6)
            val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            (if (text.startsWith("上")) monday.minusWeeks(1) else monday).plusDays(offset.toLong())
        }
        else -> runCatching {
            val values = text.split(Regex("[-年月日号]")).filter(String::isNotEmpty).map { requireNotNull(integer(it)).toInt() }
            if (values.size == 3) LocalDate.of(values[0], values[1], values[2])
            else LocalDate.of(today.year, values[0], values[1])
        }.getOrNull()
    }
}
