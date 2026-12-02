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
        val group = preferredParent?.takeIf { it.length in 1..77 } ?: OTHER_CATEGORY
        val type = VoiceDraftParser.categoryType(kind)
        val existing = categories.firstOrNull {
            it.type == type && it.parentName == group && it.childName == OTHER_CATEGORY
        }
        val name = "$group / $OTHER_CATEGORY".takeIf { it.length <= 80 } ?: "$group/$OTHER_CATEGORY"
        val staged = fallbackCategory?.takeIf { it.version == 0 && it.name == name && it.type == type }
        val fallback = existing ?: staged ?: Category(UUID.randomUUID().toString(), name, type, version = 0)
        return copy(category = fallback.id, parent = preferredParent, fallbackCategory = fallback)
    }
}

internal object VoiceDraftParser {
    private const val CN_DIGITS = "零〇一二两三四五六七八九"
    private const val NUMERALS = "0-9零〇一二两三四五六七八九十百千万亿"
    private const val INTEGER = "[$NUMERALS]+"
    private const val NUMBER = "$INTEGER(?:[.点][0-9$CN_DIGITS]+)?"
    private const val CHANGE = "(?:$NUMBER[角毛](?:${NUMBER}分)?|${NUMBER}分)钱?"
    private const val AMOUNT_END = "(?=(?:左右|整|吧)?(?:[,。;、!?]|又|再|$))"
    private const val MONEY_VERB = "(?:花了?|支出|实付|付了|收到|收入|退款|退了|到了|一共|总共|合计|总额|转了)"
    private val digits = mapOf('零' to 0, '〇' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3,
        '四' to 4, '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9)
    private val units = mapOf('十' to 10, '百' to 100, '千' to 1000)
    private val datePattern = Regex(
        """(?:\d{4}年)?[$NUMERALS]{1,3}月[$NUMERALS]{1,3}[号日]|\d{4}-\d{1,2}-\d{1,2}|上(?:周|星期)[一二三四五六日天]|前天|昨天|昨晚|今天|今早|今晚"""
    )
    private val yuan = Regex("""¥?($NUMBER)(?:元|块钱?)(?:($CHANGE)|([0-9$CN_DIGITS])(?![$NUMERALS.点角毛分]))?|¥($NUMBER)(?![$NUMERALS.点角毛分])""")
    private val bareBlockTail = Regex("^(?:[\\s,。;、!?]|$|左右|整|吧|又|再|然后|[买购吃喝坐打给转])")
    private val change = Regex("(?<![$NUMERALS.点])¥?$CHANGE$AMOUNT_END")
    private val changeUnit = Regex("($NUMBER)([角毛分])")
    private val bare = Regex("$NUMBER$AMOUNT_END")
    private val modelPrefix = Regex("[A-Za-z][A-Za-z0-9._+#-]*$|型号$")
    private val moneyLead = Regex("$MONEY_VERB($NUMBER)")
    private val moneyBefore = Regex("$MONEY_VERB$")
    private val totalWords = Regex("一共|总共|合计|总额|实付")
    private val explicitSeveral = Regex("[两二三四五六七八九十2-9]笔")
    private val perUnit = Regex("每[杯份件个张人斤]|单价")
    private val uncertainPayment = Regex("(?:^|[,。;、])(?:明天|后天|下周)|没(?:有)?(?:花|付|买|收到)|未支付|多少钱|要不要|吗[?。]?$|[?]$")
    private val noteSeparators = Regex("[,。;、!?\\r\\n]+")
    private val noteIntro = Regex("^(?:(?:(?:帮我|给我)?记(?:一笔|一下|个账)|刚才|刚刚|早上|上午|中午|下午|晚上|收到|收了|买了)[\\s:]*)+")
    private val noteAmountPrefix = Regex(
        "(?:(?:一共|总共|合计|总额|每[杯份件个张人斤]|单价|人民币|" +
            "(?:平台|商家)?(?:给我)?(?:退款|退了|退回|退给我)|" +
            "(?:后来|然后|最后)?(?:刷卡|扫码)?(?:花费了?|花了|用了|支付了?|付了|实付|收到|转了))[:\\s]*)+[-−负]?$"
    )
    private val noteAmountSuffix = Regex("^(?:左右|整|吧)")
    private val publicTransport = listOf("公交", "公交车", "地铁", "高铁", "动车", "火车")
    private val healthActivities = listOf("看病", "挂号", "买药", "保险", "保费", "医保")
    private val transitStations = Regex("(?:公交车?|地铁|高铁|动车|火车)站")
    private val aliases = mapOf(
        "food" to listOf("早饭", "早餐", "午饭", "午餐", "晚饭", "晚餐", "吃饭", "聚餐", "堂食", "外卖"),
        "drink" to listOf("奶茶", "咖啡", "饮料"), "snack" to listOf("零食", "薯片"),
        "bus" to publicTransport, "taxi" to listOf("打车", "出租车", "网约车", "滴滴"),
        "grocery" to listOf("日用品", "纸巾", "洗衣液"), "clothes" to listOf("衣服", "鞋子"),
        "house" to listOf("房租", "水费", "电费"), "fun" to listOf("电影", "娱乐"),
        "health" to healthActivities, "salary" to listOf("工资", "薪水"),
        "bonus" to listOf("奖金", "年终奖"), "parttime" to listOf("兼职", "稿费"),
    )
    private val parentAliases = mapOf(
        "交通" to publicTransport + listOf("机票", "停车", "过路费"),
        "医疗健康" to healthActivities,
    )

    private data class Amount(val range: IntRange, val cents: Long?, val total: Boolean, val hasCurrency: Boolean)

    fun parse(source: String, today: LocalDate, selectedDay: LocalDate?, categories: List<Category>): VoiceDraft {
        val normalized = Normalizer.normalize(source, Normalizer.Form.NFKC)
        val text = normalized.filterNot(Char::isWhitespace)
        val dates = datePattern.findAll(text).toList()
        val withoutDates = StringBuilder(text).apply {
            for (match in dates) for (i in match.range) setCharAt(i, ' ')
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
        val matched = matchedCategory(text, kind, categories)
        val selected = matched?.takeIf { it.childName.isNotBlank() }
        val parent = if (kind != "transfer" && selected == null) {
            val parents = categories.filter { it.type == categoryType(kind) }
                .map(Category::parentName).distinct().filter(::isSpecificParent)
            matched?.parentName ?: parents.singleOrNull(text::contains)
                ?: parents.singleOrNull { parentAliases[it].orEmpty().any(text::contains) }
        } else null
        val draft = VoiceDraft(source, kind, amount?.cents, date ?: selectedDay ?: today,
            selected?.id.orEmpty(), parent, activityNote(normalized, text, dates, amounts, categories),
            hasSeveralEntries = hasMultiple,
            readyToSave = amount?.cents != null && (dates.isEmpty() || date != null) &&
                (amount.hasCurrency || explicitKind != null || selected != null || parent != null) &&
                !uncertainPayment.containsMatchIn(text),
        )
        return if (kind != "transfer" && !hasMultiple && selected == null) draft.withCategoryFallback(categories) else draft
    }

    fun categoryChoices(draft: VoiceDraft, categories: List<Category>): List<Category> {
        if (draft.fallbackCategory == null) return emptyList()
        val type = categoryType(draft.kind)
        val text = Normalizer.normalize(draft.source, Normalizer.Form.NFKC).filterNot(Char::isWhitespace)
        val eligible = categories.filter { it.type == type && (draft.parent == null || it.parentName == draft.parent) }
        val leaves = eligible.filter {
            it.childName.isNotBlank() && it.childName != OTHER_CATEGORY && categoryMatchLength(it, text) != null
        }
        val groups = if (draft.parent == null) {
            eligible.map(Category::parentName).distinct().filter { name ->
                isSpecificParent(name) && (text.contains(name) || parentAliases[name].orEmpty().any(text::contains))
            }
        } else emptyList()
        return (leaves + groups.map { Category("", "$it / $OTHER_CATEGORY", type, version = 0) }).take(36)
    }

    private fun activityNote(
        normalized: String,
        text: String,
        dates: List<MatchResult>,
        amounts: List<Amount>,
        categories: List<Category>,
    ): String {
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
        val heading = remaining.substringBefore(':', "").trim()
        val activity = if (heading in kinds.values ||
            categories.any { heading == it.name || heading == it.parentName }) remaining.substringAfter(':')
        else remaining
        return activity.split(noteSeparators)
            .map { it.trim().replace(noteIntro, "").trim { char -> char.isWhitespace() || char == '.' } }
            .filter(String::isNotEmpty)
            .joinToString("，")
            .take(64)
            .trimEnd { it.isWhitespace() || it == '，' || it.isHighSurrogate() }
    }

    fun explicitKind(text: String): String? = when {
        Regex("退款|退回|退了|退给我").containsMatchIn(text) -> "refund"
        Regex("收到|入账|收入|(?:工资|薪水|奖金).*到账|到账.*(?:工资|薪水|奖金)").containsMatchIn(text) -> "income"
        Regex("转账|转入|转出").containsMatchIn(text) -> "transfer"
        Regex("花了|花费|付了|支出|买了|实付").containsMatchIn(text) -> "expense"
        else -> null
    }

    fun categoryType(kind: String) = if (kind == "income") "income" else "expense"

    private fun isSpecificParent(name: String): Boolean =
        name.isNotBlank() && name !in listOf(OTHER_CATEGORY, "其他收入", "其他支出")

    private fun categoryMatchLength(category: Category, text: String): Int? {
        val exact = category.childName.ifBlank { category.name }
        val aliasKey = when {
            category.parentName == "交通" && exact == "公共交通" -> "bus"
            category.parentName == "交通" && exact == "打车" -> "taxi"
            exact == "医疗健康" -> "health"
            else -> category.id
        }
        val matchText = if (aliasKey == "bus") transitStations.replace(text, " ") else text
        return (listOf(exact) + aliases[aliasKey].orEmpty()).filter { it.length >= 2 && matchText.contains(it) }
            .maxOfOrNull(String::length)
    }

    private fun matchedCategory(text: String, kind: String, categories: List<Category>): Category? {
        if (kind == "transfer") return null
        val groupsWithChildren = categories.filter { it.type == categoryType(kind) && it.childName.isNotEmpty() }
            .map(Category::parentName).toSet()
        val scored = categories.filter { it.type == categoryType(kind) }.mapNotNull { c ->
            if (c.childName == OTHER_CATEGORY) return@mapNotNull null
            if (c.childName.isEmpty() && (!isSpecificParent(c.parentName) || c.parentName in groupsWithChildren)) {
                return@mapNotNull null
            }
            categoryMatchLength(c, text)?.let { c to it }
        }
        val leaves = scored.filter { it.first.childName.isNotEmpty() }
        val candidates = leaves.ifEmpty { scored }
        val best = candidates.maxOfOrNull { it.second } ?: return null
        return candidates.filter { it.second == best }.singleOrNull()?.first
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
            val hasCurrency = !match.value.endsWith("块") || bareBlockTail.containsMatchIn(text.substring(match.range.last + 1))
            add(match.range, if (hasCurrency) yuanValue(match) else null, hasCurrency)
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
        val fraction = if (change.isNotEmpty()) changeValue(change)
        else digit(spoken.single())?.let { BigDecimal.valueOf(it.toLong(), 1) }
        return fraction?.add(value)
    }

    private fun changeValue(text: String): BigDecimal? {
        var value = BigDecimal.ZERO
        for (match in changeUnit.findAll(text)) {
            val (amount, unit) = match.destructured
            val unitValue = number(amount) ?: return null
            value += unitValue.movePointLeft(if (unit == "分") 2 else 1)
        }
        return value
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

    private fun integer(value: String): Long? {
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
        text == "前天" -> today.minusDays(2)
        text.startsWith("昨") -> today.minusDays(1)
        text.startsWith("今") -> today
        text.startsWith("上") -> {
            val offset = "一二三四五六日天".indexOf(text.last()).coerceAtMost(6)
            today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).minusWeeks(1).plusDays(offset.toLong())
        }
        else -> runCatching {
            val values = text.split(Regex("[-年月日号]")).filter(String::isNotEmpty).map { requireNotNull(integer(it)).toInt() }
            if (values.size == 3) LocalDate.of(values[0], values[1], values[2])
            else LocalDate.of(today.year, values[0], values[1])
        }.getOrNull()
    }
}
