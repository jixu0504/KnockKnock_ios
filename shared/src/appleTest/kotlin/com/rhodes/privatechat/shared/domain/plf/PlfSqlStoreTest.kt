package com.rhodes.privatechat.shared.domain.plf

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.rhodes.privatechat.shared.db.RhodesDatabase
import platform.Foundation.NSUUID
import platform.Foundation.NSTemporaryDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 真实 SQLite 路径（appleTest → macosArm64Test / iosTest 都能跑）：
 * 4 张 plf_* 表在 fresh schema 里存在、schema 版本 = 39（38 个迁移 + 1，M2-D 后）、
 * PlfSqlStore 的 upsert/证据 join/重建幂等与内存实现一致。
 */
class PlfSqlStoreTest {

    private fun newDriverName(): String = "plf_sql_test_${NSUUID().UUIDString}.db"

    /** Keep file-backed tests independent of the process working directory. */
    private fun openDriver(name: String = newDriverName()): NativeSqliteDriver =
        NativeSqliteDriver(
            RhodesDatabase.Schema,
            name,
            onConfiguration = { config ->
                config.copy(extendedConfig = config.extendedConfig.copy(basePath = NSTemporaryDirectory().trimEnd('/')))
            },
        )

    private fun queryStrings(driver: SqlDriver, sql: String, column: Int = 0): List<String> {
        val out = mutableListOf<String>()
        driver.executeQuery(null, sql, { cursor ->
            while (cursor.next().value) {
                cursor.getString(column)?.let { out += it }
            }
            QueryResult.Value(Unit)
        }, 0)
        return out
    }

    @Test
    fun freshSchemaStampsVersion35AndCreatesPlfTables() {
        val driver = openDriver()
        try {
            assertEquals(39L, RhodesDatabase.Schema.version, "38 个迁移文件 + 1 = schema 39（M2-D 38.sqm behavior_decisions）")
            val tables = queryStrings(driver, "SELECT name FROM sqlite_master WHERE type='table'").toSet()
            listOf("plf_samples", "plf_features", "plf_evidence", "plf_feedback").forEach {
                assertTrue(it in tables, "fresh schema 缺少表 $it")
            }
            val indexes = queryStrings(driver, "SELECT name FROM sqlite_master WHERE type='index'").toSet()
            listOf("plf_samples_owner", "plf_features_owner", "plf_evidence_feature").forEach {
                assertTrue(it in indexes, "缺少索引 $it")
            }
            val userVersion = driver.executeQuery(null, "PRAGMA user_version", { cursor ->
                cursor.next()
                QueryResult.Value(cursor.getLong(0))
            }, 0).value
            assertEquals(39L, userVersion)
        } finally {
            driver.close()
        }
    }

    @Test
    fun sqlStoreRoundTripEvidenceTraceAndIdempotentRebuild() {
        val driver = openDriver()
        try {
            val store = PlfSqlStore(RhodesDatabase(driver))
            val plf = PlfProfileService(store)
            val now = 1_800_000_000_000L
            val texts = listOf(
                "今天走了两公里 有点累",
                "咖啡还是那家 有点苦",
                "明天再说吧",
                "烦，不想动😩\n就这样",
            )
            val imported = plf.ingestor.importTexts(
                ownerId = "zzz001",
                texts = texts,
                provenance = PlfProvenance.USER_IMPORT.key,
                confirmed = true,
                nowMs = now,
            )
            assertEquals(4, imported.inserted)
            assertNotNull(imported.rebuild)
            assertTrue(imported.rebuild!!.featureCount > 0)

            // 去重：同一文本再导入不会新增行
            val duplicate = plf.ingestor.importTexts("zzz001", listOf(texts[0]), PlfProvenance.USER_IMPORT.key, true, now)
            assertEquals(0, duplicate.inserted)
            assertEquals(1, duplicate.skippedDuplicate)
            assertEquals(4, plf.samples("zzz001").size)

            // 证据链：join 出 featureKey，且能回溯到样本原文
            val trail = plf.evidenceIndex.trail("zzz001")
            assertTrue(trail.isNotEmpty())
            val sampleIds = plf.samples("zzz001").map { it.id }.toSet()
            trail.forEach { row ->
                assertTrue(row.sampleId in sampleIds, "证据悬空：$row")
                assertTrue(row.excerpt.isNotBlank() && row.excerpt.length <= PLF_EXCERPT_MAX)
                assertTrue(row.featureKey.isNotBlank())
            }
            assertTrue(plf.evidenceIndex.featureKeysWithoutEvidence("zzz001").isEmpty())

            // 重建幂等（SQLite 路径同样成立）
            val first = plf.rebuild("zzz001", now)
            val firstKeys = store.features("zzz001").map { it.featureKey }.toSet()
            val firstEvidence = store.countEvidence("zzz001")
            val second = plf.rebuild("zzz001", now)
            assertEquals(firstKeys, store.features("zzz001").map { it.featureKey }.toSet())
            assertEquals(first.featureCount, second.featureCount)
            assertEquals(firstEvidence, second.evidenceCount)

            // 明确否定 + 检索块
            plf.addExplicitNegative("zzz001", listOf("绷不住了"), nowMs = now)
            val block = plf.retriever.retrieve(
                operatorId = "zzz001",
                contexts = setOf(PlfContexts12.FOOD),
                surface = PlfSurface.MOMENT,
                nowMs = now,
            )
            assertTrue(block.text.contains("不要用「绷不住了」"), block.text)
            assertTrue(block.text.contains("负向约束"), block.text)

            // 删除样本 + 重建
            val target = plf.samples("zzz001").first()
            val afterDelete = plf.deleteSample("zzz001", target.id, now)
            assertNotNull(afterDelete)
            assertEquals(3, afterDelete!!.sampleCount)

            // 反馈表可用（Phase 6 接线前先验证落库）
            val feedbackId = store.insertFeedback(
                PlfFeedbackWrite(
                    ownerId = "zzz001",
                    featureKey = PlfFeatureKeys.NEGATIVE_FORCED_PUNCHLINE,
                    kind = "reject",
                    surface = PlfSurface.MOMENT.key,
                    beforeText = "又是蛋包饭 这个月第二十七碗 账记长官头上",
                    afterText = "",
                    payload = "{\"matchedDetectors\":[\"forced_punchline\"]}",
                    createdAt = now,
                ),
            )
            assertTrue(feedbackId > 0)
            assertEquals(1, store.countFeedback("zzz001", "reject"))
        } finally {
            driver.close()
        }
    }
}