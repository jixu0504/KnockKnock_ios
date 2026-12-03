package com.rhodes.privatechat.shared.iosbridge

import com.rhodes.privatechat.shared.db.DatabaseWrapper
import com.rhodes.privatechat.shared.domain.data.DatabaseMessageMaxIdSource
import com.rhodes.privatechat.shared.domain.data.MessageIdAllocator
import com.rhodes.privatechat.shared.settings.SettingsRepository
import com.rhodes.privatechat.shared.sync.MediaSync
import com.rhodes.privatechat.shared.sync.FolderStore
import com.rhodes.privatechat.shared.sync.SyncConflictDto
import com.rhodes.privatechat.shared.sync.SyncEngine
import com.rhodes.privatechat.shared.sync.SyncStatusSnapshot
import kotlin.concurrent.Volatile
import kotlin.experimental.ExperimentalObjCName
import kotlin.native.ObjCName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * 跨设备同步的 Swift 唯一入口（计划书 v1.1 §7.1）。
 *
 * 刻意做成窄门面：SwiftUI 只看到本类，看不到 [SyncEngine] / [FolderStore] 之外的内部实现
 * （`SyncMapRepo` / `SyncRowMapper` / `LamportClock` 全在 Kotlin 内部）。
 *
 * 与 Swift 的边界：
 *  - **文件语义在 Swift**：Swift 的 `MacFolderStore` 实现 Kotlin `FolderStore`（ObjC 名
 *    `SyncFolderStore`），启动时经 [provideFolderStore] 交给本类；Kotlin 侧零平台文件 API。
 *  - **数据语义在 Kotlin**：扫描脏行、JSONL、Lamport/LWW、游标、冲突留痕全走 [SyncEngine]。
 *  - 线程：`sync` 在 [workScope] 跑，回调切回 [mainScope]（Swift 期望主线程）。
 *
 * 互斥：重复触发由 [SyncEngine] 内部的全局 Mutex 串行化，重复调用排队执行（§7.2）。
 */
@OptIn(ExperimentalObjCName::class)
@ObjCName(swiftName = "SyncBridge")
class SyncBridge internal constructor(
    dbWrapper: DatabaseWrapper,
    private val settings: SettingsRepository,
    private val workScope: CoroutineScope,
    private val mainScope: CoroutineScope,
    defaultDeviceName: String,
) {
    private val allocator = MessageIdAllocator(DatabaseMessageMaxIdSource(dbWrapper.database), settings)
    private val mediaSync = MediaSync()
    private val engine = SyncEngine(
        db = dbWrapper.database,
        settings = settings,
        allocator = allocator,
        mediaSync = mediaSync,
        defaultDeviceName = defaultDeviceName,
    )

    @Volatile
    private var store: FolderStore? = null

    // ---------- 目录接入（Swift 侧实现 SyncFolderStore 后注入） ----------

    /** 注入 Swift 的文件夹实现（`MacFolderStore`）；传 null 表示未接入。 */
    fun provideFolderStore(store: FolderStore?) {
        this.store = store
    }

    /**
     * 触发目录选择：Swift `requestAccess()` 内部弹 `NSOpenPanel` 并持久化 security-scoped
     * bookmark。回调在主线程，参数为选中路径；空串 = 用户取消或不可用。
     */
    fun requestFolder(onDone: (String) -> Unit) {
        mainScope.launch {
            val path = runCatching { store?.requestAccess() }.getOrNull().orEmpty()
            onDone(path)
        }
    }

    // ---------- 设置 ----------

    fun deviceName(): String = engine.deviceId()

    /** 返回清洗后的设备短名（非法字符会被替换/截断）。改名等于新设备。 */
    fun setDeviceName(name: String): String = engine.setDeviceId(name)

    fun enabled(): Boolean = engine.enabled()

    fun setEnabled(value: Boolean) = engine.setEnabled(value)

    // ---------- 状态 / 诊断（只读快照，Swift 侧无需理解 Kotlin 类型） ----------

    fun status(): SyncStatusSnapshot = engine.status()

    fun diagnostics(): List<SyncConflictDto> = engine.diagnostics()

    fun mappedRows(): Long = engine.mappedRows()

    fun dirtyRows(): Long = engine.dirtyRows()

    /** 冲突副本判定（诊断展示用）：文件名不是当前已知合法设备名即为 iCloud 冲突副本。 */
    fun isConflictCopy(name: String): Boolean = engine.isConflictCopy(name)

    // ---------- 触发 ----------

    /**
     * 跑一轮同步。`manual=true` 时忽略「同步已关闭」开关（设置页「立即同步」用）。
     * 回调在主线程，携带本轮结束状态；任何异常都收敛成 `failed` 状态，绝不抛给 Swift。
     */
    fun sync(manual: Boolean, onDone: (SyncStatusSnapshot) -> Unit) {
        workScope.launch {
            val snapshot = try {
                engine.run(store, manual)
            } catch (t: Throwable) {
                // engine.run 内部已把常规失败转成 failed 状态；这里是最后兜底（如取消）。
                engine.status()
            }
            mainScope.launch { onDone(snapshot) }
        }
    }

    /**
     * 强制全量重读：把所有对端游标归 0，重放整份日志（按 uid 幂等），用于补回历史丢行。
     * 与 [sync] 同一把引擎 Mutex，重复触发排队。
     */
    fun resyncAll(onDone: (SyncStatusSnapshot) -> Unit) {
        workScope.launch {
            val snapshot = try {
                engine.run(store, manual = true, fullRescan = true)
            } catch (t: Throwable) {
                engine.status()
            }
            mainScope.launch { onDone(snapshot) }
        }
    }

    // ---------- 图片按需下载（渲染缺图时由 Swift 调用） ----------

    /**
     * 本地缺图时从同步目录拉取到独立目录 media-synced。`true` = 现在可解析（已存在或刚下载成功）。
     * 回调在主线程；任何异常收敛为 false，不阻塞/不崩溃（渲染保留占位、可重试）。
     */
    fun ensureMedia(imageId: String, onDone: (Boolean) -> Unit) {
        workScope.launch {
            val ok = try {
                mediaSync.ensureSynced(imageId, store)
            } catch (t: Throwable) {
                false
            }
            mainScope.launch { onDone(ok) }
        }
    }

    /** 清理整个 media-synced 目录（下次渲染会再次按需拉回）。 */
    fun clearSyncedMedia(): Boolean = runCatching { mediaSync.clearSynced() }.getOrDefault(false)

    /** media-synced 目录占用字节数（设置页展示，可选）。 */
    fun syncedMediaBytes(): Long = runCatching { mediaSync.syncedMediaBytes() }.getOrDefault(0L)
}
