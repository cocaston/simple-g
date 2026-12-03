package org.example.suiji

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingSyncTest {
    private fun change(id: String) = LedgerChange(id, listOf(LedgerOperation("transaction", "update", id, version = 1)))

    @Test fun anUnresolvedWriteBlocksOnlyLaterWritesToTheSameRecord() {
        val blocked = change("first").affected
        assertTrue(change("first").dependsOn(blocked))
        assertFalse(change("second").dependsOn(blocked))
    }

    @Test fun aCategoryMigrationAlsoBlocksWritesToItsAffectedTransactions() {
        val migration = LedgerChange("migration", listOf(LedgerOperation("category", "delete", "food", version = 3,
            replacement = "groceries")), alsoAffected = setOf("transaction/lunch"))
        assertTrue(change("lunch").dependsOn(migration.affected))
        assertFalse(change("bus").dependsOn(migration.affected))
        assertTrue(migration.dependsOn(setOf("category/groceries")))
    }
}
