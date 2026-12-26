package com.rhodes.privatechat.shared.backup.chatimport

import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.settings.SettingsRepository
import com.russhwolf.settings.NSUserDefaultsSettings
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSUserDefaults

/**
 * macOS host wrapper for the same DB-backed chat import contract used by iOS.
 * Keeping this wrapper in the host test target lets CI exercise session matching,
 * ordering, deduplication and rollback without a simulator or a device.
 */
class MarkdownChatImportExecutionTestMacos : MarkdownChatImportExecutionTest() {
    companion object {
        private var counter = 0
    }

    @OptIn(ExperimentalForeignApi::class)
    override fun createEnv(): TestChatImportEnv {
        val unique = "${platform.posix.getpid()}_markdown_${counter++}"
        val driver = NativeSqliteDriver(
            RhodesDatabase.Schema,
            "markdown_chat_import_test_$unique.db",
            onConfiguration = { it.copy(inMemory = true) },
        )
        RhodesDatabase.Schema.create(driver)
        val database = RhodesDatabase(driver)
        val suiteName = "markdown_chat_import_test_$unique"
        return TestChatImportEnv(
            driver = driver,
            database = database,
            settings = SettingsRepository(NSUserDefaultsSettings(NSUserDefaults(suiteName = suiteName))),
            cleanup = {
                runCatching { NSUserDefaults.standardUserDefaults.removePersistentDomainForName(suiteName) }
            },
        )
    }
}

/** Host wrapper for the ZIP chat backup importer (messages, media, archives and rollback). */
class ChatImportGoldenTestMacos : ChatImportGoldenTest() {
    companion object {
        private var counter = 0
    }

    @OptIn(ExperimentalForeignApi::class)
    override fun createEnv(): TestChatImportEnv {
        val unique = "${platform.posix.getpid()}_zip_${counter++}"
        val driver = NativeSqliteDriver(
            RhodesDatabase.Schema,
            "zip_chat_import_test_$unique.db",
            onConfiguration = { it.copy(inMemory = true) },
        )
        RhodesDatabase.Schema.create(driver)
        val database = RhodesDatabase(driver)
        val suiteName = "zip_chat_import_test_$unique"
        return TestChatImportEnv(
            driver = driver,
            database = database,
            settings = SettingsRepository(NSUserDefaultsSettings(NSUserDefaults(suiteName = suiteName))),
            cleanup = {
                runCatching { NSUserDefaults.standardUserDefaults.removePersistentDomainForName(suiteName) }
            },
        )
    }
}
