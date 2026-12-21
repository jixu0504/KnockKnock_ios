package com.rhodes.privatechat.shared.iosbridge

import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.rhodes.privatechat.shared.data.KnowledgeBaseRepository
import com.rhodes.privatechat.shared.db.DatabaseWrapper
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.knowledge.KnowledgeBaseContextBuilder
import com.rhodes.privatechat.shared.model.KnowledgeBase
import com.rhodes.privatechat.shared.model.OperatorKnowledgeBaseAssignment
import com.rhodes.privatechat.shared.settings.SettingsRepository
import com.rhodes.privatechat.shared.vector.*
import com.russhwolf.settings.NSUserDefaultsSettings
import kotlinx.coroutines.*
import platform.Foundation.NSUserDefaults
import platform.Foundation.NSUUID
import kotlin.test.*
import kotlin.time.TimeSource

class SemanticRecallAuditTest {
    @Test fun localParaphraseRecall() = runBlocking {
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, "semantic-qa", onConfiguration = { it.copy(inMemory = true) })
        val suite = "test.semantic." + NSUUID().UUIDString
        val defaults = NSUserDefaults(suiteName = suite)
        try {
            val db = DatabaseWrapper().also { it.injectForTest(RhodesDatabase(driver)) }
            val repo = KnowledgeBaseRepository(db)
            val store = LocalVectorStoreGateway(db)
            val settings = SettingsRepository(NSUserDefaultsSettings(defaults)).apply { vectorProviderMode = "local" }
            val vectors = MemoryVectorService(settings, store)
            val signature = vectors.currentEmbeddingSignature()
            val principal = "group-knowledge:group_qa"
            val books = (0..11).map { "book" + it.toString().padStart(2, '0') }
            // Answer, paraphrase with partial word overlap, and disjoint paraphrase.
            val cases = listOf(
                Triple("末班列车深夜停运","夜里最后一班列车几点停","地铁最晚几点还能坐"),
                Triple("雨天可在前台借伞","下雨了到哪借伞","哪里能领遮水用具免得淋湿"),
                Triple("宠物医院提供猫咪疫苗接种","小猫去哪里接种疫苗","给毛孩子打防病针去哪儿"),
                Triple("图书馆允许线上续借","图书馆怎么续借","没读完如何延期归还"),
                Triple("故障机车由修理铺拖走","机车坏了修理铺能拖吗","摩托抛锚谁来救援"),
                Triple("遗失钱包请到服务台登记","钱包遗失怎么登记","掉了皮夹子找谁报备"),
                Triple("屋顶花园适合观赏流星","在哪个花园看流星","想看夜空划过的光去哪里"),
                Triple("东岸渡轮可携带自行车","渡轮能带自行车吗","踩脚踏板的代步工具能上船吗"),
                Triple("甜品店接受生日蛋糕预订","哪里能预订生日蛋糕","庆祝长大一岁的奶油点心去哪提前买"),
                Triple("地下车库设有充电桩","车库里能充电吗","新能源座驾去哪补能"),
                Triple("社区诊所周日不营业","诊所周日开门吗","礼拜天能找大夫看病吗"),
                Triple("音乐厅禁止摄影录像","音乐厅让录像吗","听演奏时能拍照吗")
            )
            val distractors = listOf("公园夜间开放","码头售票时间","前台提供地图","车站商铺招租","周末看电影","图书馆门前施工","海边展览预约","广场音乐表演","维修工具清单","社区餐厅菜单","小店甜点打折","宠物用品上新")
            for ((i,id) in (books+"denied").withIndex()) {
                repo.save(KnowledgeBase(id,id,"",indexStatus="ready",indexedEmbeddingSignature=signature,createdAt=1,updatedAt=1),emptyList())
                repeat(135) { n ->
                    val key = id + n.toString().padStart(3,'0')
                    val body = when {
                        id == "denied" -> "禁止混入" + cases[n%12].third
                        n == 134 -> cases[i].first
                        else -> distractors[(n+i)%12] + "第" + (i*135+n) + "区"
                    }
                    store.upsert(VectorMemory(key,"knowledge_base",id,"chunk",key,body,
                        embedding=vectors.embedForDiagnostics(body),embeddingSignature=signature))
                }
            }
            repo.replaceAssignments(principal,books.mapIndexed { i,id -> OperatorKnowledgeBaseAssignment(principal,id,sortOrder=i) })
            val builder = KnowledgeBaseContextBuilder(repo,vectors)
            suspend fun search(query: String): List<String> {
                val result = builder.forOperatorRecall(principal,query,4,1400,books.toSet(),perBookResults=10,prioritizeGroupTerms=true)
                assertFalse("禁止混入" in result.text || result.hits.any { it.book !in books })
                return result.injectedHits.map { it.snippet }
            }
            for (mode in listOf("partial","indirect")) {
                var first = 0
                var four = 0
                for ((answer,partial,indirect) in cases) {
                    assertTrue(answer.none { it in indirect })
                    val hits = search(if (mode=="partial") partial else indirect)
                    if (hits.firstOrNull()==answer) first++
                    if (answer in hits) four++
                }
                println("semantic071 mode=$mode n=12 top1=$first top4=$four")
            }
            val unrelated = listOf("怎样烤面包","谁会写代码","窗帘要怎么清洗","想练习毛笔字")
            val noise = unrelated.count { search(it).isNotEmpty() }
            println("semantic071 unrelated=4 false_hits=$noise")
        } finally {
            driver.close()
            defaults.removePersistentDomainForName(suite)
        }
    }
}
