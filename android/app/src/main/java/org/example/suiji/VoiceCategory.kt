package org.example.suiji

internal data class VoiceSpelling(val original: String, val replacement: String, val sameSound: Boolean) {
    fun apply(note: String): String = note.replaceFirst(original, replacement)
}

internal data class VoiceParentChoice(val name: String, val evidence: String, val spelling: VoiceSpelling? = null)

private val hanWords = Regex("\\p{IsHan}+")

internal fun voiceSpellings(note: String, terms: Collection<String>, pronunciation: ((Char) -> String)?): List<VoiceSpelling> {
    val words = hanWords.findAll(note).map(MatchResult::value).toList()
    return terms.asSequence().distinct().filter { it.length >= 3 && hanWords.matches(it) && it !in note }
        .flatMap { term -> words.asSequence().flatMap { word -> wordSpellings(word, term, pronunciation) } }
        .distinct().toList()
}

private fun wordSpellings(word: String, term: String, pronunciation: ((Char) -> String)?) = sequence {
    for (length in (term.length - 1)..(term.length + 1)) {
        for (start in 0..word.length - length) {
            val fragment = word.substring(start, start + length)
            val sameSound = soundsLike(fragment, term, pronunciation)
            if (sameSound || hasOneInternalEdit(fragment, term)) {
                yield(VoiceSpelling(fragment, term, sameSound))
            }
        }
    }
}

private fun soundsLike(fragment: String, term: String, pronunciation: ((Char) -> String)?): Boolean {
    if (pronunciation == null || fragment.length != term.length) return false
    val changed = term.indices.singleOrNull { fragment[it] != term[it] } ?: return false
    val spoken = pronunciation(fragment[changed])
    return spoken.isNotBlank() && spoken == pronunciation(term[changed])
}

private fun hasOneInternalEdit(fragment: String, term: String): Boolean {
    if (term.length < 4 || fragment.first() != term.first() || fragment.last() != term.last()) return false
    if (fragment.length == term.length) {
        val first = term.indices.firstOrNull { fragment[it] != term[it] } ?: return false
        return first + 1 < term.lastIndex && fragment[first] == term[first + 1] && fragment[first + 1] == term[first] &&
            fragment.regionMatches(first + 2, term, first + 2, term.length - first - 2)
    }
    val (shorter, longer) = if (fragment.length < term.length) fragment to term else term to fragment
    val extra = shorter.indices.firstOrNull { shorter[it] != longer[it] } ?: return false
    return longer.regionMatches(extra + 1, shorter, extra, shorter.length - extra)
}

internal suspend fun VoiceDraft.withModelParent(categories: List<Category>, choices: List<VoiceParentChoice>,
    predict: suspend (String) -> String,
    correctSpelling: suspend (String) -> String,
): VoiceDraft {
    if (fallbackCategory == null || choices.isEmpty()) return this
    suspend fun select(ordered: List<VoiceParentChoice>, declineFirst: Boolean): VoiceParentChoice? {
        val options = ordered.mapIndexed { index, choice ->
            "${index + 1}. ${choice.name}（${choice.evidence}）".replace('\n', ' ').replace('\r', ' ')
        }
        val decline = "0. 没有合适大类"
        val lines = if (declineFirst) listOf(decline) + options else options + decline
        val input = "待分类事项：$note\n已有大类：\n${lines.joinToString("\n")}\n只回答一个编号。"
        val number = predict(input).trim().toIntOrNull() ?: return null
        return if (number in 1..ordered.size) ordered[number - 1] else null
    }
    val picked = if (parent != null) choices.singleOrNull { it.name == parent }
        else select(choices, true)?.takeIf { select(choices.reversed(), false) == it }
    if (picked == null) return this
    if (categories.none { it.type == VoiceDraftParser.categoryType(kind) && it.parentName == picked.name }) return this
    val spelling = picked.spelling?.takeIf { it.original in note }
    val proposed = spelling?.apply(note)
    val corrected = if (proposed == null) null else acceptedVoiceNote(note, proposed, correctSpelling(note))
    if (corrected != null && spelling != null && noteMeaning(corrected) != noteMeaning(note) && spelling.replacement in corrected) {
        val category = categories.singleOrNull {
            it.type == VoiceDraftParser.categoryType(kind) && it.parentName == picked.name && it.childName == spelling.replacement
        }
        if (category != null) return copy(note = corrected, category = category.id, parent = null, fallbackCategory = null)
    }
    return withCategoryFallback(categories, picked.name).copy(note = corrected ?: note)
}
