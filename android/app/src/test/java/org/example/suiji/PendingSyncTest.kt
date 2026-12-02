package org.example.suiji

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.time.LocalDate

class PendingSyncTest {
    private fun draft(id: String) = Pending(
        Entry(id, LocalDate.of(2026, 11, 30), "expense", 1200, "food", ""),
        "request-$id",
    )

    @Test fun keepsAnInvalidEntryAndSavesTheFollowingEntry() {
        val invalid = draft("old")
        val valid = draft("new")
        val queue = mutableListOf(invalid, valid)
        val submitOrder = mutableListOf<String>()
        val rejected = syncPendingEntries(queue.toList(), { item ->
            submitOrder.add(item.key)
            if (item == invalid) throw ApiFailure(400, "INVALID_TRANSACTION", "请选择分类")
        }, { id -> queue.removeAll { it.entry.id == id } })

        assertEquals(listOf(invalid.key, valid.key), submitOrder)
        assertEquals(listOf(invalid), queue)
        assertEquals(mapOf(invalid.entry.id to "请选择分类"), rejected)
    }

    @Test fun stopsBeforeTheNextEntryOnConnectionOrAccountFailure() {
        for (failure in listOf(IOException("断开连接"), ApiFailure(409, "ACCOUNT_CHANGED", "账号已变化"))) {
            val completed = draft("completed")
            val interrupted = draft("interrupted")
            val untouched = draft("untouched")
            val removed = mutableListOf<String>()
            val tried = mutableListOf<String>()
            val thrown = assertThrows(Exception::class.java) {
                syncPendingEntries(listOf(completed, interrupted, untouched), { item ->
                    tried.add(item.key)
                    if (item == interrupted) throw failure
                }, { id -> removed.add(id) })
            }
            assertSame(failure, thrown)
            assertEquals(listOf(completed.key, interrupted.key), tried)
            assertEquals(listOf(completed.entry.id), removed)
        }
    }
}
