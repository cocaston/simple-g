package org.example.suiji

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject
import java.time.LocalDate

internal class LocalLedger(private val vault: Vault, val owner: Session) {
    private val scope = vault.accountFile("ledger", owner.userId)
    private val dataKey by lazy { vault.dataKey("$scope-key") }
    private val db = if (owner.demo) SQLiteDatabase.create(null)
        else SQLiteDatabase.openOrCreateDatabase(vault.storageFile("$scope.sqlite"), null)

    init {
        try {
            check(db.version in 0..1) { "本机账本版本较新，请更新应用" }
            transaction {
                db.execSQL("CREATE TABLE IF NOT EXISTS records (entity TEXT NOT NULL, id TEXT NOT NULL, version INTEGER NOT NULL, day TEXT, payload BLOB NOT NULL, PRIMARY KEY(entity,id))")
                db.execSQL("CREATE INDEX IF NOT EXISTS records_by_day ON records(entity,day)")
                db.execSQL("CREATE TABLE IF NOT EXISTS outbox (sequence INTEGER PRIMARY KEY AUTOINCREMENT, key TEXT NOT NULL UNIQUE, payload BLOB NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS affected_records (change_key TEXT NOT NULL, record_key TEXT NOT NULL, PRIMARY KEY(change_key,record_key))")
                db.execSQL("CREATE TABLE IF NOT EXISTS ledger_state (key TEXT PRIMARY KEY, value INTEGER NOT NULL)")
                db.version = 1
            }
        } catch (error: Exception) {
            db.close()
            throw error
        }
    }

    private fun packed(key: String, value: JSONObject) =
        if (owner.demo) value.toString().toByteArray(Charsets.UTF_8) else vault.seal("$scope/$key", value, dataKey)

    private fun unpacked(key: String, bytes: ByteArray) =
        if (owner.demo) JSONObject(bytes.toString(Charsets.UTF_8)) else vault.unseal("$scope/$key", bytes, dataKey)

    fun <T> transaction(action: () -> T): T {
        db.beginTransaction()
        try {
            val result = action()
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    private fun state(key: String) = db.rawQuery("SELECT value FROM ledger_state WHERE key=?", arrayOf(key)).use {
        if (it.moveToFirst()) it.getLong(0) else null
    }

    private fun state(key: String, value: Long) {
        db.execSQL("INSERT OR REPLACE INTO ledger_state VALUES (?,?)", arrayOf<Any>(key, value))
    }

    val cursor get() = state("cursor")
    val migrated get() = state("vaultMigrated") != null
    fun markMigrated() = state("vaultMigrated", 1)

    fun record(entity: String, id: String): LedgerRecord? =
        db.rawQuery("SELECT payload FROM records WHERE entity=? AND id=?", arrayOf(entity, id)).use {
            if (it.moveToFirst()) LedgerRecord(entity, id, unpacked("record/$entity/$id", it.getBlob(0))) else null
        }

    fun records(start: LocalDate? = null, end: LocalDate? = null): List<LedgerRecord> {
        val where = if (start == null || end == null) "entity='category'" else
            "entity='category' OR (entity='transaction' AND day BETWEEN ? AND ?)"
        val args = if (start == null || end == null) emptyArray() else arrayOf(start.toString(), end.toString())
        return db.rawQuery("SELECT entity,id,payload FROM records WHERE $where ORDER BY rowid", args).use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    val entity = rows.getString(0)
                    val id = rows.getString(1)
                    add(LedgerRecord(entity, id, unpacked("record/$entity/$id", rows.getBlob(2))))
                }
            }
        }
    }

    fun entriesInCategory(id: String): List<LedgerRecord> = db.rawQuery(
        "SELECT id,payload FROM records WHERE entity='transaction' AND day IS NOT NULL", null,
    ).use { rows ->
        buildList {
            while (rows.moveToNext()) {
                val recordId = rows.getString(0)
                val data = unpacked("record/transaction/$recordId", rows.getBlob(1))
                if (data.optString("category") == id) add(LedgerRecord("transaction", recordId, data))
            }
        }
    }

    fun apply(records: Iterable<LedgerRecord>, cursor: Long? = null, replace: Boolean = false) = transaction {
        if (replace) db.delete("records", null, null)
        records.forEach(::putRecord)
        cursor?.let { state("cursor", it) }
    }

    private fun putRecord(record: LedgerRecord) {
        // A replayed write response can be older than a change already pulled.
        val version = db.rawQuery("SELECT version FROM records WHERE entity=? AND id=?", arrayOf(record.entity, record.id)).use {
            if (it.moveToFirst()) it.getInt(0) else -1
        }
        if (version > record.version) return
        val day = record.data.optString("date").takeIf { !record.deleted && it.isNotBlank() }
        db.replaceOrThrow("records", null, ContentValues().apply {
            put("entity", record.entity)
            put("id", record.id)
            put("version", record.version)
            put("day", day)
            put("payload", packed("record/${record.key}", record.data))
        })
    }

    fun outbox(): List<LedgerChange> = db.rawQuery("SELECT key,payload FROM outbox ORDER BY sequence", null).use { rows ->
        buildList {
            while (rows.moveToNext()) {
                val key = rows.getString(0)
                val affected = db.rawQuery("SELECT record_key FROM affected_records WHERE change_key=?", arrayOf(key)).use { refs ->
                    buildSet { while (refs.moveToNext()) add(refs.getString(0)) }
                }
                add(LedgerChange.read(key, unpacked("outbox/$key", rows.getBlob(1))).copy(alsoAffected = affected))
            }
        }
    }

    fun hasChange(key: String) = db.rawQuery("SELECT 1 FROM outbox WHERE key=?", arrayOf(key)).use { it.moveToFirst() }

    fun enqueue(change: LedgerChange) = transaction {
        db.insertOrThrow("outbox", null, ContentValues().apply {
            put("key", change.key)
            put("payload", packed("outbox/${change.key}", change.body()))
        })
        for (recordKey in change.alsoAffected) db.execSQL("INSERT INTO affected_records VALUES (?,?)", arrayOf(change.key, recordKey))
    }

    fun revise(change: LedgerChange) {
        db.update("outbox", ContentValues().apply {
            put("payload", packed("outbox/${change.key}", change.body()))
        }, "key=?", arrayOf(change.key))
    }

    fun remove(key: String) {
        db.delete("affected_records", "change_key=?", arrayOf(key))
        db.delete("outbox", "key=?", arrayOf(key))
    }

    fun close() = db.close()
}
