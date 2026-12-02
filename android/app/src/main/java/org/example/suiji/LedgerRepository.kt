package org.example.suiji

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

internal class LedgerRepository(context: Context) {
    private val vault = Vault(context)
    private val api = LedgerApi(vault)
    private var queue = emptyList<Pending>()
    private var categoryIcons = JSONObject()
    val session get() = api.session
    val pending get() = queue.toList()
    var categories = emptyList<Category>()
        private set

    fun restore(): Session? = api.restore()?.also(::loadAccount)
    fun login(username: String, password: String): Session = api.login(username, password).also(::loadAccount)

    private fun loadAccount(session: Session) {
        queue = emptyList()
        categories = emptyList()
        categoryIcons = JSONObject()
        if (session.demo) return
        queue = vault.read(vault.accountFile("queue", session.userId))?.array("items")?.objects()?.map(Pending::read).orEmpty()
        categoryIcons = vault.read(vault.accountFile("category-icons", session.userId)) ?: JSONObject()
        categories = vault.read(vault.accountFile("categories", session.userId))?.let(::readCategories).orEmpty()
        val enriched = queue.map { draft ->
            if (draft.recoverCategory || draft.categorySnapshot != null) draft
            else draft.copy(categorySnapshot = snapshotCategory(draft.entry.category))
        }
        if (enriched != queue) saveQueue(enriched)
    }

    fun logout(): Boolean = api.logout().also {
        queue = emptyList()
        categories = emptyList()
        categoryIcons = JSONObject()
    }

    private fun saveQueue(items: List<Pending>) {
        val account = session ?: throw LoginRequired("请先登录")
        if (!account.demo) vault.write(vault.accountFile("queue", account.userId),
            json("items" to JSONArray(items.map(Pending::body))))
        queue = items
    }

    data class SaveResult(val message: String, val entry: Entry? = null)

    fun saveNew(entry: Entry, fallback: CategorySnapshot? = null, onQueued: (Pending) -> Unit = {}): SaveResult {
        require(queue.size < 100) { "待同步的账目已达 100 笔，请先同步" }
        val draft = Pending(entry, UUID.randomUUID().toString(),
            snapshotCategory(entry.category) ?: fallback, recoverCategory = entry.category.isNotBlank())
        saveQueue(queue + draft)
        onQueued(draft)
        return try {
            var saved: Entry? = null
            val problem = syncPending { if (it.id == entry.id) saved = it }[entry.id]
            if (problem == null) SaveResult("已记一笔", saved)
            else SaveResult("已加入待同步队列 · $problem")
        } catch (_: IOException) {
            SaveResult("已加入待同步队列，联网后会重试")
        } catch (error: ApiFailure) {
            SaveResult("已加入待同步队列 · ${error.message}")
        }
    }

    fun syncPending(onSaved: (Entry) -> Unit = {}): Map<String, String> =
        syncPendingEntries(queue, { onSaved(submitPending(it)) }, ::discardPending)

    private fun snapshotCategory(id: String): CategorySnapshot? =
        categories.firstOrNull { it.id == id }?.let { CategorySnapshot(it.name, it.type) }

    private fun submitPending(draft: Pending): Entry =
        try {
            postPending(draft)
        } catch (error: ApiFailure) {
            if (draft.recoverCategory || draft.entry.category.isBlank() ||
                error.status != 400 || error.code != "INVALID_TRANSACTION") throw error
            // Try the old request first so an unconfirmed write can still replay after an upgrade.
            val upgraded = draft.copy(recoverCategory = true)
            saveQueue(queue.map { if (it.entry.id == draft.entry.id) upgraded else it })
            postPending(upgraded)
        }

    private fun postPending(draft: Pending): Entry {
        return try {
            val response = api.call("POST", "/transactions", draft.requestBody(), draft.key)
            Entry.read(response.getJSONObject("data"))
        } catch (error: ApiFailure) {
            if (error.status != 409 || error.code != "ID_EXISTS") throw error
            val existing = try {
                val response = api.call("GET", "/transactions/${LedgerApi.encode(draft.entry.id)}")
                Entry.read(response.getJSONObject("data"))
            } catch (check: ApiFailure) {
                if (check.status == 404 && check.code == "NOT_FOUND") throw error
                throw check
            }
            val saved = existing.copy(version = 0, createdAt = draft.entry.createdAt)
            if (saved == draft.entry) return existing
            if (!draft.recoverCategory || draft.categorySnapshot == null ||
                saved.copy(category = draft.entry.category) != draft.entry) throw error
            loadCategories()
            if (snapshotCategory(existing.category) != draft.categorySnapshot) throw error
            existing
        }
    }

    fun discardPending(id: String) = saveQueue(queue.filter { it.entry.id != id })

    fun loadCategories(): List<Category> {
        val response = api.call("GET", "/categories")
        categories = readCategories(response)
        session?.takeUnless { it.demo }?.let { account ->
            vault.write(vault.accountFile("categories", account.userId), response)
        }
        return categories
    }

    private fun readCategories(response: JSONObject) = response.array("items").objects().map(Category::read).map(::withCategoryIcons)

    private fun groupIconKey(type: String, name: String) = "/group/$type/$name"

    private fun withCategoryIcons(category: Category) = category.copy(
        icon = categoryIcons.optString(category.id),
        parentIcon = categoryIcons.optString(groupIconKey(category.type, category.parentName)),
    )

    private fun setCategoryIcons(vararg choices: Pair<String, String>) {
        val account = session ?: throw LoginRequired("请先登录")
        val next = JSONObject(categoryIcons.toString())
        for ((key, icon) in choices) {
            if (icon.isEmpty()) next.remove(key) else next.put(key, icon)
        }
        if (!account.demo) vault.write(vault.accountFile("category-icons", account.userId), next)
        categoryIcons = next
        categories = categories.map(::withCategoryIcons)
    }

    fun createCategory(name: String, type: String, icon: String) {
        val id = UUID.randomUUID().toString()
        modify("category", "create", id, json("name" to name, "type" to type))
        if (icon.isNotEmpty()) setCategoryIcons(id to icon)
    }

    fun renameCategory(category: Category, name: String, icon: String) {
        if (name != category.name) {
            modify("category", "update", category.id, json("name" to name), category.version)
        }
        if (icon != category.icon) setCategoryIcons(category.id to icon)
    }

    fun updateCategoryGroup(group: CategoryGroup, name: String, icon: String) {
        val direct = group.direct
        val operations = mutableListOf<JSONObject>()
        if (direct != null && direct.name != name) {
            operations.add(operation("category", "update", direct.id, json("name" to name), direct.version))
        }
        if (name != group.name) {
            group.children.forEach {
                operations.add(operation("category", "update", it.id, json("name" to "$name / ${it.childName}"), it.version))
            }
        }
        if (operations.isNotEmpty()) writeBatch(operations)
        if (icon != group.iconChoice || name != group.name && group.iconChoice.isNotEmpty()) {
            val oldKey = groupIconKey(group.type, group.name)
            val key = direct?.id ?: groupIconKey(group.type, name)
            setCategoryIcons(oldKey to "", key to icon)
        }
    }

    fun deleteCategory(category: Category, replacement: String?) {
        modify("category", "delete", category.id, version = category.version, replacement = replacement)
    }

    data class EntryPage(val items: List<Entry>, val hasMore: Boolean)

    fun entries(query: LedgerQuery, page: Int): EntryPage {
        val result = api.call("GET", "/transactions", parameters=query.params() + mapOf("page" to page.toString(), "limit" to "40"))
        return EntryPage(result.array("items").objects().map(Entry::read), result.optBoolean("hasMore"))
    }

    fun stats(query: LedgerQuery, period: String = "day", level: String = "parent"): JSONObject {
        val params = query.params() + mapOf("period" to period, "level" to level)
        val range = if (period == "month") params + ("start" to query.month.minusMonths(11).atDay(1).toString()) else params
        return api.call("GET", "/statistics", parameters=range)
    }

    fun change(entry: Entry) {
        modify("transaction", "update", entry.id, entry.body(), entry.version)
    }

    fun remove(entry: Entry) {
        modify("transaction", "delete", entry.id, version = entry.version)
    }

    private fun operation(entity: String, action: String, id: String, data: JSONObject? = null,
        version: Int? = null, replacement: String? = null,
    ) = json("entity" to entity, "action" to action, "id" to id).apply {
        if (data != null) put("data", data)
        if (version != null) put("version", version)
        if (replacement != null) put("replacementId", replacement)
    }

    private fun modify(entity: String, action: String, id: String, data: JSONObject? = null, version: Int? = null, replacement: String? = null) {
        writeBatch(listOf(operation(entity, action, id, data, version, replacement)))
    }

    private fun writeBatch(operations: List<JSONObject>) {
        api.call("POST", "/batch", json("operations" to JSONArray(operations)), UUID.randomUUID().toString())
    }
}

internal fun syncPendingEntries(
    pending: List<Pending>,
    submit: (Pending) -> Unit,
    remove: (String) -> Unit,
): Map<String, String> {
    val rejected = mutableMapOf<String, String>()
    for (draft in pending) {
        try {
            submit(draft)
        } catch (error: ApiFailure) {
            val canContinue = when (error.status) {
                400 -> error.code == "INVALID_TRANSACTION" || error.code == "INVALID_ID"
                409 -> error.code == "ID_EXISTS" || error.code == "IDEMPOTENCY_CONFLICT"
                else -> false
            }
            if (!canContinue) throw error
            rejected[draft.entry.id] = error.message.orEmpty()
            continue
        }
        remove(draft.entry.id)
    }
    return rejected
}
