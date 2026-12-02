package com.rhodes.privatechat.shared.db

import com.rhodes.privatechat.shared.sync.SyncSchema

actual class DatabaseWrapper {
    private var injectedDatabase: RhodesDatabase? = null

    /** 测试/诊断注入（仅 iosTest 使用；须在首次访问 [database] 前调用）：绕过默认 Application Support 路径。 */
    internal fun injectForTest(database: RhodesDatabase) {
        injectedDatabase = database
    }

    actual val database: RhodesDatabase by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        injectedDatabase ?: run {
            val driver = DatabaseLocations.createDefaultDriver()
            // 同步触发器必须早于任何业务写入：否则「开同步前发的消息」不会进影子表。
            SyncSchema.ensureTriggers(driver)
            RhodesDatabase(driver)
        }
    }
}
