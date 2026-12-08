package org.example.suiji

internal const val MAX_VOICE_NOTE_LENGTH = 64

// 同义词归一后，仍按原顺序核对动作、对象和限定信息。
private val noteSynonyms = mapOf(
    "电瓶车" to "电动自行车",
    "公共汽车" to "公交车",
    "的士" to "出租车",
    "飞机票" to "机票",
    "铁路车票" to "火车票",
    "西红柿" to "番茄",
    "马铃薯" to "土豆",
    "排插" to "插线板",
    "空调机" to "空调",
    "交纳" to "缴纳",
)

private val knownTerms = Regex((noteSynonyms.keys + noteSynonyms.values).sortedByDescending(String::length)
    .joinToString("|", transform = Regex::escape))

private fun canonicalTerm(term: String) = noteSynonyms[term] ?: term

internal fun noteMeaning(note: String) = knownTerms.replace(note) { canonicalTerm(it.value) }

private fun noteTerms(note: String) = knownTerms.findAll(note).map { canonicalTerm(it.value) }.groupingBy { it }.eachCount()

internal fun acceptedVoiceNote(note: String, suggestedSpelling: String, modelResult: String): String? {
    val result = modelResult.trim().trimEnd('。', '.').trimEnd()
    if (result.length !in 1..MAX_VOICE_NOTE_LENGTH) return null
    val meaning = noteMeaning(result)
    if (meaning == noteMeaning(note)) return result
    if (meaning != noteMeaning(suggestedSpelling)) return null

    val correctedTerms = noteTerms(suggestedSpelling)
    return result.takeIf { noteTerms(note).all { (term, count) -> (correctedTerms[term] ?: 0) >= count } }
}

private val spokenConnectors = Regex("(?=(?:然后|后来|之后|接着|顺手|顺便))")
private val travelHome = Regex("(打车|坐车|乘车|骑车|坐公交|乘公交|坐地铁|乘地铁|骑共享单车)到家$")
private val fareActivity = Regex("打车|网约车|出租车|(?:坐|搭|乘)(?:公交|地铁|高铁|动车|火车|客车|巴士|车)")
private val paymentProcedure = Regex(
    "(?<=[费款钱租账票单])(?:的时候|时)[\\p{IsHan}]{0,12}?" +
        "(?:换了|更换了?|改了|更新了?|重新贴了)(?:收款码|二维码|收款方式|收款账号|支付方式)$"
)
private val genericActivity = Regex("^(?:我)?(?:一共|总共|最后|最终|实际|后来)?(?:金额|费用|车费|尾款|押金|付款|实付|扣款|支付|退款|到账|客服|平台|商家|司机)?$")

internal fun normalizeVoiceTravel(note: String): String = travelHome.replace(note) { "${it.groupValues[1]}回家" }

internal fun isFareActivity(note: String): Boolean = fareActivity.containsMatchIn(note)

internal fun removePaymentProcedure(note: String): String = note.replace(paymentProcedure, "")

internal fun isGenericVoiceActivity(note: String): Boolean = genericActivity.matches(note.filterNot(Char::isWhitespace))

internal fun VoiceDraft.activityFragments(): List<String> {
    val parts = if ('，' in note) note.split('，') else note.split(spokenConnectors)
    return parts.map(String::trim).filterNot(::isGenericVoiceActivity).distinct().takeIf { it.size in 2..5 }.orEmpty()
}

internal suspend fun VoiceDraft.selectActivity(fragments: List<String>,
    describe: suspend (String) -> String,
    copyFragment: suspend (String) -> String,
): String? {
    if (fragments.isEmpty()) return null
    val raw = source.replace('\n', ' ').take(350)
    val question = when (kind) {
        "income" -> "这笔收入来自哪件事或哪项款项？"
        "refund" -> "这笔退款退的是什么？"
        "transfer" -> "这笔转账是为了哪件事？"
        else -> "这笔钱花在了哪件事上？"
    }
    val description = describe("原话：$raw\n问题：$question").trim().trimEnd('。', '！', '.')
    val words = noteMeaning(description).filter(Char::isLetterOrDigit)
    if (words.length !in 2..MAX_VOICE_NOTE_LENGTH || '\n' in description) return null

    val choices = fragments.associateWith { noteMeaning(it).filter(Char::isLetterOrDigit) }
    val exact = choices.filterValues { it.isNotBlank() && (it in words || words in it) }.keys
    if (exact.size > 1) return null
    val ending = choices.filterValues { it.endsWith(words.takeLast(2)) }.keys
    val overlap = words.windowed(2).toSet()
    val matched = exact.singleOrNull() ?: ending.singleOrNull() ?: choices.mapValues { (_, candidate) ->
        candidate.windowed(2).toSet().count(overlap::contains)
    }.let { scores ->
        val best = scores.values.maxOrNull() ?: 0
        scores.keys.singleOrNull { best > 0 && scores[it] == best }
    } ?: return null

    suspend fun copyFrom(ordered: List<String>): String? {
        val numbered = ordered.mapIndexed { index, part -> "${index + 1}. $part" }
        val input = "原话：$raw\n片段：\n${numbered.joinToString("\n")}\n最相关的片段："
        val answer = copyFragment(input).trim().trimEnd('。', '.')
        return ordered.firstOrNull { answer == it } ?: ordered.getOrNull(numbered.indexOf(answer))
    }
    val confirmed = copyFrom(fragments) ?: copyFrom(fragments.reversed())
    return matched.takeIf { it == confirmed }
}
