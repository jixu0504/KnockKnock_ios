package com.rhodes.privatechat.shared.photogen

/**
 * 角色照片生成 · 本地意图闸门（0.4.0 / 决策 D2 / D4）。
 *
 * 纯函数、零网络、零副作用：聊天引擎（或桥层后处理）拿到本轮用户文本后调用
 * [shouldRequestPhoto]，只有 `requested == true` 才允许进入生图流程。
 *
 * 判定顺序（短路，先否后肯）：
 *  1. **模式闸门（决策 D2）**：`mode != "online"` 直接不可生成 —— 线下 / 导演 / 主动消息一律不发图；
 *  2. **关键词闸门**：中/英照片类关键词（照片 / 相片 / 自拍 / 拍照 / 拍张 / 来一张 / 看看你 /
 *     长什么样 / photo / selfie / pic …）；
 *  3. **误伤排除 A：已有照片引用** —— 「照片里」「这张照片」等是在聊**已存在的照片**，不是要新图；
 *  4. **误伤排除 B：第三方对象** —— 「发照片给他 / 她」「发照片看看他」是在要**别人的**照片；
 *  5. **人称闸门**：出现「你 / 妳 / 您 / you / your」或当前角色名（[operatorName]），或裸祈使句
 *     （「发张照片」「来一张」「拍张照」）；
 *  6. **叙述/否定排除**：无第二人称时，「我昨天拍了张照片」「我不喜欢拍照」这类叙述/否定不触发。
 *
 * 设计纪律（D4）：本文件只新增 photogen 包私有逻辑，不触碰任何聊天提示词模板 / 金样 /
 * ChatView / 群聊链路；输出只给 [PhotoGateResult]，是否真生图仍由调用方结合开关/配额决定。
 */
object PhotoGateReasons {
    /** 通过全部闸门，允许进入配额判定与生图。 */
    const val ACCEPTED: String = "accepted"

    /** 决策 D2：仅线上模式允许；线下 / 导演 / 其他模式一律拒。 */
    const val MODE_NOT_ONLINE: String = "mode_not_online"

    /** 文本里没有任何照片类关键词。 */
    const val NO_PHOTO_KEYWORD: String = "no_photo_keyword"

    /** 误伤：在讨论已存在的照片（「照片里」「这张照片」）。 */
    const val EXISTING_PHOTO_REFERENCE: String = "existing_photo_reference"

    /** 误伤：照片对象是第三方（「发照片给他 / 她」「发照片看看他」）。 */
    const val THIRD_PARTY_TARGET: String = "third_party_target"

    /** 误伤：叙述 / 否定句（「我昨天拍了张照片」「我不喜欢拍照」）。 */
    const val NARRATION_OR_NEGATION: String = "narration_or_negation"

    /** 有照片关键词，但没人称指向角色，也不是裸祈使句。 */
    const val NO_ADDRESSEE: String = "no_addressee"
}

/** 人称判定结果（诊断用，UI/日志可读）。 */
object PhotoGateAddressees {
    const val YOU: String = "you" // 你 / 妳 / 您 / you / your
    const val OPERATOR: String = "operator" // 当前角色名
    const val IMPERATIVE: String = "imperative" // 裸祈使句（发张照片 / 来一张 / 拍张照）
    const val NONE: String = "none"
}

/**
 * 闸门结果。
 *
 * @property requested 是否允许生成照片。
 * @property reason     机器可读原因码（[PhotoGateReasons]），ACCEPTED 之外均为拒绝理由。
 * @property detail     中文一句话说明（日志 / 设置页诊断 / 单测断言均可读）。
 * @property matchedKeyword 命中的关键词（未命中为空串；模式拦截时也保留已命中的词便于排查）。
 * @property addressee  人称判定（[PhotoGateAddressees]）。
 * @property mode       本轮会话模式（原样回传）。
 */
class PhotoGateResult(
    val requested: Boolean,
    val reason: String,
    val detail: String,
    val matchedKeyword: String,
    val addressee: String,
    val mode: String,
)

/**
 * 本地意图闸门入口（纯函数）。
 *
 * @param text 用户本轮原始文本（可为空串：直接不触发）。
 * @param operatorName 当前角色名（可空/空串：不参与人称匹配）。
 * @param mode 会话模式：`online` / `offline` / `director` …（仅 `online` 允许，决策 D2）。
 */
fun shouldRequestPhoto(text: String, operatorName: String, mode: String): PhotoGateResult {
    val trimmed = text.trim()
    val normalizedMode = mode.trim()

    // 1) 决策 D2：模式闸门最先短路（离线/导演即使命中关键词也不生图，聊天照常进行）。
    if (!normalizedMode.equals("online", ignoreCase = true)) {
        return PhotoGateResult(
            requested = false,
            reason = PhotoGateReasons.MODE_NOT_ONLINE,
            detail = "仅线上模式允许生成照片（当前模式：${if (normalizedMode.isEmpty()) "未知" else normalizedMode}）",
            matchedKeyword = "",
            addressee = PhotoGateAddressees.NONE,
            mode = normalizedMode,
        )
    }

    // 2) 关键词闸门。
    val keyword = firstMatchedKeyword(trimmed)
        ?: return PhotoGateResult(
            requested = false,
            reason = PhotoGateReasons.NO_PHOTO_KEYWORD,
            detail = "文本中没有照片类关键词",
            matchedKeyword = "",
            addressee = PhotoGateAddressees.NONE,
            mode = normalizedMode,
        )

    // 3) 误伤 A：讨论已存在的照片。
    if (EXISTING_PHOTO_REFERENCE.any { it.containsMatchIn(trimmed) }) {
        return reject(PhotoGateReasons.EXISTING_PHOTO_REFERENCE, "在讨论已有照片（照片里 / 这张照片），不是在要新照片", keyword, PhotoGateAddressees.NONE, normalizedMode)
    }

    // 4) 人称预判（第三方排除与后续判定共用）。
    val hasYou = hasSecondPersonAddress(trimmed)
    val hasOperator = hasOperatorAddress(trimmed, operatorName)

    // 5) 误伤 B：第三方对象。仅在**没有**你我指向时拦截，避免「给我发张照片，别让他看到」被误杀。
    if (!hasYou && !hasOperator && THIRD_PARTY_TARGET.any { it.containsMatchIn(trimmed) }) {
        return reject(PhotoGateReasons.THIRD_PARTY_TARGET, "照片对象是第三方（他 / 她 / 他们），不是当前角色", keyword, PhotoGateAddressees.NONE, normalizedMode)
    }

    // 6) 人称闸门：你 / 妳 / 您 / you / your / 角色名。
    if (hasYou) {
        return accept(keyword, PhotoGateAddressees.YOU, normalizedMode)
    }
    if (hasOperator) {
        return accept(keyword, PhotoGateAddressees.OPERATOR, normalizedMode)
    }

    // 7) 裸祈使句（发张照片 / 来一张 / 拍张照）——但先排除叙述与否定（「我昨天拍了张照片」）。
    if (NARRATION_OR_NEGATION.any { it.containsMatchIn(trimmed) }) {
        return reject(PhotoGateReasons.NARRATION_OR_NEGATION, "叙述或否定句，不是在向角色要照片", keyword, PhotoGateAddressees.NONE, normalizedMode)
    }
    if (isBareImperative(trimmed, keyword)) {
        return accept(keyword, PhotoGateAddressees.IMPERATIVE, normalizedMode)
    }

    return reject(PhotoGateReasons.NO_ADDRESSEE, "有照片关键词，但缺少人称指向（你 / 角色名）或祈使句式", keyword, PhotoGateAddressees.NONE, normalizedMode)
}

// ---------------------------------------------------------------------------
// 关键词表（命中即返回第一个，顺序稳定便于单测断言）
// ---------------------------------------------------------------------------

private class PhotoKeywordSpec(val id: String, val pattern: Regex)

private val IGNORE_CASE = RegexOption.IGNORE_CASE

/** 中文关键词（顺序 = 优先报告顺序）。 */
private val CHINESE_KEYWORDS: List<PhotoKeywordSpec> = listOf(
    PhotoKeywordSpec("照片", Regex("照片")),
    PhotoKeywordSpec("相片", Regex("相片")),
    PhotoKeywordSpec("自拍", Regex("自拍")),
    PhotoKeywordSpec("拍照", Regex("拍照|拍个照|拍张照|拍一张照|拍一照")),
    PhotoKeywordSpec("拍张", Regex("拍(?:一|两|几)?张(?:照片|照|相片|自拍)?")),
    PhotoKeywordSpec("来一张", Regex("来(?:一|两|几)?张")),
    PhotoKeywordSpec("看看你", Regex("(?:看看|瞧瞧|瞅瞅)你")),
    PhotoKeywordSpec("长什么样", Regex("长(?:什么|啥|哪)样")),
    PhotoKeywordSpec("什么样子", Regex("什么样子|啥样子")),
)

/** 英文关键词（`pic` 用词边界，避免 topic / epic / spicy 误伤）。 */
private val ENGLISH_KEYWORDS: List<PhotoKeywordSpec> = listOf(
    PhotoKeywordSpec("photo", Regex("\\bphotos?\\b", IGNORE_CASE)),
    PhotoKeywordSpec("selfie", Regex("\\bselfies?\\b", IGNORE_CASE)),
    PhotoKeywordSpec("pic", Regex("\\bpics?\\b", IGNORE_CASE)),
    PhotoKeywordSpec("picture", Regex("\\bpictures?\\b", IGNORE_CASE)),
    PhotoKeywordSpec("look like", Regex("(?:what|how)\\s+do\\s+(?:you|u)\\s+look\\s+like", IGNORE_CASE)),
)

private fun firstMatchedKeyword(text: String): String? {
    if (text.isEmpty()) return null
    for (spec in CHINESE_KEYWORDS) {
        if (spec.pattern.containsMatchIn(text)) return spec.id
    }
    for (spec in ENGLISH_KEYWORDS) {
        if (spec.pattern.containsMatchIn(text)) return spec.id
    }
    return null
}

// ---------------------------------------------------------------------------
// 误伤排除
// ---------------------------------------------------------------------------

/** 「照片里 / 这张照片 / 那张照片」= 在聊已有照片。 */
private val EXISTING_PHOTO_REFERENCE: List<Regex> = listOf(
    Regex("(?:照片|相片)(?:里|中|上|内)"),
    Regex("(?:这|那|该|此)(?:张|幅|组|些)?(?:照片|相片)"),
    Regex("\\b(?:this|that|the)\\s+(?:photo|pic|picture|selfie)\\b", IGNORE_CASE),
)

/** 「发照片给他 / 发照片看看他 / 帮他拍张照」= 第三方对象。 */
private val THIRD_PARTY_TARGET: List<Regex> = listOf(
    // 发张照片给他 / 发照片给他们
    Regex("(?:发|来|拍|整|生成|画|做)[^。！？!?，,]{0,6}?(?:给|让|帮|替|为|送给)(?:他|她|它|他们|她们)"),
    // 发照片看看他 / 照片给他看看
    Regex("(?:照片|相片|自拍|拍照)[^。！？!?，,]{0,6}?(?:看看|瞧瞧|瞅瞅|见见)(?:他|她|它|他们|她们)"),
    // 帮他拍张照片 / 给她来一张
    Regex("(?:给|让|帮|替|为)(?:他|她|它|他们|她们)[^。！？!?]{0,4}?(?:拍|发|来|整|生成|画)"),
    // send a photo to him / show her a pic
    Regex("\\b(?:send|show|give|take|snap|share|make|draw)\\b[^.!?]{0,24}?\\b(?:to|for)\\s+(?:him|her|them)\\b", IGNORE_CASE),
    Regex("\\b(?:photo|pic|picture|selfie)s?\\b[^.!?]{0,12}?\\b(?:him|her|them)\\b", IGNORE_CASE),
)

/** 无第二人称时的叙述 / 否定（避免「我昨天拍了张照片」「我不喜欢拍照」误触发）。 */
private val NARRATION_OR_NEGATION: List<Regex> = listOf(
    Regex("(?:我|我们|咱们)(?:昨天|上次|之前|刚才|刚刚|以前|已经|当时|那时候|今天早上|今早)"),
    Regex("(?:我|我们)(?:不|没|没有|别|不想|讨厌|不喜欢)"),
    Regex("(?:了|过)(?:一|两|几)?(?:张|个)?(?:照片|相片|自拍)"),
    Regex("(?:在|正在|爱|喜欢|讨厌)(?:看|拍|讨论|说)(?:你|我)?(?:的)?(?:照片|相片)"),
    Regex("\\b(?:i|we)\\b[^.!?]{0,16}\\b(?:took|taken|love|like|hate|saw|seen|found|looking at)\\b", IGNORE_CASE),
    Regex("\\b(?:yesterday|last night|last week|earlier)\\b", IGNORE_CASE),
    Regex("\\b(?:we|together)\\b[^.!?]{0,12}\\b(?:go|going|take|taking|shoot|shooting)\\b", IGNORE_CASE),
)

// ---------------------------------------------------------------------------
// 人称 / 祈使
// ---------------------------------------------------------------------------

private val SECOND_PERSON: Regex = Regex("你|妳|您|\\byou\\b|\\byour\\b|\\byours\\b", IGNORE_CASE)

private fun hasSecondPersonAddress(text: String): Boolean = SECOND_PERSON.containsMatchIn(text)

private fun hasOperatorAddress(text: String, operatorName: String): Boolean {
    val name = operatorName.trim()
    if (name.length < 2) return false
    return text.lowercase().contains(name.lowercase())
}

/**
 * 裸祈使：无第二人称时也能确定「是在向角色要照片」的句式。
 *  - 中文：请求动词与照片名词相邻（发张照片 / 来一张照片 / 拍张照 / 看看照片 / 自拍一张）；
 *  - 英文：send / show / take … + photo / pic / selfie；
 *  - 整句就是一个祈使短语（「来一张」「拍张」「拍照」「发张照片看看」）。
 * 刻意**不**把「拍照技术不错」「我昨天拍了张照片」算作祈使（叙述/描述由上一道闸门兜住）。
 */
private fun isBareImperative(text: String, keyword: String): Boolean {
    if (keyWordIsAction(keyword) && STANDALONE_IMPERATIVE.containsMatchIn(text)) return true
    return CHINESE_REQUEST_IMPERATIVE.containsMatchIn(text) ||
        CHINESE_TAKE_IMPERATIVE.containsMatchIn(text) ||
        ENGLISH_IMPERATIVE.containsMatchIn(text)
}

/** 关键词本身是动作词（拍/来/自拍），整句为祈使短语时可直接放行。 */
private fun keyWordIsAction(keyword: String): Boolean =
    keyword in setOf("拍照", "拍张", "来一张", "自拍")

/**
 * 「发张照片 / 来一张照片 / 看看照片 / 整一张 / 生成一张」：
 * 只有「发 / 来 / 整 / 生成 / 画 / 看看」这类**纯请求动词**才允许与照片名词相邻。
 */
private val CHINESE_REQUEST_IMPERATIVE: Regex = Regex(
    "(?:发|来|整|生成|画|看看|瞧瞧|瞅瞅)" +
        "[我给我们帮]{0,2}" +
        "(?:一|两|几)?(?:张|个)?" +
        "(?:照片|相片|自拍|照|图)",
)

/**
 * 「拍张照 / 拍一张发我 / 自拍一张」：
 * 「拍 / 自拍」必须带量词（张 / 个），且后面不能紧跟「技术 / 水平 / 风格 …」等描述性词，
 * 从而避免把「拍照技术不错」误判成请求。
 */
private val CHINESE_TAKE_IMPERATIVE: Regex = Regex(
    "(?:拍|自拍)(?:一|两|几)?(?:张|个)" +
        "(?:照片|相片|照|自拍|图)?",
)

/** 「send me a pic / show your photo / take a selfie」。 */
private val ENGLISH_IMPERATIVE: Regex = Regex(
    "\\b(?:send|show|give|take|snap|share|see)\\b[^.!?]{0,20}?\\b(?:photo|pic|picture|selfie)s?\\b",
    IGNORE_CASE,
)

/** 整句即祈使短语（允许标点/语气词收尾）。 */
private val STANDALONE_IMPERATIVE: Regex = Regex(
    "^\\s*(?:再|快|请|麻烦)?\\s*" +
        "(?:来|拍|自拍|发|整|生成|画)" +
        "(?:一|两|几)?(?:张|个)?" +
        "(?:照片|相片|自拍|照|图)?" +
        "\\s*[。.!！?？~～]*\\s*$",
)

// ---------------------------------------------------------------------------
// 结果构造
// ---------------------------------------------------------------------------

private fun accept(keyword: String, addressee: String, mode: String): PhotoGateResult = PhotoGateResult(
    requested = true,
    reason = PhotoGateReasons.ACCEPTED,
    detail = "允许生成照片（关键词：$keyword，人称：$addressee，模式：$mode）",
    matchedKeyword = keyword,
    addressee = addressee,
    mode = mode,
)

private fun reject(
    reason: String,
    detail: String,
    keyword: String,
    addressee: String,
    mode: String,
): PhotoGateResult = PhotoGateResult(
    requested = false,
    reason = reason,
    detail = detail,
    matchedKeyword = keyword,
    addressee = addressee,
    mode = mode,
)