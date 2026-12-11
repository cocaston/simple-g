package org.example.suiji

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal class LedgerRepository private constructor(private val context: Context) {
    private val vault = Vault(context)
    private val api = LedgerApi(vault)
    private val todoStore = TodoStore(context)
    private val lock = Any()
    private val accountGate = Any()
    private val worker = Executors.newSingleThreadExecutor()
    private val requested = AtomicBoolean()
    private val changes = CopyOnWriteArrayList<() -> Unit>()
    private val todoChanges = CopyOnWriteArrayList<(String) -> Unit>()
    private var book: LocalLedger? = null
    private var categoryIcons = JSONObject()
    private var needsLogin = false

    fun observe(action: () -> Unit) { changes.add(action) }
    fun stopObserving(action: () -> Unit) { changes.remove(action) }
    fun observeTodos(action: (String) -> Unit) { todoChanges.add(action) }
    fun stopObservingTodos(action: (String) -> Unit) { todoChanges.remove(action) }
    private fun notifyChange() { changes.forEach { it() } }

    fun restore(): Session? = synchronized(accountGate) {
        val current = synchronized(lock) { book?.owner }
        if (current == null) api.restore()?.also(::openAccount)
        else api.session?.takeIf { it.userId == current.userId } ?: current
    }

    fun login(username: String, password: String): Session = synchronized(accountGate) {
        api.login(username, password).also(::openAccount)
    }

    private fun openAccount(session: Session) = synchronized(lock) {
        if (book?.owner?.userId == session.userId) return@synchronized
        val local = LocalLedger(vault, session)
        try {
            if (!local.migrated) {
                val categories = vault.read(vault.accountFile("categories", session.userId))?.array("items")?.objects().orEmpty()
                val entries = vault.read(vault.accountFile("queue", session.userId))?.array("items")?.objects()?.map(Pending::read).orEmpty()
                local.transaction {
                    local.apply(categories.map { LedgerRecord("category", it.getString("id"), it) })
                    entries.forEach { draft ->
                        val cat = categories.firstOrNull { it.optString("id") == draft.entry.category }?.let(Category::read)
                        local.enqueue(newEntryChange(if (draft.categorySnapshot == null && cat != null) {
                            draft.copy(categorySnapshot = CategorySnapshot(cat.name, cat.type))
                        } else draft))
                    }
                    local.markMigrated()
                }
                vault.delete(vault.accountFile("queue", session.userId))
                vault.delete(vault.accountFile("categories", session.userId))
            }
            categoryIcons = vault.read(vault.accountFile("category-icons", session.userId)) ?: JSONObject()
            book?.close()
            book = local
            needsLogin = false
        } catch (error: Exception) {
            local.close()
            throw error
        }
    }

    fun logout(): Boolean = synchronized(accountGate) {
        closeAccount()
        api.logout()
    }

    fun profile(): Session = synchronized(accountGate) { api.profile() }

    fun changeDisplayName(name: String): Session = synchronized(accountGate) { api.changeDisplayName(name) }

    fun checkAppUpdate(user: String): AppUpdate? {
        val response = api.call("GET", "/app-updates/android", expectedUser = user, parameters = mapOf(
            "packageName" to BuildConfig.APPLICATION_ID, "versionCode" to BuildConfig.VERSION_CODE.toString(),
            "sdk" to Build.VERSION.SDK_INT.toString(),
        ))
        if (!response.has("update")) throw IllegalArgumentException("更新服务响应格式不正确")
        if (response.isNull("update")) return null
        return AppUpdate.read(response.getJSONObject("update"), BuildConfig.UPDATE_PUBLIC_KEY)
    }

    fun prepareAppUpdate(update: AppUpdate, user: String): Int = update.stage(context) {
        api.openUpdate(update.versionCode, user)
    }

    fun transcribeVoice(samples: ShortArray, user: String, mayUpload: () -> Boolean): String? =
        api.transcribeVoice(OfflineSpeech.wav(samples), user, mayUpload)

    fun changePassword(current: String, replacement: String) = synchronized(accountGate) {
        try {
            api.changePassword(current, replacement)
        } catch (error: LoginRequired) {
            closeAccount()
            throw error
        }
        closeAccount()
    }

    private fun closeAccount() {
        synchronized(lock) {
            book?.close()
            book = null
            categoryIcons = JSONObject()
            needsLogin = false
        }
        runCatching { LedgerSyncJob.cancel(context) }
    }

    private fun active() = book ?: throw LoginRequired("请先登录")
    private fun LedgerRecord.entry() = Entry.read(data)
    private fun LedgerRecord.category() = Category.read(data).let { category ->
        category.copy(icon = categoryIcons.optString(category.id),
            parentIcon = categoryIcons.optString(groupIconKey(category.type, category.parentName)))
    }

    val categories: List<Category> get() = synchronized(lock) {
        book?.let { local -> projectLedger(local.records(), local.outbox()).values
            .filter { it.entity == "category" }.map { it.category() } }.orEmpty()
    }

    data class SyncState(val queued: Int = 0, val conflicts: List<LedgerConflict> = emptyList(), val needsLogin: Boolean = false)

    val syncState: SyncState get() = synchronized(lock) {
        val local = book ?: return@synchronized SyncState()
        val pending = local.outbox()
        val conflicts = pending.filter { it.problem != null }.map { change ->
            val operation = change.operations.getOrElse(change.problemIndex) { change.operations.first() }
            val related = relatedChanges(pending, change)
            val all = related.flatMap(LedgerChange::operations)
            val remote = local.record(operation.entity, operation.id)?.takeUnless(LedgerRecord::deleted)
            val projected = projectLedger(listOfNotNull(remote), related)[operation.recordKey]
            val copy = projected?.takeIf { it.entity == "transaction" }?.entry()
            val sameRecord = all.all { it.recordKey == operation.recordKey }
            val copyRequired = remote == null || operation.action == "create"
            val allowLocal = sameRecord && if (copyRequired) copy != null else true
            val intent = if (projected == null) operation.copy(action = "delete") else operation.copy(
                data = projected.data,
            )
            LedgerConflict(change.key, requireNotNull(change.problem), intent, remote, allowLocal,
                copy.takeIf { sameRecord && copyRequired }, related.map(LedgerChange::key))
        }
        SyncState(pending.size, conflicts, needsLogin)
    }

    private fun relatedChanges(pending: List<LedgerChange>, first: LedgerChange): List<LedgerChange> {
        val affected = first.affected
        return pending.dropWhile { it.key != first.key }.filter { change ->
            change.affected.any(affected::contains).also { related -> if (related) affected.addAll(change.affected) }
        }
    }

    fun resolveConflict(conflict: LedgerConflict, useLocal: Boolean) {
        synchronized(lock) {
            val local = active()
            val queue = local.outbox()
            val failed = queue.find { it.key == conflict.key && it.problem != null } ?: return
            val related = relatedChanges(queue, failed)
            require(related.map(LedgerChange::key) == conflict.relatedKeys) { "本机修改有更新，请重新核对" }
            val operation = conflict.local
            val current = local.record(operation.entity, operation.id)?.takeUnless(LedgerRecord::deleted)
            require(current?.version == conflict.remote?.version) { "云端版本又有更新，请重新核对" }
            val retry = when {
                !useLocal -> null
                !conflict.canKeepLocal -> throw IllegalArgumentException("请先采用云端版本，再重新编辑")
                conflict.localCopy != null -> {
                    val copy = requireNotNull(conflict.localCopy).copy(id = newKey(), version = 0, createdAt = Instant.now())
                    newEntryChange(Pending(copy, newKey(), snapshotCategory(copy.category), recoverCategory = copy.category.isNotBlank()))
                }
                else -> LedgerChange(newKey(), listOf(operation.copy(
                    version = requireNotNull(current).version, action = if (operation.action == "delete") "delete" else "update",
                )))
            }
            local.transaction {
                related.forEach { local.remove(it.key) }
                retry?.let(local::enqueue)
            }
        }
        scheduleSync()
    }

    private fun groupIconKey(type: String, name: String) = "/group/$type/$name"
    private fun newKey() = UUID.randomUUID().toString()
    private fun snapshotCategory(id: String) = categories.find { it.id == id }?.let { CategorySnapshot(it.name, it.type) }

    fun saveNew(entry: Entry, fallback: CategorySnapshot? = null): Pending {
        val draft = synchronized(lock) {
            val value = entry.copy(createdAt = entry.createdAt ?: Instant.now())
            val pending = Pending(value, newKey(), snapshotCategory(entry.category) ?: fallback, entry.category.isNotBlank())
            active().enqueue(newEntryChange(pending))
            pending
        }
        scheduleSync()
        return draft
    }

    private fun newEntryChange(draft: Pending): LedgerChange = LedgerChange(draft.key, listOf(
        LedgerOperation("transaction", "create", draft.entry.id, draft.entry.localBody()),
    ), create = draft)

    private fun Entry.localBody() = body().apply { createdAt?.let { put("createdAt", it.toString()) } }

    fun change(entry: Entry) = enqueue(LedgerOperation("transaction", "update", entry.id, entry.localBody(), entry.version))
    fun remove(entry: Entry) = enqueue(LedgerOperation("transaction", "delete", entry.id, version = entry.version))

    private fun enqueue(vararg operations: LedgerOperation) {
        if (operations.isEmpty()) return
        synchronized(lock) { active().enqueue(LedgerChange(newKey(), operations.toList())) }
        scheduleSync()
    }

    fun createCategory(name: String, type: String, icon: String) {
        require(categories.none { it.name == name && it.type == type }) { "已存在同名分类" }
        val id = newKey()
        enqueue(LedgerOperation("category", "create", id, json("name" to name, "type" to type)))
        if (icon.isNotEmpty()) setCategoryIcons(id to icon)
    }

    private fun categoryRename(category: Category, name: String) =
        LedgerOperation("category", "update", category.id, json("name" to name, "type" to category.type), category.version)

    fun renameCategory(category: Category, name: String, icon: String) {
        require(categories.none { it.id != category.id && it.name == name && it.type == category.type }) { "已存在同名分类" }
        if (name != category.name) enqueue(categoryRename(category, name))
        if (icon != category.icon) setCategoryIcons(category.id to icon)
    }

    fun updateCategoryGroup(group: CategoryGroup, name: String, icon: String) {
        if (name != group.name) {
            require(categories.none { it.type == group.type && it.parentName == name }) { "已存在同名大类" }
            val operations = listOfNotNull(group.direct?.let { categoryRename(it, name) }) +
                group.children.map { categoryRename(it, "$name / ${it.childName}") }
            enqueue(*operations.toTypedArray())
        }
        if (icon != group.iconChoice || name != group.name && group.iconChoice.isNotEmpty()) {
            setCategoryIcons(groupIconKey(group.type, group.name) to "", (group.direct?.id ?: groupIconKey(group.type, name)) to icon)
        }
    }

    fun deleteCategory(category: Category, replacement: String?) {
        synchronized(lock) {
            val local = active()
            val usage = projectLedger(local.records() + local.entriesInCategory(category.id), local.outbox())
                .values.filter { it.entity == "transaction" && it.data.optString("category") == category.id }
            if (usage.isNotEmpty() && replacement == null) {
                throw ApiFailure(409, "CATEGORY_IN_USE", "该分类仍有账目，请选择迁移到的分类")
            }
            local.enqueue(LedgerChange(newKey(), listOf(LedgerOperation("category", "delete", category.id,
                version = category.version, replacement = replacement)), alsoAffected = usage.mapTo(mutableSetOf(), LedgerRecord::key)))
        }
        scheduleSync()
    }

    private fun setCategoryIcons(vararg choices: Pair<String, String>) = synchronized(lock) {
        val owner = active().owner
        val next = JSONObject(categoryIcons.toString())
        for ((key, icon) in choices) {
            if (icon.isEmpty()) next.remove(key) else next.put(key, icon)
        }
        vault.write(vault.accountFile("category-icons", owner.userId), next)
        categoryIcons = next
    }

    data class EntryPage(val items: List<Entry>, val hasMore: Boolean)
    data class PageData(val ledger: EntryPage, val statistics: JSONObject, val trend: JSONObject, val awaitingFirstSync: Boolean)

    fun entries(query: LedgerQuery, page: Int) = synchronized(lock) {
        val local = active()
        entryPage(query, page, projectLedger(local.records(query.month.atDay(1), query.month.atEndOfMonth()), local.outbox()).values)
    }

    fun categoryHistory(year: Int, kind: String, name: String, level: String): CategoryHistory = synchronized(lock) {
        val local = active()
        val projected = projectLedger(local.records(LocalDate.of(year, 1, 1), LocalDate.of(year, 12, 31)), local.outbox()).values
        val categories = projected.filter { it.entity == "category" }.map { it.category() }
        val records = projected.asSequence().filter { it.entity == "transaction" }.map { it.entry() }.toList()
        categoryHistory(records, categories, year, kind, name, level, ZoneId.systemDefault())
    }

    fun page(query: LedgerQuery, period: String, level: String, pages: Int): PageData = synchronized(lock) {
        val local = active()
        val month = query.month
        val start = if (period == "month") month.minusMonths(11) else month
        val projected = projectLedger(local.records(start.atDay(1), month.atEndOfMonth()), local.outbox()).values
        val cats = projected.filter { it.entity == "category" }.map { it.category() }
        val all = projected.filter { it.entity == "transaction" }.map { it.entry() }
            .filter { it.date >= start.atDay(1) && it.date <= month.atEndOfMonth() }
        val monthly = localStatistics(all.filter { it.date >= month.atDay(1) }, cats, "day", level)
        val history = if (period == "month") localStatistics(all, cats, period, level) else monthly
        PageData(entryPage(query, 1, projected, pages * 40), monthly, history, local.cursor == null && all.isEmpty())
    }

    private fun entryPage(query: LedgerQuery, page: Int, records: Collection<LedgerRecord>, size: Int = 40): EntryPage {
        val values = records.asSequence().filter { it.entity == "transaction" }.map { it.entry() }.filter(query::matches)
            .toList().inTimelineOrder(ZoneId.systemDefault())
        return EntryPage(values.drop((page - 1) * size).take(size), values.size > page * size)
    }

    fun scheduleSync() {
        if (synchronized(lock) { book == null }) return
        runCatching { LedgerSyncJob.schedule(context) }
        requestSync()
    }

    fun requestSync() {
        if (context.getSystemService(ConnectivityManager::class.java)?.activeNetwork == null) return
        if (!requested.compareAndSet(false, true)) return
        worker.execute {
            requested.set(false)
            sync()
        }
    }

    fun runScheduled(complete: (Boolean) -> Unit) {
        worker.execute {
            val retry = try {
                val owner = restore()
                owner != null && sync()
            } catch (_: Exception) { true }
            complete(retry)
        }
    }

    private fun sync(): Boolean {
        val current = synchronized(lock) { book.takeUnless { needsLogin } } ?: return false
        val retryLedger = syncLedger(current)
        if (synchronized(lock) { book !== current || needsLogin }) return retryLedger
        val retryTodos = try {
            syncTodos(current)
        } catch (_: LoginRequired) {
            synchronized(lock) { if (book === current) needsLogin = true }
            notifyChange()
            return false
        } catch (error: ApiFailure) {
            error.status != 404
        } catch (_: Exception) {
            true
        }
        return retryLedger || retryTodos
    }

    private fun syncTodos(current: LocalLedger): Boolean {
        val user = current.owner.userId
        repeat(3) {
            if (synchronized(lock) { book !== current }) return false
            val state = todoStore.readSyncState(user)
            val parameters = buildMap {
                put("format", "2")
                state.revision?.let { put("since", it.toString()) }
            }
            val response = call(current, "GET", "/todos", parameters = parameters)
            val revision = response.getLong("revision")
            val extended = response.optInt("format") == 2
            val base = if (extended) state.cloud else state.cloud.baseFields()
            val local = if (extended) state.local else state.local.baseFields()
            val cloud = if (response.has("items")) readTodoSnapshot(response) else {
                check(state.revision == revision) { "待办同步版本不一致" }
                if (local == base) return false
                base
            }
            val merged = mergeTodos(base, local, cloud)
            val updatedLocal = if (extended) merged else merged.withLocalDetails(state.local)
            val savedRevision = if (merged == cloud) revision else {
                try {
                    call(current, "POST", "/todos", merged.todoBody(extended).put("revision", revision)).getLong("revision")
                } catch (error: ApiFailure) {
                    if (error.code != "TODO_REVISION_CHANGED") throw error
                    return@repeat
                }
            }
            if (synchronized(lock) { book !== current }) return false
            if (todoStore.applyCloud(user, state.local, updatedLocal, savedRevision, merged)) todoChanges.forEach { it(user) }
            return !extended && updatedLocal.baseFields() != merged
        }
        return true
    }

    private fun syncLedger(current: LocalLedger): Boolean {
        var changed = false
        return try {
            changed = pull(current)
            var submitted = false
            val blocked = mutableSetOf<String>()
            val queue = synchronized(lock) { if (book === current) current.outbox() else emptyList() }
            for (change in queue) {
                if (change.problem != null || change.dependsOn(blocked)) {
                    blocked.addAll(change.affected)
                    continue
                }
                val present = synchronized(lock) { book === current && current.hasChange(change.key) }
                if (!present) continue
                submitted = true
                try {
                    val received = submit(current, change)
                    synchronized(lock) {
                        if (book === current) current.transaction {
                            current.apply(received)
                            current.remove(change.key)
                        }
                    }
                } catch (error: ApiFailure) {
                    if (error.status !in listOf(400, 404, 409, 410, 413) || error.code == "ACCOUNT_CHANGED") throw error
                    synchronized(lock) {
                        if (book === current) current.transaction {
                            val index = error.details?.optInt("operationIndex", 0) ?: 0
                            val op = change.operations.getOrNull(index)
                            val latest = error.details?.optJSONObject("current")
                            if (op != null && latest != null) current.apply(listOf(LedgerRecord(op.entity, op.id, latest)))
                            current.revise(change.copy(problem = error.message ?: "同步失败", problemIndex = index))
                        }
                    }
                    blocked.addAll(change.affected)
                }
                changed = true
            }
            if (submitted && pull(current)) changed = true
            false
        } catch (_: LoginRequired) {
            synchronized(lock) { if (book === current) needsLogin = true }
            changed = true
            false
        } catch (_: Exception) {
            true
        } finally {
            if (changed) notifyChange()
        }
    }

    private fun call(book: LocalLedger, method: String, path: String, body: JSONObject? = null, key: String? = null,
        parameters: Map<String, String> = emptyMap(),
    ): JSONObject = try {
        api.call(method, path, body, key, parameters, expectedUser = book.owner.userId)
    } catch (error: ApiFailure) {
        if (error.code == "ACCOUNT_CHANGED") throw LoginRequired("会话账号已变化，请重新登录")
        throw error
    }

    private fun pull(current: LocalLedger): Boolean {
        val cursor = synchronized(lock) {
            if (book !== current) return false
            current.cursor
        } ?: return snapshot(current)
        var after = cursor
        var until: Long? = null
        var updated = false
        try {
            do {
                val response = call(current, "GET", "/sync", parameters = buildMap {
                    put("cursor", after.toString())
                    until?.let { put("until", it.toString()) }
                })
                val next = response.getLong("nextCursor")
                until = response.getLong("until")
                val events = response.getJSONArray("changes").objects().map(LedgerRecord::read)
                synchronized(lock) {
                    if (book !== current) return false
                    if (events.isNotEmpty() || next != after) current.apply(events, next)
                }
                updated = updated || events.isNotEmpty()
                after = next
            } while (response.optBoolean("hasMore"))
        } catch (error: ApiFailure) {
            if (error.code !in setOf("SYNC_RESET_REQUIRED", "INVALID_CURSOR")) throw error
            return snapshot(current)
        }
        return updated
    }

    private fun snapshot(current: LocalLedger): Boolean {
        val rows = mutableListOf<LedgerRecord>()
        var cursor: Long? = null
        var after: String? = null
        do {
            val response = call(current, "GET", "/snapshot", parameters = buildMap {
                put("limit", "1000")
                cursor?.let { put("cursor", it.toString()) }
                after?.let { put("after", it) }
            })
            cursor = response.getLong("cursor")
            val data = response.getJSONObject("data")
            data.getJSONArray("categories").objects().forEach { rows += LedgerRecord("category", it.getString("id"), it) }
            data.getJSONArray("records").objects().forEach { rows += LedgerRecord("transaction", it.getString("id"), it) }
            after = response.optString("nextAfter").takeUnless { it == "null" || it.isBlank() }
        } while (after != null)
        synchronized(lock) {
            if (book !== current) return false
            current.apply(rows, cursor, replace = true)
        }
        return true
    }

    private fun submit(current: LocalLedger, change: LedgerChange): List<LedgerRecord> {
        val draft = change.create
        if (draft == null) {
            val response = call(current, "POST", "/batch",
                json("operations" to JSONArray(change.operations.map(LedgerOperation::body))), change.key)
            return response.getJSONArray("events").objects().map(LedgerRecord::read)
        }
        val data = try {
            call(current, "POST", "/transactions", draft.requestBody(), draft.key).getJSONObject("data")
        } catch (error: ApiFailure) {
            if (!draft.recoverCategory && error.code == "INVALID_TRANSACTION" && draft.entry.category.isNotBlank()) {
                val next = change.copy(create = draft.copy(recoverCategory = true))
                synchronized(lock) { if (book === current) current.revise(next) }
                return submit(current, next)
            }
            if (error.code != "ID_EXISTS") throw error
            val existing = try {
                call(current, "GET", "/transactions/${LedgerApi.encode(draft.entry.id)}").getJSONObject("data")
            } catch (missing: ApiFailure) {
                if (missing.status == 404) throw error
                throw missing
            }
            val comparable = Entry.read(existing).copy(version = 0, createdAt = draft.entry.createdAt)
            if (comparable != draft.entry) {
                if (!draft.recoverCategory || draft.categorySnapshot == null ||
                    comparable.copy(category = draft.entry.category) != draft.entry) throw error
                val cat = call(current, "GET", "/categories/${LedgerApi.encode(comparable.category)}").getJSONObject("data")
                if (CategorySnapshot(cat.getString("name"), cat.getString("type")) != draft.categorySnapshot) throw error
            }
            existing
        }
        return listOf(LedgerRecord("transaction", draft.entry.id, data))
    }

    companion object {
        @Volatile private var instance: LedgerRepository? = null
        fun get(context: Context): LedgerRepository = instance ?: synchronized(this) {
            instance ?: LedgerRepository(context.applicationContext).also { instance = it }
        }
    }
}
