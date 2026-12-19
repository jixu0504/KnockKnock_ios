import com.rhodes.privatechat.shared.knowledge.PrivateGlossary
import java.io.File

// JVM smoke test. Compile with PrivateGlossary.kt and KnowledgeBaseRecallPolicy.kt.
// Input is the shipped resource. Do not log queries or response text.
fun main(args: Array<String>) {
    val glossary = PrivateGlossary.parse(File(args.single()).readText())
    val entries = glossary.entries
    val names = entries.map { it.name to it.id }
    val aliases = entries.flatMap { entry -> entry.aliases.map { it to entry.id } }
    check(names.size == 95 && aliases.size == 317)
    var passed = true
    fun measure(label: String, rows: List<Pair<String,String>>, history: Boolean = false, prefix: String = "") {
        val hits = rows.count { (term, id) ->
            val previous = if (history) "前面在聊旅行，后来又说到了蝴蝶吻和背后拥抱。" else ""
            glossary.recall(prefix + term + "是什么意思？", previous).firstOrNull()?.id == id
        }
        println("$label $hits/${rows.size}")
        if (hits * 100 < 95 * rows.size) passed = false
    }
    measure("names", names)
    measure("aliases", aliases)
    measure("names-with-history", names, true)
    measure("aliases-with-history", aliases, true)
    measure("contextual-aliases", aliases, true, "在亲密关系中，")
    val unrelated = listOf(
        "今天吃什么？", "晚安", "今天工作好累", "明天几点见面", "怎么给猫洗澡", "早上好",
        "我想吃火车便当", "这个游戏好玩吗", "我想学吹箫，应该选哪种乐器？", "今天去看蝴蝶",
        "这个开关怎么用", "你觉得这部电影怎么样", "下雨了记得带伞", "这道菜好吃吗", "周末一起去爬山吧",
        "我在整理书架", "今天的天气很好", "帮我挑一个生日礼物", "明天有空吗", "我想学做蛋糕",
        "我买了一个眼罩", "今晚要玩 Switch 吗", "CAT是什么意思？", "我们队拿了第69名",
        "老师表扬了我", "这场次还有票吗", "仪式感很重要", "我想学瑜伽莲花式", "握手和拉手套的区别是什么",
        "这个舞台的灯光真好", "刚才的话题不要再讨论了", "我想换一台电脑", "想带猫咪去看医生",
        "我在看编程语言的 switch", "看一下游戏机的价格", "今天练习游泳蝴蝶式", "我想吃火车便当套餐",
        "这只猫的眼神好可爱", "下班一起看电影吧", "这一集讲到哪里了"
    )
    val falsePositives = unrelated.count { glossary.reference(it, "什么是舌吻？").isNotEmpty() }
    println("unrelated $falsePositives/${unrelated.size}")
    check(passed && falsePositives * 100 <= 2 * unrelated.size)
    check(glossary.recall("这个词是什么意思？", "蝴蝶吻").single().id == "K12")
    check(glossary.recall("反女牛仔式和女上位有什么区别？").map { it.id } == listOf("P07","P25"))
}
