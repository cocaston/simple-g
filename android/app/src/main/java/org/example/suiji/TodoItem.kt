package org.example.suiji

import java.text.Normalizer
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import java.util.UUID

internal data class TodoItem(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val date: LocalDate? = null,
    val time: LocalTime? = null,
    val completed: Boolean = false,
    val parentId: String? = null,
    val notes: String = "",
    val tags: List<String> = emptyList(),
    val completedAt: Instant? = null,
    val completedBy: String? = null,
    val group: String? = null,
    val priority: TodoPriority? = null,
) {
    companion object { const val TITLE_LIMIT = 100 }

    fun markCompleted(at: Instant?, by: String? = null) = copy(completed = at != null, completedAt = at, completedBy = by)
}

internal enum class TodoPriority(val title: String) { HIGH("高"), MEDIUM("中"), LOW("低") }

internal enum class TodoGroupIcon(val title: String) {
    CALENDAR("日历"), BRIEFCASE("工作"), HOME("居家"), BOOK("学习"), BAG("购物"), PLANE("出行"),
    HEALTH("健康"), MUSIC("音乐"), SPORT("运动"), NOTE("笔记"),
}

internal data class TodoSnapshot(
    val items: List<TodoItem> = emptyList(), val tags: List<String> = emptyList(), val groups: List<String> = emptyList(),
    val groupIcons: Map<String, TodoGroupIcon> = emptyMap(),
) {
    fun change(updates: Map<String, TodoItem?>, newTags: List<String>, newGroups: List<String> = emptyList(),
        groupIcon: Pair<String, TodoGroupIcon>? = null,
    ): TodoSnapshot {
        val changed = items.associateByTo(linkedMapOf(), TodoItem::id)
        updates.forEach { (id, item) ->
            if (item == null) changed.remove(id) else changed[id] = item
        }
        val values = changed.values.toList()
        return TodoSnapshot(values, distinctTodoTags(tags + newTags + values.flatMap(TodoItem::tags)),
            todoGroupNames(groups + newGroups + values.mapNotNull(TodoItem::group)),
            if (groupIcon == null) groupIcons else groupIcons + groupIcon)
    }
}

internal data class TodoGroups(
    val today: List<TodoItem>,
    val overdue: List<TodoItem>,
    val upcoming: Map<LocalDate, List<TodoItem>>,
    val undated: List<TodoItem>,
    val recentlyCompleted: List<TodoItem>,
) {
    val recentCount get() = undated.size + upcoming.values.sumOf { it.size }
    val recentOpenByDefault get() = today.none { !it.completed }
}

internal val todoOrder = compareBy<TodoItem>({ it.date ?: LocalDate.MAX }, { it.time ?: LocalTime.MAX })

internal fun todoOrder(byPriority: Boolean): Comparator<TodoItem> =
    if (byPriority) compareBy<TodoItem> { it.priority?.ordinal ?: TodoPriority.entries.size }.then(todoOrder)
    else todoOrder

internal fun TodoItem.homeExpiry(): Instant? = completedAt?.takeIf { completed }?.plus(7, ChronoUnit.DAYS)

private fun TodoItem.visibleOutsideHistory(now: Instant, hasOpenParent: Boolean) =
    !completed || hasOpenParent || homeExpiry()?.isAfter(now) == true

internal fun todosOutsideHistory(items: List<TodoItem>, now: Instant): List<TodoItem> {
    val byId = items.associateBy(TodoItem::id)
    return items.filter { it.visibleOutsideHistory(now, ancestorsOf(byId, it.parentId).any { parent -> !parent.completed }) }
}

internal fun groupTodos(items: List<TodoItem>, today: LocalDate, now: Instant): TodoGroups {
    val last = today.plusDays(7)
    val byId = items.associateBy(TodoItem::id)
    val scheduled = mutableMapOf<LocalDate?, MutableList<TodoItem>>()
    val recentlyCompleted = mutableListOf<TodoItem>()
    for (item in items.sortedWith(todoOrder)) {
        val parents = ancestorsOf(byId, item.parentId)
        val hasOpenParent = parents.any { !it.completed }
        when {
            !item.completed && item.date?.let { it <= last } == true ||
                item.completed && hasOpenParent && item.date?.let { it in today..last } == true ->
                scheduled.getOrPut(item.date, ::mutableListOf).add(item)
            !item.completed && item.date == null && item.group == null && !hasOpenParent ->
                scheduled.getOrPut(null, ::mutableListOf).add(item)
            item.completed && item.visibleOutsideHistory(now, hasOpenParent) &&
                (item.date != null || parents.isEmpty()) -> recentlyCompleted.add(item)
        }
    }
    return TodoGroups(
        today = scheduled[today].orEmpty(),
        overdue = scheduled.entries.filter { it.key != null && requireNotNull(it.key) < today }
            .sortedBy { it.key }.flatMap { it.value },
        upcoming = scheduled.entries.mapNotNull { (day, tasks) -> day?.takeIf { it > today }?.let { it to tasks } }
            .toMap(sortedMapOf()),
        undated = scheduled[null].orEmpty(),
        recentlyCompleted = recentlyCompleted.sortedByDescending(TodoItem::completedAt),
    )
}

internal data class TodoListRow(val item: TodoItem, val depth: Int = 0, val contextOnly: Boolean = false)

internal fun todoListRows(items: List<TodoItem>, selected: List<TodoItem>): List<TodoListRow> {
    val byId = items.associateBy(TodoItem::id)
    val selectedIds = selected.mapTo(mutableSetOf(), TodoItem::id)
    val visible = linkedMapOf<String, TodoItem>()
    selected.forEach { item ->
        ancestorsOf(byId, item.parentId).asReversed().forEach { visible.putIfAbsent(it.id, it) }
        visible.putIfAbsent(item.id, item)
    }
    val children = visible.values.groupBy { it.parentId?.takeIf(visible::containsKey) }
    val pending = ArrayDeque<TodoListRow>()
    fun addChildren(parent: String?, depth: Int) {
        children[parent].orEmpty().asReversed().forEach { item ->
            pending.addLast(TodoListRow(item, depth, item.id !in selectedIds))
        }
    }
    addChildren(null, 0)
    return buildList {
        while (pending.isNotEmpty()) {
            val row = pending.removeLast()
            add(row)
            addChildren(row.item.id, row.depth + 1)
        }
    }
}

internal fun todoSubtree(items: List<TodoItem>, root: TodoItem): List<TodoItem> =
    todoSubtree(items.groupBy(TodoItem::parentId), root)

private fun todoSubtree(children: Map<String?, List<TodoItem>>, root: TodoItem): List<TodoItem> {
    val visited = mutableSetOf(root.id)
    return buildList {
        add(root)
        var cursor = 0
        while (cursor < size) addAll(children[get(cursor++).id].orEmpty().filter { visited.add(it.id) })
    }
}

internal fun todoAncestors(items: List<TodoItem>, parentId: String?): List<TodoItem> =
    ancestorsOf(items.associateBy(TodoItem::id), parentId)

internal fun canAddTodoChild(items: List<TodoItem>, parent: TodoItem): Boolean =
    todoAncestors(items, parent.parentId).size < 2

private fun ancestorsOf(byId: Map<String, TodoItem>, parentId: String?): List<TodoItem> {
    val visited = mutableSetOf<String>()
    return generateSequence(parentId?.let(byId::get)) { it.parentId?.let(byId::get) }
        .takeWhile { visited.add(it.id) }.toList()
}

internal fun reopenTodo(items: List<TodoItem>, item: TodoItem): Map<String, TodoItem> {
    val reopening = (listOf(item) + todoAncestors(items, item.parentId))
        .filter(TodoItem::completed).mapTo(mutableSetOf(), TodoItem::id)
    return items.filter { it.id in reopening || it.completedBy in reopening }
        .associate { it.id to it.markCompleted(null) }
}

internal fun todoCompletionChanges(items: List<TodoItem>, item: TodoItem, now: Instant): Map<String, TodoItem> {
    if (item.completed) return reopenTodo(items, item)
    val parents = todoAncestors(items, item.parentId)
    val children = items.groupBy(TodoItem::parentId)
    val changes = linkedMapOf(item.id to item.markCompleted(now))
    todoSubtree(children, item).drop(1).filterNot(TodoItem::completed).forEach { child ->
        changes[child.id] = child.markCompleted(now, by = item.id)
    }
    for (parent in parents) {
        if (todoSubtree(children, parent).any { it.id != parent.id && !it.completed && it.id !in changes }) break
        if (!parent.completed) {
            changes[parent.id] = parent.markCompleted(now)
        }
    }
    return changes
}

private val todoTagSeparator = Regex("[,，;；、\\n]+")

internal fun todoTagKey(tag: String): String = Normalizer.normalize(tag.trim(), Normalizer.Form.NFKC).lowercase(Locale.ROOT)

internal const val TODO_GROUP_LIMIT = 40
internal fun todoGroupNames(names: Iterable<String>): List<String> =
    names.map(String::trim).filter(String::isNotEmpty).distinctBy(::todoTagKey)

internal fun distinctTodoTags(tags: Iterable<String>): List<String> = tags
    .map { it.trim().trimStart('#', '＃').trim() }.filter(String::isNotEmpty).distinctBy(::todoTagKey)

internal fun todoTags(text: String): List<String> = distinctTodoTags(text.split(todoTagSeparator))

internal fun TodoItem.matchesTodoSearch(query: String, selectedTag: String? = null): Boolean {
    val keys = tags.map(::todoTagKey)
    if (selectedTag != null && todoTagKey(selectedTag) !in keys) return false
    val keyword = query.trim()
    if (keyword.isEmpty()) return true
    val tagQuery = todoTagKey(keyword.trimStart('#', '＃'))
    if (keyword.startsWith('#') || keyword.startsWith('＃')) return keys.any { tagQuery in it }
    return title.contains(keyword, ignoreCase = true) || notes.contains(keyword, ignoreCase = true) || keys.any { tagQuery in it }
}

private val todoVoiceIntro = Regex("^(?:帮我|给我)?(?:记(?:一下|个待办)|提醒我)[：:，,\\s]*")
private val todoVoiceDate = Regex(
    "^(?:(?:大后天|后天|明天|今天|昨晚|昨天|前天|今晚|今早|明早|明晚)|" +
        "(?:[下本这上]个?)?(?:周|星期|礼拜)[一二三四五六日天]|" +
        "(?:[0-9零〇一二三四五六七八九]{4}年)?[0-9零〇一二三四五六七八九十]{1,3}月[0-9零〇一二三四五六七八九十]{1,3}[日号])",
)
private const val TODO_TIME_NUMBER = "[0-9零〇一二两三四五六七八九十]{1,3}"
private val todoVoiceTime = Regex(
    "^(凌晨|早上|上午|中午|下午|傍晚|晚上)?\\s*($TODO_TIME_NUMBER)(?::(\\d{2})(?!\\d)|" +
        "(?:点|时)(?!钟爱)(?:钟)?(?:(半|一刻|三刻|$TODO_TIME_NUMBER)分?)?(?!点))",
)

internal fun todoFromSpeech(source: String, today: LocalDate): TodoItem? {
    fun Char.separator() = isWhitespace() || this in "，,。；;：:！!？?"
    val spoken = Normalizer.normalize(source, Normalizer.Form.NFKC).trim(Char::separator).replaceFirst(todoVoiceIntro, "")
    val dateMatch = todoVoiceDate.find(spoken)
    val dateText = dateMatch?.value.orEmpty()
    val date = dateText.takeIf(String::isNotEmpty)?.let { todoSpokenDate(it, today) }
    val afterDate = if (date != null) spoken.drop(dateText.length).trimStart(Char::separator) else spoken
    val timeMatch = todoVoiceTime.find(afterDate)
    val time = timeMatch?.let { parseTodoTime(it, dateText) }
    val title = (if (time != null) afterDate.drop(requireNotNull(timeMatch).value.length) else afterDate)
        .trim(Char::separator)
        .replaceFirst(todoVoiceIntro, "")
    if (title.isBlank()) return null
    if (dateMatch != null && title == dateText) return null
    return TodoItem(title = title.take(TodoItem.TITLE_LIMIT), date = date ?: today.takeIf { time != null }, time = time)
}

private fun todoSpokenDate(value: String, today: LocalDate): LocalDate? {
    val offset = when (value) {
        "前天" -> -2L
        "昨晚", "昨天" -> -1L
        "今早", "今晚", "今天" -> 0L
        "明早", "明晚", "明天" -> 1L
        "后天" -> 2L
        "大后天" -> 3L
        else -> null
    }
    if (offset != null) return today.plusDays(offset)
    if ('月' !in value) {
        val day = DayOfWeek.of("一二三四五六日天".indexOf(value.last()).coerceAtMost(6) + 1)
        val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        val thisWeek = monday.plusDays((day.value - 1).toLong())
        return when (value.first()) {
            '下' -> thisWeek.plusWeeks(1)
            '上' -> thisWeek.minusWeeks(1)
            '本', '这' -> thisWeek
            else -> if (thisWeek < today) thisWeek.plusWeeks(1) else thisWeek
        }
    }
    return runCatching {
        val parts = value.split('年', '月', '日', '号').filter(String::isNotEmpty)
            .map { requireNotNull(VoiceDraftParser.integer(it)).toInt() }
        val date = LocalDate.of(if (parts.size == 3) parts[0] else today.year, parts[parts.size - 2], parts.last())
        if (parts.size == 2 && date < today) date.plusYears(1) else date
    }.getOrNull()
}

private fun parseTodoTime(match: MatchResult, dateText: String): LocalTime? {
    val (period, hourText, digits, minutesText) = match.destructured
    val hour = VoiceDraftParser.integer(hourText)?.toInt() ?: return null
    val minute = when (val value = digits.ifEmpty { minutesText }) {
        "" -> 0
        "半" -> 30
        "一刻" -> 15
        "三刻" -> 45
        else -> VoiceDraftParser.integer(value)?.toInt() ?: return null
    }
    val clockHour = when (period.ifEmpty { if (dateText.endsWith('晚')) "晚上" else "" }) {
        "中午", "下午", "傍晚", "晚上" -> if (hour in 1..11) hour + 12 else hour
        "凌晨", "早上", "上午" -> if (hour == 12) 0 else hour
        else -> hour
    }
    return runCatching { LocalTime.of(clockHour, minute) }.getOrNull()
}
