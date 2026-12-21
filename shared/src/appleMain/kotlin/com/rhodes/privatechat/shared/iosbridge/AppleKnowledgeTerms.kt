@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.rhodes.privatechat.shared.knowledge

import kotlinx.cinterop.useContents
import platform.Foundation.NSMakeRange
import platform.NaturalLanguage.*

private val words by lazy { NLEmbedding.wordEmbeddingForLanguage(NLLanguageSimplifiedChinese) }

internal actual fun expandChinese(query: String): Map<String, List<String>> {
    if (query.none { it in '一'..'鿿' }) return emptyMap()
    val tokenizer = NLTokenizer(NLTokenUnit.NLTokenUnitWord)
    tokenizer.setLanguage(NLLanguageSimplifiedChinese)
    tokenizer.string = query
    val tokens = mutableSetOf<String>()
    tokenizer.enumerateTokensInRange(NSMakeRange(0uL,query.length.toULong())) { range,_,_ ->
        range.useContents {
            val token = query.substring(location.toInt(), (location+length).toInt())
            if (token.length >= 2 && token.all { it.isLetterOrDigit() }) tokens.add(token)
        }
    }
    return tokens.toList().takeLast(10).associateWith { term ->
        words?.neighborsForString(term, 40uL, NLDistanceType.NLDistanceTypeCosine)
            .orEmpty().filterIsInstance<String>()
    }
}
