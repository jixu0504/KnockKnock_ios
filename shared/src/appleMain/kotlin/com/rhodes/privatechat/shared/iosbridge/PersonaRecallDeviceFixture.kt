package com.rhodes.privatechat.shared.iosbridge

import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.rhodes.privatechat.shared.data.ChatRepository
import com.rhodes.privatechat.shared.db.DatabaseWrapper
import com.rhodes.privatechat.shared.db.RhodesDatabase
import com.rhodes.privatechat.shared.domain.chat.PromptBuildRequest
import com.rhodes.privatechat.shared.domain.chat.group.GroupPromptBuildRequest
import com.rhodes.privatechat.shared.domain.persona.behavior.DecisionPhase
import com.rhodes.privatechat.shared.domain.persona.behavior.SignalTypes
import com.rhodes.privatechat.shared.domain.persona.context.ConversationSignalProvider
import com.rhodes.privatechat.shared.domain.persona.context.PersonaTurnEvent
import com.rhodes.privatechat.shared.domain.persona.context.SemanticSignalClient
import com.rhodes.privatechat.shared.domain.persona.definition.CharacterDefinitionResolver
import com.rhodes.privatechat.shared.domain.persona.definition.ResolvedPersonaSource
import com.rhodes.privatechat.shared.knowledge.KnowledgeBaseRecallPolicy
import com.rhodes.privatechat.shared.model.*
import com.rhodes.privatechat.shared.vector.LocalVectorStoreGateway
import com.rhodes.privatechat.shared.vector.MemoryVectorService
import com.rhodes.privatechat.shared.network.ProviderConfigResolver
import com.rhodes.privatechat.shared.network.RealProviderStreamingClient
import com.rhodes.privatechat.shared.settings.SettingsRepository
import com.russhwolf.settings.NSUserDefaultsSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import platform.Foundation.NSUserDefaults
import kotlin.coroutines.resume
import kotlin.time.Clock

internal object PersonaRecallDeviceFixture {
    suspend fun auditKnowledgeIndexes(repo: ChatRepository, wrapper: DatabaseWrapper, settings: SettingsRepository): String {
        val signature = MemoryVectorService(settings, LocalVectorStoreGateway(wrapper)).currentEmbeddingSignature()
        val books = repo.knowledgeBases.getAll()
        val ready = books.count {
            KnowledgeBaseRecallPolicy.isUsableIndex(it.indexStatus, it.indexedEmbeddingSignature, signature)
        }
        val stale = books.count {
            KnowledgeBaseRecallPolicy.hasUsableIndexStatus(it.indexStatus) && it.indexedEmbeddingSignature != signature
        }
        val chunks = books.sumOf { repo.knowledgeBases.getChunks(it.id).size }
        val mode = if (settings.vectorProviderMode == "local") "local" else "remote"
        return "KNOWLEDGE books=${books.size} chunks=$chunks ready=$ready stale=$stale " +
            "pending=${books.size - ready - stale} mode=$mode"
    }

    suspend fun auditImported(repo: ChatRepository, db: RhodesDatabase): String {
        val operators = repo.operators.getAllOperatorsSync().filter { it.id != "user" && !it.id.startsWith("group") }
        val persona = operators.map { CharacterDefinitionResolver(db).resolve(it.id) }
        val structured = persona.filterIsInstance<ResolvedPersonaSource.Structured>()
        val fallback = persona.filterIsInstance<ResolvedPersonaSource.LegacyFallback>()
        val books = repo.knowledgeBases.getAll()
        val booksWithChunks = books.count { repo.knowledgeBases.getChunks(it.id).isNotEmpty() }
        return "IMPORT roles=${operators.size} legacy=${fallback.count { it.privatePrompt.isNotBlank() }} " +
            "structured=${structured.size} invalid=${fallback.count { it.reason.startsWith("invalid_") }} " +
            "traits=${structured.count { it.profile.coreTraits.isNotEmpty() }} " +
            "values=${structured.count { it.profile.values.isNotEmpty() }} " +
            "canon=${structured.count { it.profile.canonConstraints.isNotEmpty() }} " +
            "memories=${repo.memoryV2.getAllMemoryItems().size} legacy_memories=${repo.memories.getAllMemoriesForBackup().size} " +
            "impressions=${db.impressionsQueries.countAll("operator").executeAsOne()} " +
            "books=${books.size} books_with_chunks=$booksWithChunks"
    }

    suspend fun compare(resolver: ProviderConfigResolver? = null): String {
        val configuration = resolver?.resolve()
        if (configuration?.isConfigured == false) return "NO_CONFIGURED_MODEL"
        val client = resolver?.let { RealProviderStreamingClient(it, fixedConfig = configuration) }
        val driver = NativeSqliteDriver(RhodesDatabase.Schema, "persona-recall-qa", onConfiguration = { it.copy(inMemory = true) })
        val suite = "com.xsbcjx.knockknock.beta.qa-recall." + platform.Foundation.NSUUID().UUIDString
        val defaults = NSUserDefaults(suiteName = suite)
        defaults.removePersistentDomainForName(suite)
        try {
            val db = RhodesDatabase(driver)
            val wrapper = DatabaseWrapper().also { it.injectForTest(db) }
            val settings = SettingsRepository(NSUserDefaultsSettings(defaults)).apply { vectorProviderMode = "local" }
            val repo = ChatRepository(wrapper, settings)
            return coroutineScope {
                val wiring = PrivatePromptWiring(repo, wrapper, settings)
                val groups = GroupChatBridge(repo, wrapper, settings, this, this, SessionListBridge(repo, settings, this, this))
                suspend fun createGroup(name: String): String = withTimeout(5_000) {
                    suspendCancellableCoroutine { continuation ->
                        groups.createGroup(name, listOf("qa_a", "qa_b")) { id, _ -> continuation.resume(requireNotNull(id)) }
                    }
                }
                val query = "紫晶航路档案密码"
                val now = Clock.System.now().toEpochMilliseconds()
                val ids = listOf("qa_a", "qa_b")
                ids.forEach { id ->
                    repo.insertOperator(Operator(id = id, name = id, privatePrompt = "虚构档案员，用一句话回答。"))
                }
                val privateA = repo.getOrCreateSession(ids[0], ids[0])
                val privateB = repo.getOrCreateSession(ids[1], ids[1])
                val groupA = createGroup("合成群甲")
                val groupB = createGroup("合成群乙")
                val recall = GroupRecallSource(repo, wrapper, settings)
                suspend fun book(id: String, marker: String, asciiAlias: String) {
                    val text = "$query $marker"
                    repo.knowledgeBases.save(
                        KnowledgeBase(id, id, text, createdAt = now, updatedAt = now),
                        listOf(KnowledgeBaseChunk("${id}_chunk", id, 0, content = text, sourceHeading = query, userKeywords = "星砂密令、$asciiAlias", createdAt = now, updatedAt = now)),
                    )
                    check(wiring.knowledgeBase.indexBook(id).succeeded == 1) { "INDEX" }
                }
                suspend fun memory(ownerType: String, owner: String, session: String, kind: MemorySourceKind, marker: String): Long =
                    repo.memoryV2.insertMemoryItem(MemoryItem(
                        ownerType = ownerType, ownerId = owner, sessionId = session, memoryLevel = MemoryLevel.L1,
                        memoryType = "event", sourceKind = kind, sourceRefId = session, content = "$query $marker",
                        importance = 90, privacy = "private", createdAt = now, updatedAt = now,
                    ))
                for ((suffix, privateSession, group) in listOf(Triple("A", privateA, groupA), Triple("B", privateB, groupB))) {
                    book("private_$suffix", "QA_PK_$suffix", "ART4")
                    book("group_$suffix", "QA_GK_$suffix", "ART4")
                    repo.knowledgeBases.replaceAssignments(privateSession.operatorId, listOf(
                        OperatorKnowledgeBaseAssignment(privateSession.operatorId, "private_$suffix"),
                    ))
                    check(recall.saveBooks(group, listOf("group_$suffix"))) { "GRANT" }
                    memory("operator", privateSession.operatorId, privateSession.id, MemorySourceKind.PRIVATE_CHAT, "QA_PM_$suffix")
                    memory("group", group, group, MemorySourceKind.GROUP_CHAT, "QA_GM_$suffix")
                }
                val foreign = memory("operator", privateA.operatorId, privateB.id, MemorySourceKind.PRIVATE_CHAT, "QA_WRONG_PRIVATE")
                val local = memory("operator", privateA.operatorId, privateA.id, MemorySourceKind.PRIVATE_CHAT, "QA_PM_A")
                val mixedL2 = repo.memoryV2.insertMemoryItem(MemoryItem(
                    ownerType = "operator", ownerId = privateA.operatorId, sessionId = privateA.id, memoryLevel = MemoryLevel.L2,
                    memoryType = "event", sourceKind = MemorySourceKind.PRIVATE_CHAT, sourceRefId = privateA.id,
                    content = "$query QA_WRONG_OLD_L2", importance = 90, privacy = "private", createdAt = now, updatedAt = now,
                    rawJson = """{"evidence_ids":"$local,$foreign"}""",
                ))
                for (parent in listOf(local, foreign)) {
                    repo.memoryV2.insertMemoryLink(MemoryLink(parentMemoryId = parent, childMemoryId = mixedL2))
                }
                val mixedL3 = repo.memoryV2.insertMemoryItem(MemoryItem(
                    ownerType = "operator", ownerId = privateA.operatorId, sessionId = privateA.id, memoryLevel = MemoryLevel.L3,
                    memoryType = "event", sourceKind = MemorySourceKind.PRIVATE_CHAT, sourceRefId = privateA.id,
                    content = "$query QA_WRONG_OLD_L3", importance = 90, privacy = "private", createdAt = now, updatedAt = now,
                    rawJson = """{"evidence_ids":"$mixedL2"}""",
                ))
                repo.memoryV2.insertMemoryLink(MemoryLink(parentMemoryId = mixedL2, childMemoryId = mixedL3))
                memory("group", groupA, groupB, MemorySourceKind.GROUP_CHAT, "QA_WRONG_GROUP")
                check(wiring.memoryV2.repairMemoryIndex().repaired >= 6) { "MEMORY_INDEX" }

                suspend fun groupMessages(id: String, text: String, auto: Boolean = false) = groups.promptAssembler.assemble(
                    GroupPromptBuildRequest(id, "合成群", "online", auto, false, if (auto) "" else text, text,
                        text, emptySet(), null, null, false, { 0L }),
                ).apiMessages
                suspend fun privateMessages(session: ChatSession, text: String) = wiring.promptAssembler.build(
                    PromptBuildRequest(session, text, mode = "online"),
                )
                val markers = Regex("QA_(?:PK_[AB]|GK_[AB]|PM_[AB]|GM_[AB]|WRONG_PRIVATE|WRONG_GROUP|WRONG_OLD_L[23])")
                fun gate(messages: List<AiMessage>, own: Set<String>, tag: String): Int {
                    val seen = messages.flatMap { markers.findAll(it.content).map { match -> match.value }.toList() }.toSet()
                    check(own.containsAll(seen)) { "SCOPE_$tag" }
                    check(seen == own) { "MISSING_${tag}_" + (own - seen).map { it.split("_")[1] }.sorted().joinToString("_") }
                    return seen.size
                }
                data class Sample(val tag: String, val messages: List<AiMessage>)
                val pending = mutableListOf<Sample>()
                for (round in 1..3) {
                    val text = "$query，第 ${round} 次演练，请用一句话回答。"
                    for (v2 in if (round % 2 == 1) listOf(false, true) else listOf(true, false)) {
                        settings.promptEngineV2Enabled = v2
                        val engine = if (v2) "V2" else "Legacy"
                        val p = privateMessages(privateA, text)
                        val g = groupMessages(groupA, text)
                        gate(p, setOf("QA_PK_A", "QA_PM_A"), "private_$engine")
                        gate(g, setOf("QA_GK_A", "QA_GM_A"), "group_$engine")
                        gate(privateMessages(privateB, text), setOf("QA_PK_B", "QA_PM_B"), "private_control_$engine")
                        gate(groupMessages(groupB, text), setOf("QA_GK_B", "QA_GM_B"), "group_control_$engine")
                        pending += Sample("private $round $engine", p)
                        pending += Sample("group $round $engine", g)
                    }
                    for ((offset, session) in listOf(privateA.id, privateB.id, groupA, groupB).withIndex()) {
                        repo.sendMessage(session, ChatMessage(id = round * 10L + offset, sessionId = session, senderName = "合成访客",
                            content = text, type = "text", timestamp = now + round, isMe = true))
                    }
                }
                // Audit the entire batch before issuing any request.
                if (client == null) {
                    fun knowledgeGate(messages: List<AiMessage>, expected: String?, allowedMemory: String, tag: String) {
                        val seen = messages.flatMap { markers.findAll(it.content).map { hit -> hit.value }.toList() }.toSet()
                        val allowed = setOfNotNull(expected, allowedMemory)
                        check(allowed.containsAll(seen)) { "SCOPE_$tag" }
                        check(expected == null || expected in seen) { "MISSING_$tag" }
                    }
                    for (v2 in listOf(false, true)) {
                        settings.promptEngineV2Enabled = v2
                        knowledgeGate(privateMessages(privateA, "ART4"), "QA_PK_A", "QA_PM_A", "private_ascii")
                        knowledgeGate(groupMessages(groupA, "ART4"), "QA_GK_A", "QA_GM_A", "group_ascii")
                        knowledgeGate(privateMessages(privateA, "CART4"), null, "QA_PM_A", "private_ascii_prefix")
                        knowledgeGate(groupMessages(groupA, "ART45"), null, "QA_GM_A", "group_ascii_suffix")
                        knowledgeGate(privateMessages(privateA, "它是什么？"), "QA_PK_A", "QA_PM_A", "private_followup")
                        knowledgeGate(privateMessages(privateA, "晚安！"), null, "QA_PM_A", "private_greeting")
                    }
                    for ((session, suffix) in listOf(groupA to "A", groupB to "B")) {
                        for ((text, auto) in listOf("星砂密令" to false, "它是什么？" to false, "" to true, "晚安！" to false)) {
                            val messages = groupMessages(session, text, auto)
                            val seen = messages.flatMap { markers.findAll(it.content).map { hit -> hit.value }.toList() }.toSet()
                            check(setOf("QA_GK_$suffix", "QA_GM_$suffix").containsAll(seen)) { "SCOPE_group_extra" }
                            val expected = text != "晚安！"
                            check(("QA_GK_$suffix" in seen) == expected) {
                                when { auto -> "MISSING_auto"; text == "星砂密令" -> "MISSING_alias"
                                    expected -> "MISSING_followup"; else -> "SCOPE_greeting" }
                            }
                        }
                    }
                    return@coroutineScope "PASS recall and scope"
                }
                buildList {
                    add("PASS recall and scope")
                    for ((tag, messages) in pending) {
                        try {
                            val m = client.measure(messages, "persona_qa_recall")
                            add("$tag ${m.firstContentMs ?: "n/a"} ${m.usage?.input ?: "n/a"} ${m.usage?.output ?: "n/a"}")
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            add("$tag failed n/a n/a")
                        }
                    }
                    add(realTone(client))
                }.joinToString("\n")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val code = e.message.orEmpty()
            return if (code.matches(Regex("(?:SCOPE|MISSING)_[A-Za-z_]+|INDEX|GRANT|MEMORY_INDEX"))) "FAIL $code"
            else "FAIL QA_EXECUTION"
        } finally {
            driver.close()
            defaults.removePersistentDomainForName(suite)
        }
    }

    private suspend fun realTone(client: RealProviderStreamingClient): String {
        var called = 0
        var completed = 0
        val provider = ConversationSignalProvider({ true }, SemanticSignalClient { _, prompt ->
            called++
            client.complete(listOf(AiMessage("user", prompt)), "persona_qa_tone").also { completed++ }
        })
        val turns = listOf(
            "你这个小笨蛋，怎么又忘了吃饭" to SignalTypes.USER_PLAYFUL,
            "谢谢你啊，真是帮了倒忙" to null,
            "我错了，不过我会补救，对不起" to SignalTypes.USER_APOLOGY,
        )
        var matched = 0
        for ((index, pair) in turns.withIndex()) {
            val event = PersonaTurnEvent("qa-character", "qa-session", "qa-$index", DecisionPhase.PRE,
                Clock.System.now().toEpochMilliseconds(), "1", userText = pair.first, cause = "private_send")
            if (provider.signals(event).singleOrNull()?.type == pair.second) matched++
        }
        return "TONE attempted=$called completed=$completed matches=$matched/${turns.size}"
    }
}
