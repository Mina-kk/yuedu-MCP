package com.mina.legadostudio.mcp

import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import com.mina.legadostudio.data.db.ProjectEntity
import com.mina.legadostudio.data.db.ProjectSummary
import com.mina.legadostudio.domain.BookSourceValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceListResultChainTest {
    private val gson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()
    private val validator = BookSourceValidator()

    private fun sourceJson(name: String, url: String, note: String) = """
        {"bookSourceName":"$name","bookSourceUrl":"$url","bookSourceType":0,
         "ruleToc":{"chapterList":"class.c@tag.a"},"ruleContent":{"content":"id.c@text $note"}}
    """.trimIndent()

    /** 走与 save_source 相同的校验 + decideSave，再 annotate 出 domainKey/identityKey。 */
    private fun saveViaToolPath(json: String, existing: List<ProjectEntity>, now: Long): ProjectEntity {
        val report = validator.validate(json)
        assertTrue("save_source would reject: ${report.issues}", report.isValid)
        val obj = com.google.gson.JsonParser.parseString(json).asJsonObject
        val decision = McpSourceTools.decideSave(obj, false, existing, now, rawSource = json)
        val project = decision.project
        return project.copy(
            domainKey = SourceListGrouping.domainKey(project.siteUrl),
            identityKey = SourceListGrouping.identityKey(project.siteUrl, project.sourceJson),
        )
    }

    private fun savedLibrary(domains: Int, perDomain: Int): List<ProjectEntity> {
        val saved = mutableListOf<ProjectEntity>()
        var now = 1_700_000_000_000L
        for (d in 1..domains) {
            for (i in 1..perDomain) {
                val url = "https://bulk-d${d.toString().padStart(2, '0')}.invalid/item$i"
                val json = sourceJson("BULK d$d i$i", url, "v$i")
                saved += saveViaToolPath(json, saved.filter { it.siteUrl == url }, now)
                now += 1
            }
        }
        return saved
    }

    private fun summaries(projects: List<ProjectEntity>) = projects.map {
        ProjectSummary(it.id, it.name, it.siteUrl, it.stage, it.createdAt, it.updatedAt)
    }

    private fun groupedJson(projects: List<ProjectEntity>, offset: Int = 0, limit: Int = 20, itemLimit: Int = 20, query: String? = null): String {
        val page = SourceListGrouping.pageGroups(summaries(projects), query, false, offset, limit, itemLimit)
        val counts = projects.groupingBy { it.siteUrl.trim() }.eachCount()
        return gson.toJson(SourceListPayloads.groupedPage(page, counts, query, false))
    }

    @Test fun savePathMaintainsDomainAndIdentityKeys() {
        val library = savedLibrary(2, 2)
        assertTrue(library.all { it.domainKey.endsWith(".invalid") })
        assertTrue(library.all { it.identityKey.startsWith("u:") })
        assertEquals(4, library.map { it.identityKey }.toSet().size)
    }

    @Test fun groupedPageAfterBulkSaveExceedsBoundAndFallbackKeepsCounts() {
        val library = savedLibrary(25, 20)
        assertEquals(500, library.size)
        assertTrue(library.all { it.domainKey.isNotBlank() && it.identityKey.isNotBlank() })
        val json = groupedJson(library)
        assertTrue("expected overflow-sized group page, got ${json.length}", json.length > McpResponsePayloads.MAX_RESPONSE_CHARS)
        val parsed = JsonParser.parseString(json).asJsonObject
        assertTrue(parsed.get("groupByDomain").asBoolean)
        assertTrue(parsed.get("groups").isJsonArray)
        assertEquals(25, parsed.get("groupTotal").asInt)
        assertEquals(500, parsed.get("sourceTotal").asInt)
        assertTrue(parsed.get("hasMore").asBoolean)
        assertEquals(20, parsed.get("groups").asJsonArray.size())

        val fallback = McpResponsePayloads.inlineFallbackPayload(json)
        val fallbackJson = gson.toJson(fallback)
        val fallbackObj = JsonParser.parseString(fallbackJson).asJsonObject
        assertTrue(fallbackObj.get("error").asString.contains("无法保存引用"))
        assertTrue(fallbackObj.get("truncated").asBoolean)
        assertEquals(25, fallbackObj.get("groupTotal").asInt)
        assertEquals(500, fallbackObj.get("sourceTotal").asInt)
        assertTrue(fallbackObj.get("groupByDomain").asBoolean)
        // 旧截断文本不是合法 JSON，前端 parse 后 data=null，会误报「分组分页格式错误」。
        val legacy = McpResponsePayloads.inlineFallbackText(json)
        assertTrue(runCatching { JsonParser.parseString(legacy) }.isFailure)
    }

    @Test fun emptyAndOutOfRangeAndNoMatchPagesStayValidJson() {
        val library = savedLibrary(3, 1)
        for (json in listOf(
            groupedJson(emptyList()),
            groupedJson(library, offset = 40),
            groupedJson(library, query = "NO_SUCH_SOURCE_XYZ"),
        )) {
            val obj = JsonParser.parseString(json).asJsonObject
            assertTrue(obj.get("groupByDomain").asBoolean)
            assertTrue(obj.get("groups").isJsonArray)
            assertEquals(0, obj.get("groups").asJsonArray.size())
            assertFalse(obj.get("hasMore").asBoolean)
            assertTrue(obj.get("groupTotal").asInt >= 0)
            assertTrue(obj.get("sourceTotal").asInt >= 0)
        }
    }

    @Test fun resultReferencePayloadIncludesMatchingCharCounts() {
        val json = groupedJson(savedLibrary(25, 20))
        val metadata = linkedMapOf<String, Any>(
            "id" to "result-1", "kind" to "result", "totalChars" to json.length,
            "sha256" to "a".repeat(64), "ageMs" to 0L, "stale" to false, "expiresInMs" to 1_000L, "url" to "",
        )
        val payload = McpResponsePayloads.resultReferencePayload(metadata, "ctx-1", "result-1", json)
        assertEquals(json.length, payload["resultChars"])
        assertEquals(json.length, payload["totalChars"])
        assertEquals(true, payload["hasMore"])
        assertEquals("ctx-1", payload["resultContextId"])
        JsonParser.parseString(gson.toJson(payload)).asJsonObject
    }
}
