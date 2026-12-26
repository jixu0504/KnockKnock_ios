package com.rhodes.privatechat.shared.domain.memory

import com.rhodes.privatechat.shared.prompt.readTestResource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** M3 A4：确保 F01–F12 复现矩阵具有可执行的正负例和明确状态。 */
class M3ReproMatrixFixtureTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun hasExactlyTwelveUniqueCasesAndRequiredFields() {
        val rows = loadRows()
        assertEquals((1..12).map { "F" + it.toString().padStart(2, '0') }, rows.map { it["id"]!!.jsonPrimitive.content })
        rows.forEach { row ->
            assertTrue(row["title"]!!.jsonPrimitive.content.isNotBlank())
            assertTrue(row["positive"]!!.jsonObject.isNotEmpty())
            assertTrue(row["negative"]!!.jsonArray.isNotEmpty())
            assertTrue(row["expectedOutcome"]!!.jsonPrimitive.content.isNotBlank())
            assertTrue(row["evidence"]!!.jsonArray.isNotEmpty())
            assertTrue(row["status"]!!.jsonPrimitive.content in setOf("PASS", "FAIL", "UNMEASURED"))
        }
    }

    @Test
    fun matrixContainsBothKnownGapsAndUnmeasuredCases() {
        val statuses = loadRows().map { it["status"]!!.jsonPrimitive.content }.toSet()
        assertTrue("FAIL" in statuses)
        assertTrue("UNMEASURED" in statuses)
    }

    private fun loadRows(): List<JsonObject> = readTestResource("eval/m3-f01-f12-repro-v1.jsonl")
        .lineSequence()
        .filter { it.isNotBlank() }
        .map { json.parseToJsonElement(it).jsonObject }
        .toList()
}
