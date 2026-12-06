package com.mina.legadostudio.mcp

import com.mina.legadostudio.domain.JsStaticAnalyzer
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

internal fun StudioMcpServer.registerReverseTools(server: Server) {
    server.tool("analyze_js",
        "REA 静态 JS/脚本逆向分诊（只读、不执行 JS、不联网）：输入 pageId、logId 或 script 三选一，返回 HTML <script> 清单、加密/签名/请求/字体/混淆信号、按正则 pattern 定位并轻度格式化压缩片段，以及显式扫描边界（evidenceLevel=observation, staticOnly=true）。",
        ToolSchema(
            properties = buildJsonObject {
                put("pageId", stringProp("可选：已保存网页快照 ID（与 logId / script 三选一）"))
                putJsonObject("logId") {
                    put("type", "integer")
                    put("description", "可选：HTTP 抓包日志 ID，分析其 responseBody（与 pageId / script 三选一）")
                }
                put("script", stringProp("可选：直接传入 JS/HTML 文本片段（与 pageId / logId 三选一）"))
                put("contentKind", stringProp("可选：auto（默认）/ html / js"))
                put("pattern", stringProp("可选：正则搜索词，例如 encrypt|sign|AES|HMAC|token"))
                putJsonObject("scriptIndex") {
                    put("type", "integer")
                    put("minimum", 0)
                    put("description", "可选：HTML 中第 N 个 <script> 标签下标（0 起），仅聚焦该内联脚本")
                }
                putJsonObject("maxHits") {
                    put("type", "integer")
                    put("minimum", 1)
                    put("maximum", JsStaticAnalyzer.MAX_HITS_CAP)
                    put("description", "可选：pattern 最大命中条数，默认 20，最大 100")
                }
                putJsonObject("contextChars") {
                    put("type", "integer")
                    put("minimum", JsStaticAnalyzer.MIN_CONTEXT_CHARS)
                    put("maximum", JsStaticAnalyzer.MAX_CONTEXT_CHARS)
                    put("description", "可选：每条命中前后上下文字符数，默认 180（40..600）")
                }
                putJsonObject("formatSnippets") {
                    put("type", "boolean")
                    put("description", "可选：压缩单行代码自动轻度换行便于阅读，默认 true")
                }
            },
            required = emptyList(),
        ),
        toolAnnotations = readOnly,
    ) { req ->
        runCatching {
            val pageId = req.arguments.str("pageId")
            val logId = req.arguments.int("logId")
            val script = req.arguments.str("script")
            val sourcesGiven = listOfNotNull(pageId, logId, script).size
            require(sourcesGiven == 1) { "pageId、logId、script 必须且只能传入其中一个" }

            val entry = pageId?.let { savedEntry(req.arguments, it) }
            require(entry == null || entry.kind == "page") { "需要 pageId" }
            val log = logId?.let { id ->
                app.database.dao().httpLog(id.toLong()) ?: error("HTTP 日志不存在：logId=$id")
            }

            val text = entry?.text ?: log?.responseBody ?: script.orEmpty()
            val report = JsStaticAnalyzer.analyze(
                content = text,
                contentKind = req.arguments.str("contentKind") ?: "auto",
                pattern = req.arguments.str("pattern"),
                scriptIndex = req.arguments.int("scriptIndex"),
                maxHits = req.arguments.int("maxHits") ?: JsStaticAnalyzer.DEFAULT_MAX_HITS,
                contextChars = req.arguments.int("contextChars") ?: JsStaticAnalyzer.DEFAULT_CONTEXT_CHARS,
                formatSnippets = req.arguments.bool("formatSnippets") ?: true,
            )
            val ctxId = contextId(req.arguments)
            val payload = linkedMapOf<String, Any?>(
                "contextId" to ctxId,
                "sourceKind" to when {
                    entry != null -> "page"
                    log != null -> "http_log"
                    else -> "inline_script"
                },
                "report" to report,
            )
            entry?.let {
                payload["pageId"] = it.id
                payload["snapshot"] = contexts.metadata(it)
            }
            log?.let {
                payload["logId"] = it.id
                payload["logUrl"] = it.finalUrl.ifBlank { it.url }
            }
            ok(app.gson.toJson(payload))
        }.getOrElse { err(it.message.orEmpty()) }
    }
}
