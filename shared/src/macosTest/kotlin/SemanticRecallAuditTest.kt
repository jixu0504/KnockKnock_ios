package com.rhodes.privatechat.shared.iosbridge

import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.rhodes.privatechat.shared.data.KnowledgeBaseRepository
import com.rhodes.privatechat.shared.db.DatabaseWrapper
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.knowledge.KnowledgeBaseContextBuilder
import com.rhodes.privatechat.shared.knowledge.LocalGroupRanker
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
    @Test fun paraphraseCanMatchRelevantEvidenceNearEndOfLongExcerpt() {
        val ranker = LocalGroupRanker("机车抛锚找谁")
        val filler = "甲。".repeat(390)
        assertEquals(0.0, ranker.rank("知识库：机车抛锚\n" + filler).score)
        assertTrue(ranker.rank(filler + "摩托发生故障，由值班修理员接手。").let { it.score > 0.0 && "值班修理员" in it.excerpt })
        assertEquals(0.0, LocalGroupRanker("net").rank(filler + "internet").score)
    }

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
            // Separate topics frozen after choosing thresholds. Do not tune on these.
            val unseen = listOf(
                "旧街洗衣房提供衣物烘干服务" to "洗完的衣服没晒干去哪处理",
                "北门药房出售退烧药" to "发热了去哪买降温的药",
                "博物馆学生凭证半价" to "上学的人参观展品有没有优惠",
                "灯塔附近禁止无人机飞行" to "灯塔周围能放航拍器吗",
                "体育中心篮球场需要提前登记" to "想打篮球该怎么申请场地",
                "植物园樱花三月盛开" to "几月份去赏樱比较好",
                "广场喷泉晚上八点启动" to "夜里几点能看到喷水表演",
                "社区食堂为老人送餐上门" to "年纪大了可以让人把饭送到家吗",
                "电影院散场后有接驳巴士" to "看完电影还有公交接人吗",
                "南站行李寄存处收取押金" to "在南站暂放箱子要先交钱吗",
                "地下通道可供轮椅通行" to "行动不便的人怎么过马路",
                "面包店每日清晨出炉新鲜可颂" to "早上能买到刚烤好的牛角包吗"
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
            val timing = mutableListOf<Long>()
            suspend fun search(query: String, hybrid: Boolean = true): List<String> {
                val start = TimeSource.Monotonic.markNow()
                val result = builder.forOperatorRecall(principal,query,4,1400,books.toSet(),perBookResults=10,prioritizeGroupTerms=hybrid)
                if (hybrid) timing.add(start.elapsedNow().inWholeMilliseconds)
                assertNotEquals("timeout",result.reason)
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
            println("semantic071 first_ms=${timing.first()} p95_ms=${timing.sorted()[26]}")
            // Fresh questions with different wording. Same authorized books and vectors.
            val fresh = listOf("最后一趟火车还能赶上吗","下大雨没带伞找谁","给小猫打针去哪儿",
                "借来的读物能延长归还期限吗","坏掉的摩托车谁能修","皮包弄丢要去哪里挂失",
                "哪儿能看星星从天上划过","轮渡能不能运脚踏车","过生日想订个奶油糕点",
                "停车场能给汽车补电吗","星期天医生坐诊吗","演出期间能拍视频吗")
            val negatives = listOf("为什么最近睡不着","周末可以找人教我画画吗","哪里能办理护照","我的耳机怎么连接手机",
                "可以帮忙推荐小说吗","明天会不会降温","我想学习游泳","什么时候开始放暑假")
            for (hybrid in listOf(false,true)) {
                val start = TimeSource.Monotonic.markNow()
                val found = fresh.indices.count { cases[it].first in search(fresh[it],hybrid) }
                val falseHits = negatives.count { search(it,hybrid).isNotEmpty() }
                println("held071 hybrid=$hybrid top4=$found/12 false_hits=$falseHits/8 total_ms=${start.elapsedNow().inWholeMilliseconds}")
            }
            for ((i,id) in books.withIndex()) {
                val key = id + "134"
                val body = unseen[i].first
                store.upsert(VectorMemory(key,"knowledge_base",id,"chunk",key,body,
                    embedding=vectors.embedForDiagnostics(body),embeddingSignature=signature))
            }
            val unrelatedNew = listOf("我的眼镜该换了吗","如何给键盘换轴","谁懂钢琴调音","想找人教我潜水",
                "天上的云为什么是白的","太空旅行什么时候普及","你喜欢什么颜色","怎么用毛线织围巾")
            for (hybrid in listOf(false,true)) {
                val found = unseen.count { (answer,q) -> answer in search(q,hybrid) }
                val falseHits = unrelatedNew.count { search(it,hybrid).isNotEmpty() }
                println("new071 hybrid=$hybrid top4=$found/12 false_hits=$falseHits/8")
            }
            val validation = listOf(
                "后院木工坊可以修补桌椅" to "椅子坏掉能去修吗",
                "码头仓库存放救生衣" to "出海之前怎么拿到救命的背心",
                "花店能为顾客包装花束" to "能帮忙把花包起来吗",
                "图书馆三楼有自习室" to "能去哪儿安静地读书",
                "巷口裁缝铺接受西服改尺寸" to "西装太大了能改小吗",
                "百货商场一层设置母婴室" to "哪里方便给宝宝喂奶",
                "老城区禁燃烟花爆竹" to "老城让放鞭炮吗",
                "救助站收留流浪小狗" to "捡到没人养的狗送去哪",
                "剧院谢幕后演员可以签名" to "看完戏能要演员签字吗",
                "银行大堂能兑换外币" to "换外国钱去哪办",
                "印刷社提供彩色打印" to "想把彩照印在纸上怎么办",
                "露营地夜间不得生火" to "野营时天黑了能点篝火吗"
            )
            for ((i,id) in books.withIndex()) {
                val key = id + "134"
                val body = validation[i].first
                store.upsert(VectorMemory(key,"knowledge_base",id,"chunk",key,body,
                    embedding=vectors.embedForDiagnostics(body),embeddingSignature=signature))
            }
            val distract = listOf("如何给猫剪指甲","周末想去游泳","哪儿有电子元件","你今天吃了什么",
                "为什么海水那么咸","我想请教数学题","有可以种花的地方吗","冰箱结霜怎么处理")
            for (hybrid in listOf(false,true)) {
                val hits = validation.count { (answer,q) -> answer in search(q,hybrid) }
                val noiseCount = distract.count { search(it, hybrid).isNotEmpty() }
                println("blind071 hybrid=$hybrid top4=$hits/12 false_hits=$noiseCount/8")
            }
            val owner = "private-test"
            repo.replaceAssignments(owner, books.mapIndexed { i,id -> OperatorKnowledgeBaseAssignment(owner,id,sortOrder=i) })
            suspend fun privateLookup(q: String, ids: Set<String> = books.toSet()): List<String> {
                val result = builder.forOperatorRecall(owner,q,3,1200,ids,localPrivateTerms=true)
                assertTrue(result.text.length <= 1200 && "禁止混入" !in result.text)
                assertTrue(result.hits.all { it.book in ids })
                assertNotEquals("timeout",result.reason)
                return result.injectedHits.map { it.snippet }
            }
            val privateHits = validation.count { (answer,q) -> answer in privateLookup(q) }
            val privateNoise = distract.count { privateLookup(it).isNotEmpty() }
            println("private071 top3=$privateHits/12 false_hits=$privateNoise/8")
            assertTrue(validation.first().first in privateLookup(validation.first().first))
            assertTrue(validation.first().first !in privateLookup(validation.first().first, books.drop(1).toSet()))
            repo.replaceAssignments(owner,emptyList())
            assertTrue(privateLookup(validation.first().first).isEmpty())
            repo.replaceAssignments(principal, emptyList())
            assertTrue(search(unseen.first().second).isEmpty())
        } finally {
            driver.close()
            defaults.removePersistentDomainForName(suite)
        }
    }
}
