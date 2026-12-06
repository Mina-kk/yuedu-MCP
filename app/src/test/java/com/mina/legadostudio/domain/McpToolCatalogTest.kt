package com.mina.legadostudio.domain

import com.mina.legadostudio.mcp.AppInfoFacts
import com.mina.legadostudio.mcp.buildAppInfoPayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class McpToolCatalogTest {
    private fun mcpServerSources(): String {
        val dir = listOf(
            File("src/main/java/com/mina/legadostudio/mcp"),
            File("app/src/main/java/com/mina/legadostudio/mcp"),
        ).first { it.isDirectory }
        return dir.listFiles { f -> f.isFile && f.extension == "kt" }!!.sortedBy { it.name }.joinToString("\n") { it.readText() }
    }

    private fun toolNames(): Set<String> =
        Regex("""(?:addTool|tool)\("([^"]+)"""").findAll(mcpServerSources()).map { it.groupValues[1] }.toSet()

    @Test
    fun rejectsAiAndJobTools() {
        val forbidden = setOf(
            "list_models",
            "test_model",
            "ai_generate_source",
            "ai_repair_source",
            "start_job",
            "get_job",
            "cancel_job",
            "resume_job",
        )
        val found = toolNames().intersect(forbidden)
        assertTrue("AI/job tools still registered: $found", found.isEmpty())
    }

    @Test
    fun keepsSkillAndRuntimeTools() {
        val required = setOf(
            "list_skills",
            "get_skill",
            "save_skill",
            "delete_skill",
            "search_knowledge",
            "list_sources",
            "get_source",
            "save_source",
            "debug_source",
            "check_source",
            "inspect_rule",
            "eval_js",
            "get_logs",
            "get_log",
            "get_http_logs",
            "get_http_log",
            "get_crash_logs",
            "get_crash_log",
            "get_diagnostic_snapshots",
            "get_diagnostic_snapshot",
            "create_context",
            "get_context",
            "update_context",
            "clear_context",
            "list_contexts",
            "read_page",
            "read_result",
            "match_sources",
            "get_corpus_source",
            "get_corpus_shard",
            "read_knowledge",
            "get_skill_reference",
            "get_domain_modes",
            "set_domain_mode",
            "browser_verify",
            "get_verification_status",
            "get_cookies",
            "set_cookie",
            "clear_cookies",
            "capture_once",
            "webview_capture",
            "webview_render",
            "webview_eval",
            "archive_source_versions",
            "import_reader",
            "list_captures",
            "get_capture",
            "poll_capture",
            "get_capture_resource",
            "analyze_sources",
            "export_checked_sources",
            "reader_web_status",
            "reader_web_sync_source",
            "reader_web_verify",
            "reader_web_debug",
            "reader_web_search",
            "reader_web_page",
            "analyze_js",
        )
        val missing = required - toolNames()
        assertTrue("missing required tools: $missing", missing.isEmpty())
    }

    @Test
    fun toolCatalogHasSeventyFourTools() {
        val names = Regex("""(?:addTool|tool)\("([^"]+)"""")
            .findAll(mcpServerSources()).map { it.groupValues[1] }.toList()
        assertEquals("重复注册的工具体现在计数上", names.size, names.toSet().size)
        assertEquals("加入 analyze_js 后工具总数为 74", 74, names.size)
    }

    @Test
    fun getAppInfoDeclaresNoAi() {
        val facts = AppInfoFacts(
            versionName = "1.3.5",
            versionCode = 196,
            packageName = "com.mina.legadostudio",
            mcpPath = "/mcp",
            corpusSourceCount = 0,
            bookSourceType = 0,
            bookSourceTypeName = "文本",
            buildRevision = "development",
            buildType = "debug",
        )
        val expectedUi = listOf("mcp", "sources", "skills", "verification", "logs")
        for (detail in listOf(true, false)) {
            val payload = buildAppInfoPayload(detail = detail, facts = facts)
            assertEquals("ai must be false (detail=$detail)", false, payload["ai"])
            assertEquals("role must be mcp-runtime (detail=$detail)", "mcp-runtime", payload["role"])
            assertEquals("ui tabs (detail=$detail)", expectedUi, payload["ui"])
        }
        // save_source 契约已改：同 URL 不同 JSON 保留为新版本（不再 trimEnd('/') 归并、不静默覆盖）
        val source = mcpServerSources()
        assertTrue(source.contains("同 URL 不同 JSON"))
        assertTrue(source.contains("newVersion"))
    }
}
