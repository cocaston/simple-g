package org.example.suiji

internal data class TodoSyncState(
    val local: TodoSnapshot = TodoSnapshot(),
    val cloud: TodoSnapshot = TodoSnapshot(),
    val revision: Long? = null,
)

internal fun mergeTodos(base: TodoSnapshot, local: TodoSnapshot, cloud: TodoSnapshot): TodoSnapshot {
    val old = base.items.associateBy(TodoItem::id)
    val device = local.items.associateBy(TodoItem::id)
    val server = cloud.items.associateBy(TodoItem::id)
    val merged = (server.keys + device.keys).mapNotNull { id -> mergeTodo(old[id], device[id], server[id]) }
    val ids = merged.mapTo(mutableSetOf(), TodoItem::id)
    val items = merged.map { if (it.parentId != null && it.parentId !in ids) it.copy(parentId = null) else it }
    val completed = concurrentCompletions(validForcedProgress(items), old, device, server)
    val groups = todoGroupNames(cloud.groups + local.groups + completed.mapNotNull(TodoItem::group))
    val icons = groups.mapNotNull {
        val key = todoTagKey(it)
        val onDevice = local.groupIcons[key]
        val icon = if (onDevice == base.groupIcons[key]) cloud.groupIcons[key] else onDevice
        icon?.let { key to icon }
    }.toMap()
    return TodoSnapshot(completed, distinctTodoTags(cloud.tags + local.tags + completed.flatMap(TodoItem::tags)),
        groups, icons)
}

internal fun TodoSnapshot.baseFields() = copy(
    items = items.map { it.copy(completedBy = null, group = null, priority = null) },
    groups = emptyList(),
    groupIcons = emptyMap(),
)

internal fun TodoSnapshot.withLocalDetails(local: TodoSnapshot): TodoSnapshot {
    val byId = local.items.associateBy(TodoItem::id)
    val restored = items.map { item ->
        val source = byId[item.id] ?: return@map item
        item.copy(group = source.group, priority = source.priority,
            completedBy = source.completedBy.takeIf {
                item.completed == source.completed && item.completedAt == source.completedAt
            })
    }
    return copy(items = validForcedProgress(restored), groups = local.groups, groupIcons = local.groupIcons)
}

private fun validForcedProgress(items: List<TodoItem>): List<TodoItem> {
    val byId = items.associateBy(TodoItem::id)
    return items.map { item ->
        val source = item.completedBy ?: return@map item
        var ancestor = item.parentId
        val seen = mutableSetOf<String>()
        while (ancestor != null && ancestor != source && seen.add(ancestor)) ancestor = byId[ancestor]?.parentId
        if (ancestor != source || byId[source]?.completed != true) item.markCompleted(null) else item
    }
}

internal fun mergeTodo(base: TodoItem?, local: TodoItem?, cloud: TodoItem?): TodoItem? {
    if (local == base) return cloud
    if (cloud == base || local == cloud) return local
    if (base == null) return local ?: cloud
    if (local == null || cloud == null) return null

    fun <T> choose(old: T, onDevice: T, onServer: T): T = if (onDevice == old) onServer else onDevice
    val schedule = choose(base.date to base.time, local.date to local.time, cloud.date to cloud.time)
    fun TodoItem.completion() = Triple(completed, completedAt, completedBy)
    val completion = if (local.completedBy != null && cloud.completed && cloud.completedBy == null) cloud.completion()
        else choose(base.completion(), local.completion(), cloud.completion())
    val removed = base.tags.map(::todoTagKey).toSet() - local.tags.map(::todoTagKey).toSet().intersect(cloud.tags.map(::todoTagKey).toSet())
    return local.copy(
        title = choose(base.title, local.title, cloud.title),
        notes = choose(base.notes, local.notes, cloud.notes),
        parentId = choose(base.parentId, local.parentId, cloud.parentId),
        date = schedule.first,
        time = schedule.second,
        completed = completion.first,
        completedAt = completion.second,
        completedBy = completion.third,
        group = choose(base.group, local.group, cloud.group),
        priority = choose(base.priority, local.priority, cloud.priority),
        tags = distinctTodoTags(cloud.tags + local.tags).filterNot { todoTagKey(it) in removed },
    )
}

private fun concurrentCompletions(items: List<TodoItem>, base: Map<String, TodoItem>,
    local: Map<String, TodoItem>, cloud: Map<String, TodoItem>,
): List<TodoItem> {
    val completedChildren = items.filter { child ->
        child.completed && child.parentId != null && base[child.id]?.completed == false &&
            (local[child.id]?.completed != cloud[child.id]?.completed)
    }
    if (completedChildren.isEmpty()) return items
    val byId = items.associateByTo(linkedMapOf(), TodoItem::id)
    for (child in completedChildren) {
        val ancestors = todoAncestors(byId.values.toList(), child.parentId)
        for (parent in ancestors) {
            if (parent.completed) continue
            if (base[parent.id]?.completed != false || local[parent.id]?.completed != false || cloud[parent.id]?.completed != false) break
            val descendants = todoSubtree(byId.values.toList(), parent).drop(1)
            if (descendants.any { !it.completed }) break
            val time = descendants.mapNotNull(TodoItem::completedAt).maxOrNull() ?: break
            byId[parent.id] = parent.markCompleted(time)
        }
    }
    return byId.values.toList()
}
