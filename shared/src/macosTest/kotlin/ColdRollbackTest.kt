package com.rhodes.privatechat.shared.iosbridge

import com.rhodes.privatechat.shared.db.DatabaseLocations
import com.rhodes.privatechat.shared.db.RhodesDatabase
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID
import kotlin.test.*

class ColdRollbackTest {
    @Test fun invalidStagingAndRoundTrip() {
        val dir = NSTemporaryDirectory() + "rollback-" + NSUUID().UUIDString
        val target = "$dir/current.db"
        val pending = BackupBridge.pendingPath(target)
        fun make(name: String, rows: Int): ByteArray {
            val path = "$dir/$name.db"
            val driver = DatabaseLocations.createDriverAt(path)
            try {
                repeat(rows) { i ->
                    driver.execute(null, "INSERT INTO impressions(ownerType,ownerId,factKey) VALUES ('operator','qa','f$i')", 0)
                }
            } finally { driver.close() }
            return assertNotNull(IosFileSupport.readBytes(path))
        }
        val original = make("current", 1)
        val next = make("next", 3)
        for (bad in listOf(next.copyOf(100), next.copyOf().apply { this[60] = 1 }, next.copyOf().apply { this[63] = 0 })) {
            assertTrue(IosFileSupport.writeBytes(pending, bad))
            assertEquals(BackupColdRestoreResult.INVALID, BackupBridge.restoreAtColdLaunch(target))
            assertContentEquals(original, IosFileSupport.readBytes(target))
        }
        for ((snapshot, count) in listOf(next to 3L, original to 1L)) {
            assertTrue(IosFileSupport.writeBytes(pending, snapshot))
            assertEquals(BackupColdRestoreResult.APPLIED, BackupBridge.restoreAtColdLaunch(target))
            assertEquals(BackupColdRestoreResult.NONE, BackupBridge.restoreAtColdLaunch(target))
            val driver = DatabaseLocations.createDriverAt(target)
            try { assertEquals(count, RhodesDatabase(driver).impressionsQueries.countAll("operator").executeAsOne()) }
            finally { driver.close() }
        }
        assertContentEquals(next, IosFileSupport.readBytes("$dir/next.db"))
    }
}
