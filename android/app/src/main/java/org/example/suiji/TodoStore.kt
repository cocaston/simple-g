package org.example.suiji

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime

internal class TodoRemoved : IllegalStateException("待办已在其他设备删除")
internal class TodoDepthExceeded : IllegalStateException("待办最多三级（含主任务）")

internal class TodoStore(private val context: Context) {
    private val vault = Vault(context)

    fun read(user: String): List<TodoItem> = readSnapshot(user).items

    fun readSnapshot(user: String): TodoSnapshot = readSyncState(user).local

    fun readSyncState(user: String): TodoSyncState = synchronized(storageLock) {
        val saved = vault.read(vault.accountFile("todo", user)) ?: return@synchronized TodoSyncState()
        val revision = saved.optLong("syncRevision", -1L).takeIf { it >= 0L }
        TodoSyncState(readTodoSnapshot(saved), saved.optJSONObject("syncBase")?.let(::readTodoSnapshot) ?: TodoSnapshot(), revision)
    }

    data class Saved(val snapshot: TodoSnapshot, val reminderFailed: Boolean)

    fun change(user: String, updates: Map<String, TodoItem?>, newTags: List<String>, originals: Map<String, TodoItem>,
        newGroups: List<String>, groupIcon: Pair<String, TodoGroupIcon>?,
    ): Saved = synchronized(storageLock) {
        val state = readSyncState(user)
        val current = state.local.items.associateBy(TodoItem::id)
        val changes = updates.mapValues { (id, item) ->
            val original = originals[id]
            if (original == null || item == null) item else {
                val latest = current[id] ?: throw TodoRemoved()
                mergeTodo(original, item, latest)
            }
        }
        val changed = state.local.change(changes, newTags, newGroups, groupIcon)
        val nextItems = changed.items.associateBy(TodoItem::id)
        for ((id, item) in changes) {
            val parentId = item?.parentId ?: continue
            if (current[id]?.parentId == parentId) continue
            val parent = nextItems[parentId] ?: throw TodoRemoved()
            if (!canAddTodoChild(changed.items, parent)) throw TodoDepthExceeded()
        }
        persist(user, state.copy(local = changed))
        Saved(changed, updateReminders(user, current, nextItems, changes.keys))
    }

    fun applyCloud(user: String, localAtStart: TodoSnapshot, mergedOnSync: TodoSnapshot, revision: Long,
        cloud: TodoSnapshot = mergedOnSync,
    ): Boolean = synchronized(storageLock) {
        val state = readSyncState(user)
        val merged = mergeTodos(localAtStart, state.local, mergedOnSync)
        val next = TodoSyncState(merged, cloud, revision)
        if (next != state) persist(user, next)
        if (state.local == merged) return@synchronized false
        val before = state.local.items.associateBy(TodoItem::id)
        val after = merged.items.associateBy(TodoItem::id)
        updateReminders(user, before, after, before.keys + after.keys)
        true
    }

    private fun persist(user: String, state: TodoSyncState) {
        val document = state.local.todoBody()
        state.revision?.let { revision ->
            document.put("syncRevision", revision)
            document.put("syncBase", state.cloud.todoBody())
        }
        vault.write(vault.accountFile("todo", user), document)
    }

    private fun updateReminders(user: String, before: Map<String, TodoItem>, after: Map<String, TodoItem>, ids: Set<String>): Boolean {
        if (runCatching(::activeUser).getOrNull() != user) return false
        var failed = false
        for (id in ids) {
            val old = before[id]
            val next = after[id]
            if (old?.date == next?.date && old?.time == next?.time && old?.completed == next?.completed) continue
            if (runCatching { TodoReminder.update(context, id, next) }.isFailure) failed = true
        }
        return failed
    }

    fun activeUser(): String? = readLocalSession(vault)?.getString("userId")

    private companion object { val storageLock = Any() }
}

internal fun readTodoSnapshot(saved: JSONObject): TodoSnapshot {
    val items = saved.getJSONArray("items").objects().map { data ->
        TodoItem(
            id = data.getString("id"),
            title = data.getString("title"),
            date = data.optString("date").takeIf(String::isNotEmpty)?.let(LocalDate::parse),
            time = data.optString("time").takeIf(String::isNotEmpty)?.let(LocalTime::parse),
            completed = data.getBoolean("completed"),
            parentId = data.optString("parentId").takeIf(String::isNotEmpty),
            notes = data.optString("notes"),
            tags = data.optJSONArray("tags")?.let { array -> List(array.length(), array::getString) }.orEmpty(),
            completedAt = data.optString("completedAt").takeIf(String::isNotEmpty)?.let(Instant::parse),
            completedBy = data.optString("completedBy").takeIf(String::isNotEmpty),
            group = data.optString("group").takeIf(String::isNotEmpty),
            priority = TodoPriority.entries.firstOrNull { it.name == data.optString("priority") },
        )
    }
    val tags = saved.optJSONArray("tags")?.let { array -> List(array.length(), array::getString) }.orEmpty()
    val groups = saved.optJSONArray("groups")?.let { array -> List(array.length(), array::getString) }.orEmpty()
    val catalog = todoGroupNames(groups + items.mapNotNull(TodoItem::group))
    val icons = saved.optJSONObject("groupIcons")
    return TodoSnapshot(items, distinctTodoTags(tags + items.flatMap(TodoItem::tags)),
        catalog, catalog.mapNotNull { group ->
            val key = todoTagKey(group)
            TodoGroupIcon.entries.firstOrNull { it.name == icons?.optString(key) }?.let { key to it }
        }.toMap())
}

internal fun TodoSnapshot.todoBody(extended: Boolean = true): JSONObject = json(
    "tags" to JSONArray(tags), "items" to JSONArray(items.map {
        json("id" to it.id, "title" to it.title, "date" to it.date?.toString().orEmpty(),
            "time" to it.time?.toString().orEmpty(), "completed" to it.completed,
            "parentId" to it.parentId.orEmpty(), "notes" to it.notes, "tags" to JSONArray(it.tags),
            "completedAt" to it.completedAt?.toString().orEmpty()).apply {
            if (extended) {
                put("completedBy", it.completedBy.orEmpty())
                put("group", it.group.orEmpty())
                put("priority", it.priority?.name.orEmpty())
            }
        }
    }),
).apply {
    if (extended) {
        put("groups", JSONArray(groups))
        put("groupIcons", JSONObject(groupIcons.mapValues { it.value.name }))
    }
}
