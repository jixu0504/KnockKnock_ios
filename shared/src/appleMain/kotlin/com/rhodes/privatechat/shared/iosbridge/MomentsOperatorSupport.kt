package com.rhodes.privatechat.shared.iosbridge

import com.rhodes.privatechat.shared.data.ChatRepository
import com.rhodes.privatechat.shared.domain.automation.DelayedTaskLayer
import com.rhodes.privatechat.shared.domain.automation.MomentCommentContextProviders
import com.rhodes.privatechat.shared.domain.automation.MomentCommentPromptAssembler
import com.rhodes.privatechat.shared.domain.automation.MomentReplyTask
import com.rhodes.privatechat.shared.domain.automation.PlainCommentContentNormalizer
import com.rhodes.privatechat.shared.files.FileIo
import com.rhodes.privatechat.shared.files.MediaDirectory
import com.rhodes.privatechat.shared.model.AiMessage
import com.rhodes.privatechat.shared.model.MomentReplyTask as MomentReplyPayload
import com.rhodes.privatechat.shared.model.Operator
import com.rhodes.privatechat.shared.model.ReplyTurnStatus
import com.rhodes.privatechat.shared.platformSynchronized
import com.rhodes.privatechat.shared.domain.chat.StreamingClient
import com.rhodes.privatechat.shared.domain.plf.PlfPromptRequest
import com.rhodes.privatechat.shared.domain.plf.PlfReplyEvaluation
import com.rhodes.privatechat.shared.domain.plf.PlfReplyEvaluator
import com.rhodes.privatechat.shared.domain.plf.PlfRuntime
import com.rhodes.privatechat.shared.domain.plf.PlfSurface
import com.rhodes.privatechat.shared.prompt.AutoContentStyles
import com.rhodes.privatechat.shared.prompt.PromptClock
import com.rhodes.privatechat.shared.prompt.PromptPlaceholderRegistry
import com.rhodes.privatechat.shared.prompt.PromptRender
import com.rhodes.privatechat.shared.prompt.PromptTemplates
import com.rhodes.privatechat.shared.settings.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.Instant
import kotlinx.datetime.toLocalDateTime
import platform.Foundation.NSLog
import kotlin.random.Random
import kotlin.time.Clock

/**
 * 038 动态双任务（A：手动指定角色发动态；B：用户回复角色评论后的续回）的
 * iOS 侧编排实现（从 `A7Glue` 分出，避免 A7Glue 继续膨胀）。
 *
 * 与 oracle 的对应关系：
 * - A：`MainViewModel.generateMoments`（:`MainViewModel.kt:2346-2445`）的「角色发一条动态」最小面：
 *   `moment` 模板 + `MOMENT_TRIGGER_TYPE=manual` + 真实 provider 生成 → 落库 `isUserPost=false`；
 *   失败兜底「角色人设摘要 + 用户引导语」（iOS 增强，oracle 无兜底，保证用户操作一定有结果）。
 * - B：`MainViewModel.commentOnMoment`（:2750-2807）的「用户评论/回复后为每个目标角色生成回复」：
 *   目标 = 被回复角色（父评论作者 / replyToName）+ 动态作者（非用户动态）+ 旁观者
 *   `commentBystanderMin..Max`；每条生成 `moment_comment` reply turn 并 arm 进层。
 *
 * 纪律：本文件只在 iosMain；不 import 平台框架以外的领域依赖；不改 commonMain 域层语义。
 */

// ---------------------------------------------------------------------------
// 自检日志（`--moments-selftest` / `--moments-operator-selftest`）
// ---------------------------------------------------------------------------

/**
 * 038 动态自检日志器（沿用 T50/T60 的「NSLog + Application Support 落盘」口径）。
 *
 * 控制台 grep：`xcrun simctl spawn <udid> log show --last 5m --predicate 'eventMessage CONTAINS "[MomentsSelfTest]"'`；
 * 落盘：`<App Data>/Library/Application Support/moments-038-selftest.log`。
 */
internal object MomentsSelfTestLog {
    private val lock = Any()
    private val lines = mutableListOf<String>()
    /** 只有自检运行时才累积内存行（生产路径只 NSLog，避免长期运行内存增长）。 */
    private var accumulating = false

    fun setAccumulating(value: Boolean) {
        platformSynchronized(lock) {
            accumulating = value
            if (value) lines.clear()
        }
    }

    fun log(section: String, message: String) {
        val line = "$section | $message"
        NSLog(("[RhodesLink][MomentsSelfTest] " + line).replace("%", "%%"))
        platformSynchronized(lock) { if (accumulating) lines += line }
    }

    fun snapshot(): List<String> = platformSynchronized(lock) { lines.toList() }

    /** 把最终报告写入 Application Support（返回实际路径；写失败只记日志）。 */
    fun flush(report: String, fileName: String = "moments-038-selftest.log"): String {
        val path = "${MediaDirectory.applicationSupportDirectory()}/$fileName"
        runCatching { FileIo.writeBytes(path, (report + "\n").encodeToByteArray()) }
            .onFailure { NSLog("[RhodesLink][MomentsSelfTest] report write failed: " + (it.message ?: "")) }
        return path
    }
}

// ---------------------------------------------------------------------------
// A：指定角色发动态（真实 provider 生成 → 失败兜底）
// ---------------------------------------------------------------------------

/**
 * 角色动态文案生成器（`moment` 模板复用，零新增模板）。
 *
 * 与 oracle `generateMoments` 对齐的替换变量：OPERATOR_NAME / OPERATOR_PERSONA / OPERATOR_GENDER /
 * TIME_OF_DAY / RECENT_POSTS / CURRENT_DATE / CURRENT_TIME / USER_NAME / USER_GENDER / USER_BIO /
 * MOMENT_MIN_CHARS / MOMENT_MAX_CHARS；
 * 记忆/知识库/社交上下文走 `MomentCommentContextProviders`（与评论管线同一装配，失败一律降级）。
 *
 * 「指定角色」信息注入方式：模板本身已有 `manual` 触发语义；本次任务的「用户指定 + 引导语」作为
 * 最后一条【本轮任务】user 消息追加（不改模板正文、不加占位符）。
 */
internal class OperatorMomentComposer(
    private val settings: SettingsRepository,
    private val chatRepo: ChatRepository,
    private val ai: StreamingClient,
    private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val contextProviders: MomentCommentContextProviders = MomentCommentContextProviders(),
    /** PLF（个人语言指纹）运行时：注入 + 反 AI 味评估；null = 未接线（零行为变化）。 */
    internal var plf: PlfRuntime? = null,
) {
    /**
     * 生成一条角色动态正文；返回 null = 生成失败（由调用方兜底）。
     * 最多 2 次模型请求（oracle `for (attempt in 0 until 3)` 的前两次 + 清洗拒绝重试）。
     */
    suspend fun compose(operator: Operator, guide: String): String? {
        val messages = buildMessages(operator, guide)
        val runtime = plf?.takeIf { it.isEnabled(PlfSurface.MOMENT) }
        var lastContent: String? = null
        var lastEvaluation: PlfReplyEvaluation? = null
        repeat(CONTENT_ATTEMPTS) { attempt ->
            val attemptMessages = when {
                attempt == 0 -> messages
                // 上一版违反硬规则（无依据数字/虚构关系）→ 带「删除这些细节」提示重生成一次。
                lastEvaluation?.hardFailed == true -> messages + AiMessage("user", PlfReplyEvaluator.retryHint(lastEvaluation!!))
                else -> messages + AiMessage("user", CONTENT_RETRY_HINT)
            }
            try {
                val raw = withTimeout(PROMPT_TIMEOUT_MS) {
                    ai.complete(attemptMessages, if (attempt == 0) "OperatorMoment" else "OperatorMomentContentRetry")
                }
                val content = PlainCommentContentNormalizer.normalize(raw)?.trim().orEmpty()
                if (content.isNotBlank()) {
                    if (runtime == null) return content
                    val evaluation = runtime.evaluateAndRecord(operator.id, PlfSurface.MOMENT, content)
                    lastContent = content
                    lastEvaluation = evaluation
                    if (!evaluation.hardFailed) return content
                }
            } catch (cancelled: CancellationException) {
                if (cancelled !is TimeoutCancellationException) throw cancelled
            } catch (_: Exception) {
                if (attempt == 0) delay(CONTENT_RETRY_DELAY_MS)
            }
        }
        // 重生成后仍命中硬规则 → 按句删除命中片段（不替换修辞）；删到空则回退失败。
        val content = lastContent
        val evaluation = lastEvaluation
        if (runtime != null && content != null && evaluation != null && evaluation.hardFailed) {
            val cleaned = PlfReplyEvaluator.stripHardSentences(content, evaluation)
            if (cleaned.isNotBlank()) return cleaned
        }
        return null
    }

    /** 组装 prompt（system = 模板稳定前缀 + 资料边界；user = 自然运行时资料 + 本轮任务）。 */
    internal suspend fun buildMessages(operator: Operator, guide: String): List<AiMessage> {
        val instant = Instant.fromEpochMilliseconds(clock())
        val dateTime = instant.toLocalDateTime(PromptClock.beijingTimeZone())
        val date = "${dateTime.year}年${pad2(dateTime.monthNumber)}月${pad2(dateTime.dayOfMonth)}日"
        val recentPosts = runCatching {
            chatRepo.moments.getMomentsByOperator(operator.id)
                .sortedByDescending { it.createdAt }
                .take(settings.momentRecentPostCount.coerceIn(0, 10))
                .map { "- " + MomentsBridge.splitContent(it.content).first.take(50) }
        }.getOrDefault(emptyList()).ifEmpty { listOf("无") }.joinToString("\n")
        val userHint = guide.trim().ifBlank { "日常" }
        val memoryPair = runCatching {
            contextProviders.commenterMemory(operator.id, userHint, false)
        }.getOrDefault("" to "")
        val knowledge = runCatching {
            contextProviders.knowledgeContext(operator.id, "动态 ${operator.name} $userHint $recentPosts")
        }.getOrDefault("无")
        val social = runCatching {
            contextProviders.recentSocialContext(setOf(operator.id), userHint)
        }.getOrDefault("")
        val personalStyle = runCatching { contextProviders.personalMemoryReferenceStyle() }.getOrDefault("")
        val sourceAwareRules = runCatching { contextProviders.sourceAwareRules() }.getOrDefault("")
        val userName = settings.userName.ifBlank { "绳匠" }

        // 0.6.1 生活流：按 30/50/20 概率选长度档位（确定性 seed=角色+日期+小时）
        val lengthSeed = "${operator.id}|$date|${dateTime.hour}:${dateTime.minute}|${AutoContentStyles.momentStyleKey(settings)}"
        val lengthBucket = forcedLengthBucket ?: AutoContentStyles.lengthBucket(lengthSeed)
        val motive = AutoContentStyles.inferMotive(
            triggerKind = MOMENT_TRIGGER_TYPE_MANUAL,
            hasImage = false,
            guide = userHint,
            hour = dateTime.hour,
        )

        val replacements = mapOf(
            "OPERATOR_NAME" to operator.name,
            "OPERATOR_PERSONA" to operator.privatePrompt.ifBlank { operator.description },
            "OPERATOR_GENDER" to operator.gender.ifBlank { "未设置" },
            "TIME_OF_DAY" to PromptRender.getTimeOfDay(dateTime.hour),
            "LONG_TERM_IMPRESSION" to "无",
            "RECENT_MEMORIES" to memoryPair.first.ifBlank { "无" },
            "MEMORY_V2_CONTEXT" to memoryPair.first.ifBlank { "无" },
            "__KNOWLEDGE_BASE_CONTEXT" to knowledge,
            "RECENT_SOCIAL_CONTEXT" to social,
            "PERSONAL_MEMORY_REFERENCE_STYLE" to personalStyle,
            "SOURCE_AWARE_MEMORIES" to memoryPair.second.ifBlank { "无" },
            "SOURCE_AWARE_RULES" to sourceAwareRules,
            "MOMENT_TRIGGER_TYPE" to MOMENT_TRIGGER_TYPE_MANUAL,
            "WORLD_TODAY_STATE" to "无",
            "KNOWN_FROM_CONTEXT" to memoryPair.second.ifBlank { "无" },
            "RECENT_POSTS" to recentPosts,
            "CURRENT_DATE" to date,
            "CURRENT_TIME" to PromptClock.beijingPromptTime(timestamp = instant),
            "USER_NAME" to userName,
            "USER_GENDER" to settings.userGender,
            "USER_BIO" to settings.userSignature,
            "USER_CONTEXT_RELEVANT" to "true",
            "USER_RELATION" to operator.userRelation.ifBlank { "未知" },
            "MOMENT_MIN_CHARS" to lengthBucket.min.toString(),
            "MOMENT_MAX_CHARS" to lengthBucket.max.toString(),
        )
        // 复用既有 moment 模板（含用户自定义模板，oracle getPromptTemplate("moment") 同口径）。
        val template = runCatching {
            settings.resolvePromptTemplate("moment", "", PromptTemplates.get("moment"), PromptTemplates.VERSION)
        }.getOrDefault(PromptTemplates.get("moment"))
        val layers = PromptRender.buildCachePromptLayers(
            template = template,
            replacements = replacements,
            dynamicKeys = PromptPlaceholderRegistry.runtimeKeys("moment"),
        )
        val naturalRuntimeContext = PromptRender.buildNaturalRuntimeContext("moment", replacements)
        // PLF（运行时追加，不进模板）：仅当开关开且检索到非空块时拼到 system 尾部。
        val plfSuffix = plf?.takeIf { it.isEnabled(PlfSurface.MOMENT) }?.systemSuffix(
            PlfPromptRequest(
                operatorId = operator.id,
                motive = motive,
                text = "$userHint $guide".trim(),
                persona = operator.privatePrompt.ifBlank { operator.description },
                surface = PlfSurface.MOMENT,
                factsPresent = memoryPair.first.isNotBlank() || recentPosts != "无",
            ),
        ).orEmpty()
        val messages = mutableListOf<AiMessage>()
        messages += AiMessage("system", layers.system + MomentCommentPromptAssembler.DATA_BOUNDARY)
        if (naturalRuntimeContext.isNotBlank()) messages += AiMessage("user", naturalRuntimeContext)
        if (layers.runtimeContext.isNotBlank()) messages += AiMessage("user", layers.runtimeContext)
        messages += AiMessage("user", buildTaskInstruction(operator.name, userName, userHint, lengthBucket, operator.privatePrompt.ifBlank { operator.description }, motive, plfSuffix))
        return messages
    }

    private fun buildTaskInstruction(
        operatorName: String,
        userName: String,
        guide: String,
        bucket: AutoContentStyles.LengthBucket,
        persona: String,
        motive: String,
        plfSuffix: String = "",
    ): String = buildString {
        append("【本轮任务】\n")
        append("用户${userName}指定由你（${operatorName}）发布一条新动态。\n")
        append("请严格按模板要求，以${operatorName}第一人称写一条公开发布的动态，不是评论、不是私聊回复、不是任务报告。\n")
        append("用户给出的方向（只作为选材参考，不要照抄，不要写成对用户说话）：$guide\n")
        append(AutoContentStyles.momentBlock(AutoContentStyles.momentStyleKey(settings)))
        append("\n")
        append(AutoContentStyles.personaVoice(operatorName, persona))
        append("\n")
        append(AutoContentStyles.MOMENT_RULES)
        append("\n")
        // PLF（运行时追加，不进模板）：仅当检索到非空块时追加在 MOMENT_RULES 之后；关闭时逐字节不变。
        if (plfSuffix.isNotBlank()) {
            append("\n")
            append(plfSuffix)
            append("\n")
        }
        append("\n【本次表达动机（本机推断）】$motive\n")
        append(AutoContentStyles.lengthInstruction(bucket))
        append("\n只输出动态正文，不要加引号、前缀、解释或 Markdown 标记。")
    }

    private fun pad2(value: Int): String = value.toString().padStart(2, '0')

    companion object {
        /** 取样/验收：强制长度档位（null=按概率）。只应在取样/自检里临时设置。 */
        internal var forcedLengthBucket: AutoContentStyles.LengthBucket? = null
        private const val CONTENT_ATTEMPTS = 2
        private const val PROMPT_TIMEOUT_MS = 45_000L
        private const val CONTENT_RETRY_DELAY_MS = 500L
        private const val MOMENT_TRIGGER_TYPE_MANUAL = "manual"
        private const val CONTENT_RETRY_HINT =
            "【重试要求】上一版输出无法作为动态正文保存。请只输出符合字数要求的动态纯文本，" +
                "不要 JSON、Markdown、解释、前缀或占位符。"
    }
}

/**
 * 生成失败兜底文案（iOS 增强，oracle 无此分支）：保证「指定角色发动态」一定有内容。
 * - 用户给了引导语 → 直接用引导语（用户已经表达清楚想发什么）；
 * - 否则 → 角色人设摘要（`groupPrompt` → `description`）截断成一条短动态。
 */
internal object OperatorMomentFallback {
    fun content(operator: Operator, guide: String): String {
        val hint = guide.trim()
        if (hint.isNotEmpty()) return hint
        val persona = operator.groupPrompt.ifBlank { operator.description }
            .replace("\n", " ")
            .trim()
        if (persona.isEmpty()) return DEFAULT_CONTENT
        return persona.take(PERSONA_DIGEST_MAX).trim().trimEnd('。', '，', '、').ifBlank { DEFAULT_CONTENT } + "。"
    }

    private const val PERSONA_DIGEST_MAX = 60
    private const val DEFAULT_CONTENT = "今天的训练结束了，记录一下。"
}

// ---------------------------------------------------------------------------
// B：用户评论 / 回复后的角色续回调度
// ---------------------------------------------------------------------------

/** 一次「用户评论 → 角色回复」调度的摘要（日志/自检用）。 */
internal class MomentCommentScheduleSummary(
    val momentId: Long,
    val commentId: Long,
    /** 本轮目标角色 id（顺序去重后）。 */
    val targetIds: List<String>,
    /** 实际入队（arm 成功）的唯一键。 */
    val armedKeys: List<String>,
)

/**
 * 用户评论/回复后的角色续回调度（oracle `MainViewModel.commentOnMoment` :2766-2787 的域层等价）。
 *
 * 目标选择（与 oracle 一致并做一处增强）：
 * 1. **被回复角色**：优先父评论作者（`parentCommentId` → `moment_comments.operatorId`，比 oracle 的
 *    `replyToName` 名字匹配更可靠）；再按 `replyToName` 名字兜底；
 * 2. **动态作者**：动态不是用户发布时，作者必回（oracle `:2771`）；
 * 3. **旁观者**：`settings.commentBystanderMin..Max` 人（默认 1..3），按 `dyn_<id>` 允许过滤。
 *
 * turn 唯一 id = SHA-256(`momentId:operatorId:parentCommentId:sourceCommentId`)（域层
 * `MomentReplyContract.buildTurnId`）：`sourceCommentId` = **本次新评论 id**，因此用户每次新评论/回复都会
 * 得到一个新 turn，不会被「同一 moment 只允许一轮」的历史去重挡住。
 */
internal class MomentCommentReplyScheduler(
    private val settings: SettingsRepository,
    private val chatRepo: ChatRepository,
    private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    suspend fun schedule(
        targetLayer: DelayedTaskLayer,
        targetTask: MomentReplyTask,
        momentId: Long,
        commentId: Long,
        delayOverrideMs: Long? = null,
        random: Random = Random.Default,
    ): MomentCommentScheduleSummary {
        val comment = chatRepo.getCommentById(commentId)
            ?: return MomentCommentScheduleSummary(momentId, commentId, emptyList(), emptyList())
        if (comment.operatorId != USER_OPERATOR_ID) {
            // 只对「用户自己」的评论调度（AI 评论不再触发 AI 评论，避免评论区自嗨）。
            MomentsSelfTestLog.log("comment.schedule.skip", "moment=$momentId comment=$commentId 非用户评论 op=${comment.operatorId}")
            return MomentCommentScheduleSummary(momentId, commentId, emptyList(), emptyList())
        }
        val moment = chatRepo.getMoment(momentId)
            ?: return MomentCommentScheduleSummary(momentId, commentId, emptyList(), emptyList())
        val userName = settings.userName.ifBlank { "绳匠" }
        val operators = chatRepo.getAllOperatorsSync()
            .filter { it.id != USER_OPERATOR_ID && !it.id.startsWith("group") }
        val targets = mutableListOf<Operator>()
        // 1) 被回复角色：父评论作者（优先）→ replyToName 名字兜底。
        if (comment.parentCommentId > 0) {
            val parent = chatRepo.getCommentById(comment.parentCommentId)
            if (parent != null && parent.operatorId != USER_OPERATOR_ID) {
                operators.firstOrNull { it.id == parent.operatorId }?.let { targets += it }
            }
        }
        val replyToName = comment.replyToName.trim()
        if (replyToName.isNotEmpty() && replyToName != userName.trim()) {
            operators.firstOrNull { it.name == replyToName }?.let { targets += it }
        }
        // 2) 动态作者（非用户动态必回，oracle :2771）。
        if (!moment.isUserPost) {
            operators.firstOrNull { it.id == moment.operatorId }?.let { targets += it }
        }
        // 3) 旁观者（oracle :2772-2774；人数取 settings.comment_bystander_min/max）。
        val bystanderCount = pickBystanderCount()
        if (bystanderCount > 0) {
            val existing = targets.map { it.id }.toSet()
            val pool = operators.filter {
                it.id !in existing && it.name != userName && settings.getOperatorDynPermission(it.id)
            }
            targets += pool.shuffled(random).take(bystanderCount)
        }
        val distinctTargets = targets.distinctBy { it.id }
        if (distinctTargets.isEmpty()) {
            MomentsSelfTestLog.log("comment.schedule.empty", "moment=$momentId comment=$commentId 无目标角色")
            return MomentCommentScheduleSummary(momentId, commentId, emptyList(), emptyList())
        }

        val cleanUserContent = MomentsBridge.splitContent(comment.content).first.ifBlank { comment.content.trim() }
        val cleanMomentContent = MomentsBridge.splitContent(moment.content).first.ifBlank { moment.content.trim() }
        // oracle :2782：parent = 根评论（>0）否则 = 本次新评论 id（回复挂在用户评论下）。
        val parentForTurn = comment.parentCommentId.takeIf { it > 0 } ?: commentId
        val now = clock()
        val armedKeys = mutableListOf<String>()
        for (op in distinctTargets) {
            val payload = MomentReplyPayload(
                momentId = momentId,
                operatorId = op.id,
                speakerName = op.name,
                userContent = cleanUserContent,
                parentCommentId = parentForTurn,
                userName = userName,
                // oracle 同路径 customPrompt=null：域层模板自带「回复用户最新评论」指令，
                // 额外注入会把「回复用户」写成交互任务说明（见 MomentReplyTask COMMENT_INSTRUCTION）。
                customPrompt = null,
                mustInsert = false,
                sourceCommentId = commentId,
            )
            // oracle :2783：帖主立即回，其余按域层 10–30s 拟人延迟。
            var turn = targetTask.buildTurn(payload, now, immediate = op.id == moment.operatorId)
            if (delayOverrideMs != null) turn = turn.copy(nextAttemptAt = now + delayOverrideMs)
            val created = chatRepo.replyTurns.createIfAbsent(turn) ?: continue
            if (created.status != ReplyTurnStatus.PENDING && created.status != ReplyTurnStatus.RUNNING) continue
            targetTask.arm(targetLayer, created)?.let { armedKeys += it }
        }
        MomentsSelfTestLog.log(
            "comment.schedule",
            "moment=$momentId comment=$commentId momentAuthor=${moment.operatorId} " +
                "targets=${distinctTargets.map { it.id }} armed=${armedKeys.size} " +
                "momentChars=${cleanMomentContent.take(20)} userChars=${cleanUserContent.length}",
        )
        return MomentCommentScheduleSummary(momentId, commentId, distinctTargets.map { it.id }, armedKeys)
    }

    /** oracle `pickBystanderReplyCount` :2809-2814。 */
    private fun pickBystanderCount(): Int {
        val min = settings.commentBystanderMin.coerceAtMost(settings.commentBystanderMax)
        val max = settings.commentBystanderMax.coerceAtLeast(min)
        if (max <= 0) return 0
        return Random.nextInt(min, max + 1)
    }

    companion object {
        private const val USER_OPERATOR_ID = "user"
    }
}

/** 评论上下文（自检可传入空实现；生产由 A7Glue 装配记忆/知识库/资料）。 */
internal val EMPTY_MOMENT_COMMENT_CONTEXTS: MomentCommentContextProviders = MomentCommentContextProviders()

/** 动态 JSON payload 解码（自检断言 payload 内容用；与 A7Glue 使用同一 codec）。 */
internal fun decodeMomentReplyPayload(token: String): MomentReplyPayload? =
    runCatching { com.rhodes.privatechat.shared.domain.automation.JsonMomentReplyPayloadCodec().decode(token) }.getOrNull()
