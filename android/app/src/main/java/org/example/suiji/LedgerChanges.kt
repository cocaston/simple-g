package org.example.suiji

import org.json.JSONArray
import org.json.JSONObject

internal data class LedgerRecord(val entity: String, val id: String, val data: JSONObject) {
    val version get() = data.getInt("version")
    val deleted get() = data.optBoolean("deleted")
    val key get() = "$entity/$id"

    companion object {
        fun read(value: JSONObject) = LedgerRecord(value.getString("entity"), value.getString("id"), value.getJSONObject("data"))
    }
}

internal data class LedgerOperation(
    val entity: String,
    val action: String,
    val id: String,
    val data: JSONObject? = null,
    val version: Int? = null,
    val replacement: String? = null,
) {
    val recordKey get() = "$entity/$id"

    fun body() = json("entity" to entity, "action" to action, "id" to id).apply {
        data?.let { put("data", it) }
        version?.let { put("version", it) }
        replacement?.let { put("replacementId", it) }
    }

    companion object {
        fun read(value: JSONObject) = LedgerOperation(
            value.getString("entity"), value.getString("action"), value.getString("id"), value.optJSONObject("data"),
            value.optInt("version").takeIf { value.has("version") }, value.optString("replacementId").ifBlank { null },
        )
    }
}

internal data class LedgerChange(
    val key: String,
    val operations: List<LedgerOperation>,
    val create: Pending? = null,
    val problem: String? = null,
    val problemIndex: Int = 0,
    val alsoAffected: Set<String> = emptySet(),
) {
    val affected get() = operations.mapTo(alsoAffected.toMutableSet(), LedgerOperation::recordKey)

    fun dependsOn(keys: Set<String>): Boolean = alsoAffected.any(keys::contains) || operations.any { operation ->
        operation.recordKey in keys ||
            operation.replacement?.let { "category/$it" in keys } == true ||
            operation.data?.optString("category")?.let { "category/$it" in keys } == true
    }

    fun body() = json("operations" to JSONArray(operations.map(LedgerOperation::body))).apply {
        create?.let { put("create", it.body()) }
        problem?.let { put("problem", it); put("problemIndex", problemIndex) }
    }

    companion object {
        fun read(key: String, value: JSONObject) = LedgerChange(
            key, value.getJSONArray("operations").objects().map(LedgerOperation::read),
            value.optJSONObject("create")?.let(Pending::read), value.optString("problem").ifBlank { null },
            value.optInt("problemIndex"),
        )
    }
}

internal data class LedgerConflict(
    val key: String,
    val message: String,
    val local: LedgerOperation,
    val remote: LedgerRecord?,
    val canKeepLocal: Boolean,
    val localCopy: Entry? = null,
    val relatedKeys: List<String>,
)

internal fun projectLedger(
    baseline: List<LedgerRecord>,
    changes: List<LedgerChange>,
): Map<String, LedgerRecord> {
    val view = baseline.filterNot(LedgerRecord::deleted).associateByTo(LinkedHashMap(), LedgerRecord::key)
    for (change in changes) {
        for (operation in change.operations) {
            val key = operation.recordKey
            val previous = view[key]
            if (operation.action == "delete") {
                view.remove(key)
                val replacement = operation.replacement
                if (operation.entity == "category" && replacement != null) {
                    for ((entryKey, entry) in view) {
                        if (entry.entity == "transaction" && entry.data.optString("category") == operation.id) {
                            val data = JSONObject(entry.data.toString()).put("category", replacement)
                                .put("version", entry.version + 1)
                            view[entryKey] = entry.copy(data = data)
                        }
                    }
                }
                continue
            }
            val data = JSONObject(previous?.data?.toString() ?: "{}")
            operation.data?.let { patch -> patch.keys().forEach { data.put(it, patch.get(it)) } }
            data.put("id", operation.id).put("deleted", false).put("version", (operation.version ?: 0) + 1)
            view[key] = LedgerRecord(operation.entity, operation.id, data)
        }
    }
    return view
}
