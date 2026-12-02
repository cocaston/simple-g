package org.example.suiji

import java.math.BigDecimal
import java.text.Normalizer
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters

internal data class VoiceDraft(
    val source: String,
    val kind: String,
    val cents: Long?,
    val date: LocalDate,
    val category: String = "",
    val parent: String? = null,
    val note: String,
    val issue: String? = null,
    val hasSeveralEntries: Boolean = false,
)

internal object VoiceDraftParser {
    private const val CN_DIGITS = "零〇一二两三四五六七八九"
    private const val NUMERALS = "0-9零〇一二两三四五六七八九十百千万亿"
    private const val NUMBER = "[$NUMERALS]+(?:[.点][0-9$CN_DIGITS]+)?"
    private val digits = mapOf('零' to 0, '〇' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3,
        '四' to 4, '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9)
    private val units = mapOf('十' to 10, '百' to 100, '千' to 1000)
    private val datePattern = Regex(
        """(?:\d{4}年)?[$NUMERALS]{1,3}月[$NUMERALS]{1,3}[号日]|\d{4}-\d{1,2}-\d{1,2}|上(?:周|星期)[一二三四五六日天]|前天|昨天|昨晚|今天|今早|今晚"""
    )
    private val yuan = Regex("""¥($NUMBER)|($NUMBER)(?:元|块钱?)(?:([0-9$CN_DIGITS])(?:角|毛)?(?:([0-9$CN_DIGITS])分)?)?""")
    private val bare = Regex("""$NUMBER(?=(?:左右|整|吧)?(?:[，,。；;、！？!?]|又|再|$))""")
    private val moneyLead = Regex("""(?:花了?|支出|实付|付了|收到|收入|退款|退了|到了|一共|总共|合计|总额|转了)($NUMBER)""")
    private val totalWords = Regex("一共|总共|合计|总额|实付")
    private val explicitSeveral = Regex("[两二三四五六七八九十2-9]笔")
    private val perUnit = Regex("每[杯份件个张人斤]|单价")
    private val noteSeparators = Regex("[,。;、!?\\r\\n]+")
    private val noteIntro = Regex("^(?:(?:(?:帮我|给我)?记(?:一笔|一下|个账)|刚才|刚刚|早上|上午|中午|下午|晚上|收到|收了|买了)[\\s:]*)+")
    private val noteAmountPrefix = Regex(
        "(?:(?:一共|总共|合计|总额|每[杯份件个张人斤]|单价|人民币|" +
            "(?:平台|商家)?(?:给我)?(?:退款|退了|退回|退给我)|" +
            "(?:后来|然后|最后)?(?:刷卡|扫码)?(?:花费了?|花了|支付了?|付了|实付|收到|转了))[:\\s]*)+[-−负]?$"
    )
    private val noteAmountSuffix = Regex("^(?:左右|整|吧)")
    private val aliases = mapOf(
        "food" to listOf("早饭", "早餐", "午饭", "午餐", "晚饭", "晚餐", "吃饭", "聚餐", "堂食", "外卖"),
        "drink" to listOf("奶茶", "咖啡", "饮料"), "snack" to listOf("零食", "薯片"),
        "bus" to listOf("公交", "地铁", "公交车"), "taxi" to listOf("打车", "出租车", "网约车", "滴滴"),
        "grocery" to listOf("日用品", "纸巾", "洗衣液"), "clothes" to listOf("衣服", "鞋子"),
        "house" to listOf("房租", "水费", "电费"), "fun" to listOf("电影", "娱乐"),
        "health" to listOf("看病", "挂号", "买药"), "salary" to listOf("工资", "薪水"),
        "bonus" to listOf("奖金", "年终奖"), "parttime" to listOf("兼职", "稿费"),
    )

    private data class Amount(val range: IntRange, val cents: Long?, val total: Boolean)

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
            totals.size == 1 -> totals.single().cents
            perUnit.containsMatchIn(text) -> null
            else -> amounts.singleOrNull()?.cents
        }
        val date = dates.singleOrNull()?.let { dateOf(it.value, today) }
        val kind = explicitKind(text) ?: "expense"
        val selected = matchedCategory(text, kind, categories)
        val parent = if (kind != "transfer" && selected == null) {
            categories.filter { it.type == categoryType(kind) }.map(Category::parentName).distinct()
                .singleOrNull { it.isNotBlank() && text.contains(it) }
        } else null
        return VoiceDraft(source, kind, amount, date ?: selectedDay ?: today,
            selected?.id.orEmpty(), parent, activityNote(normalized, text, dates, amounts, categories),
            issue = when {
                hasMultiple -> "听到多个金额。请在原文里保留要记的一笔。"
                amount == null -> "请核对并填写金额。"
                dates.isNotEmpty() && date == null -> "原文日期需要核对，请确认记账日期。"
                parent != null -> "请在「$parent」下选择子类。"
                else -> null
            },
            hasSeveralEntries = hasMultiple,
        )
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

    private fun matchedCategory(text: String, kind: String, categories: List<Category>): Category? {
        if (kind == "transfer") return null
        val groupsWithChildren = categories.filter { it.type == categoryType(kind) && it.childName.isNotEmpty() }
            .map(Category::parentName).toSet()
        val scored = categories.filter { it.type == categoryType(kind) }.mapNotNull { c ->
            if (c.childName.isEmpty() && c.name in groupsWithChildren) return@mapNotNull null
            val exact = c.childName.ifBlank { c.name }
            val length = (listOf(exact) + aliases[c.id].orEmpty()).filter { it.length >= 2 && text.contains(it) }
                .maxOfOrNull(String::length)
            length?.let { c to it }
        }
        val best = scored.maxOfOrNull { it.second } ?: return null
        return scored.filter { it.second == best }.singleOrNull()?.first
    }

    private fun findAmounts(text: String): List<Amount> {
        val matches = mutableListOf<Amount>()
        fun add(range: IntRange, value: BigDecimal?) {
            if (matches.any { it.range.first <= range.last && range.first <= it.range.last }) return
            val start = (range.first - 6).coerceAtLeast(0)
            val before = text.substring(start, range.first).trimEnd()
            val nonNegative = before.lastOrNull()?.let { it !in "-−负" } ?: true
            val cents = value?.takeIf { nonNegative }
                ?.let { runCatching { parseAmount(it.stripTrailingZeros().toPlainString()) }.getOrNull() }
            matches += Amount(range, cents, totalWords.findAll(before).lastOrNull()?.range?.last == before.lastIndex)
        }
        yuan.findAll(text).forEach { match ->
            val fraction = match.groupValues[3].firstOrNull()?.let(::digit)
            val subfraction = match.groupValues[4].firstOrNull()?.let(::digit) ?: 0
            val value = number(match.groupValues[1].ifEmpty { match.groupValues[2] })
            add(match.range, if (fraction == null) value else value?.takeIf { it.scale() <= 0 }
                ?.add(BigDecimal.valueOf((fraction * 10 + subfraction).toLong(), 2)))
        }
        bare.findAll(text).forEach { add(it.range, number(it.value)) }
        moneyLead.findAll(text).forEach { match ->
            val value = requireNotNull(match.groups[1])
            // An unfinished currency phrase can be a transcription error.
            if (text.getOrNull(value.range.last + 1)?.let { it in "买吃喝坐打给转" } == true) {
                add(value.range, number(value.value))
            }
        }
        return matches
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
