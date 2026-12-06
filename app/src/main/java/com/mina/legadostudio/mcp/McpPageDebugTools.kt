package com.mina.legadostudio.mcp

import com.google.gson.JsonParser
import com.mina.legadostudio.network.HttpOrigin
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

internal fun StudioMcpServer.registerPageDebugTools(server: Server) {
    server.tool("fetch_page", "抓取并保存网页上下文。responseMode=auto首次抓取默认返回6000字符预览+pageId（?compact=1连接的auto缺省降为2000）；显式maxChars(0..12000)始终优先，preview模式缺省6000。reference模式或auto命中缓存时不回正文、仅引用。同任务相同URL(含POST)五分钟内复用。用read_page分段/搜索、analyze_html/inspect_rule(pageId)测试，勿重复传HTML。refresh=true强制联网。", fetchSchema(), toolAnnotations = openWrite) { req ->
        // 与已保存阅读 Web origin 完全相同：不抓页，引导用专用页面工具（阅读网页要登录态与 SPA 交互）
        val readerConfig = withContext(Dispatchers.IO) { runCatching { app.readerWebConfig.load() }.getOrNull() }
        if (readerConfig != null && ReaderWebOriginHint.matches(req.arguments.str("url"), readerConfig)) {
            return@tool ok(app.gson.toJson(ReaderWebOriginHint.payload(readerConfig)))
        }
        runCatching { fetchPageOk(req.arguments) }.getOrElse { verificationAware(it, req.arguments) }
    }
    server.tool("analyze_html", "分析HTML或测试纯 jsoup CSS 选择器（selector 不支持 Legado 的 @css:/@@/XPath/JS 组合规则；完整规则请用 inspect_rule）。优先传pageId分析完整快照，无需联网；html与pageId二选一。", schema(mapOf("html" to "HTML（与pageId二选一）", "pageId" to "已存网页ID", "baseUrl" to "基础URL", "selector" to "仅纯 jsoup CSS 选择器；完整 Legado 规则用 inspect_rule"), emptyList()), toolAnnotations = readOnly) { req ->
        runCatching {
            require(!(req.arguments.str("html") != null && req.arguments.str("pageId") != null)) { "html/pageId不能同时传入" }
            val e = req.arguments.str("pageId")?.let { savedEntry(req.arguments, it) }
            require(e == null || e.kind == "page") { "需要pageId" }
            val html = e?.text ?: req.arguments.str("html") ?: error("需要html或pageId")
            val base = req.arguments.str("baseUrl") ?: e?.page?.finalUrl.orEmpty()
            val selector = req.arguments.str("selector").orEmpty()
            val output = withContext(Dispatchers.Default) { if (selector.isBlank()) app.analyzer.analyze(html, base) else app.analyzer.testSelector(html, base, selector) }
            // 统一带上下文句柄：即使直传 html 不落引用，也回 contextId，AI 后续可用同一上下文续查
            val ctxId = contextId(req.arguments)
            ok(app.gson.toJson(if (e == null) mapOf("contextId" to ctxId, "output" to output)
                else mapOf("contextId" to ctxId, "pageId" to e.id, "snapshot" to contexts.metadata(e), "output" to output)))
        }.getOrElse { err(it.message.orEmpty()) }
    }
    server.tool("inspect_rule", "用Legado解析器运行规则。output.values 是逐元素提取后再逐元素套 ##正则## 的列表；output.first 是首项。elements 仅作前100项选择器预览，不与 values 逐项对应。countOnly=true 只回 output.count；limit=N 只回 values 前 N 项且 count 仍为全量。传pageId使用完整快照、不重新抓取、不回传网页正文；只传url也复用快照；refresh=true强制联网；WebView验证模式保持实时。规则内JS仍可主动联网。", schema(mapOf("url" to "实时请求URL（与pageId二选一）", "pageId" to "已存网页ID", "rule" to "Legado规则", "method" to "GET/POST/HEAD", "charset" to "可选编码"), listOf("rule")), toolAnnotations = openWrite) { req ->
        runCatching {
            val pageId = req.arguments.str("pageId")
            require(!(pageId != null && req.arguments.str("url") != null)) { "url/pageId不能同时传入" }
            require(!(pageId != null && req.arguments.bool("refresh") == true)) { "refresh需要url，不能刷新pageId" }
            val countOnly = req.arguments.bool("countOnly") == true
            val limit = req.arguments.int("limit")
            require(limit == null || limit in 0..McpPageFetchEvidence.INSPECT_LIMIT_MAX) {
                "limit 必须是 0..${McpPageFetchEvidence.INSPECT_LIMIT_MAX}"
            }
            val webViewLive = pageId == null && req.arguments.str("url")?.let { app.domainModes.requiresWebView(it) } == true
            val fetched = if (pageId == null && !webViewLive) contextFetch(req.arguments) else null
            val hit = fetched?.second
            val e = pageId?.let { savedEntry(req.arguments, it) } ?: hit?.entry
            require(e == null || e.kind == "page") { "需要pageId" }
            val inspectCtxId = contextId(req.arguments)
            val input = com.mina.legadostudio.runtime.LegadoRuntime.InspectRequest(
                e?.page?.finalUrl ?: req.arguments.str("url") ?: error("需要url或pageId"),
                req.arguments.str("method") ?: "GET", charset = req.arguments.str("charset"), rule = req.arguments.str("rule") ?: error("rule不能为空"),
                contextId = inspectCtxId, sourceAnchor = inheritedAnchor(req.arguments, inspectCtxId),
            )
            val report = if (e == null) app.runtime.inspect(input) else app.runtime.inspectSnapshot(input, e.page!!)
            val navPage = fetched?.third ?: e?.page ?: report.response
            val shaped = McpPageFetchEvidence.shapeInspect(report.output, report.elements, countOnly, limit)
            val responsePage = report.response.copy(
                body = "",
                headers = emptyMap(),
                redirectChain = navPage.redirectChain,
                finalUrl = navPage.finalUrl.ifBlank { report.response.finalUrl },
            )
            val response = app.gson.toJsonTree(responsePage).asJsonObject
            response.remove("rawBytes")
            val payload = mutableMapOf<String, Any?>(
                "response" to response,
                "output" to shaped.output,
                "outputHint" to shaped.outputHint,
                "perElement" to true,
                "elementWarning" to report.elementWarning,
                "contextId" to contextId(req.arguments),
                "pageId" to e?.id,
                "cacheHit" to (hit?.reused ?: (pageId != null)),
                "snapshot" to (e?.let { contexts.metadata(it) } ?: mapOf("live" to true)),
            )
            payload.putAll(McpPageFetchEvidence.navigation(req.arguments.str("url"), navPage))
            if (shaped.elements != null) payload["elements"] = shaped.elements
            if (shaped.valuesOmitted) payload["valuesOmitted"] = true
            if (shaped.elementsOmitted) payload["elementsOmitted"] = true
            if (shaped.valuesTruncated) {
                payload["valuesTruncated"] = true
                payload["valuesReturned"] = shaped.valuesReturned
            }
            if (countOnly) payload["countOnly"] = true
            if (limit != null) payload["limit"] = limit
            ok(app.gson.toJson(payload))
        }.getOrElse { verificationAware(it) }
    }
    server.tool("debug_source", "使用 App 内运行时调试 BookSource JSON；entry 支持关键词、详情 URL、++目录、--正文、分类::URL。默认复用本任务快照，refresh=true 全程实时。注意 searchUrl 的 @js: 最后一行必须以纯表达式返回 http(s) URL 或 \"url,\"+JSON.stringify({method,body,headers})，带 return 或返回裸文本会报「返回的值无效」。", schema(mapOf("source" to "BookSource JSON（JSON 字符串或已解析的对象均可；与 projectId 二选一）", "projectId" to "可选：已保存项目 ID，与 source 二选一（绕过 source 传输，直接调试已存项目）", "entry" to "调试入口", "refresh" to "可选，true=不使用缓存"), listOf("entry")), toolAnnotations = openWrite) { req ->
        runCatching {
            val source = resolveSourceArg(req.arguments) ?: return@tool err("source/projectId 至少传一个")
            // 与 save_source 同一套 JSON 错误提示：语法错直接回行列定位片段，不进后续 debug
            runCatching { JsonParser.parseString(source).asJsonObject }.getOrNull()
                ?: return@tool err(app.validator.validate(source).issues.firstOrNull()?.let { "source 不是合法 JSON 对象：${it.message}" }
                    ?: "source 不是合法 JSON 对象")
            val entry = req.arguments.str("entry") ?: return@tool err("entry 不能为空")
            val cacheTrace = StudioMcpServer.RuntimeCacheTrace(req.arguments.bool("refresh") == true)
            val cache = runtimeCache(req.arguments, cacheTrace)
            val anchor = sourceAnchorOf(source)
            val ctxId = contextId(req.arguments)
            if (anchor != null && ctxId.isNotBlank()) {
                com.mina.legadostudio.domain.ContextAnchorRegistry.put(ctxId, anchor)
            }
            val report = app.runtime.debug(source, entry, cache, HttpOrigin(sourceAnchor = anchor, contextId = ctxId, originKind = "debug_source"))
            ok(app.gson.toJsonTree(report).asJsonObject.apply { add("cache", app.gson.toJsonTree(cacheTrace.summary())) }.toString())
        }.getOrElse { e ->
            val hint = if (e.message?.contains("返回的值无效") == true) {
                "；searchUrl 的 @js: 最后一行必须纯表达式返回 http(s) URL 或 \"url,\"+JSON.stringify({method,body,headers})，不能带 return、不能返回裸文本"
            } else ""
            if (hint.isEmpty()) verificationAware(e, req.arguments) else err(e.message.orEmpty() + hint)
        }
    }
    server.tool("eval_js", "Legado Rhino执行JS；可传pageId或logId，将完整快照或抓包响应正文注入result/src，免去复制HTML；可选jsLib直接注入书源/逆向辅助库做隔离复现。已注入官方同名对象：java（ajax/connect/加解密/非对称/签名/toNumChapter）、cookie（getCookie/getKey/setCookie/cookieToMap/mapToCookie/mergeCookies）、cache（put/get/putFile/getFile/getInt）、source（put/get/getLoginInfo/getLoginHeader）。每次调用全新作用域，报「方法不存在」对照 references/js-api.md。", ToolSchema(properties = buildJsonObject {
        put("js", stringProp("JavaScript"))
        put("baseUrl", stringProp("基础URL"))
        put("pageId", stringProp("可选网页快照ID（与logId互斥）"))
        putJsonObject("logId") { put("type", "integer"); put("description", "可选HTTP日志ID（与pageId互斥）：将响应正文注入result/src用于逆向解密或重放验算") }
        put("jsLib", stringProp("可选：书源级 jsLib 字符串（纯JS或JSON远程库映射），本轮注入父作用域供JS调用"))
    }, required = listOf("js")), toolAnnotations = openWrite) { req ->
        runCatching {
            val pageId = req.arguments.str("pageId")
            val logId = req.arguments.int("logId")
            require(!(pageId != null && logId != null)) { "pageId/logId不能同时传入" }
            val e = pageId?.let { savedEntry(req.arguments, it) }
            require(e == null || e.kind == "page") { "需要pageId" }
            val log = logId?.let { id ->
                app.database.dao().httpLog(id.toLong()) ?: error("HTTP日志不存在：logId=$id")
            }
            val js = req.arguments.str("js") ?: return@tool err("js 不能为空")
            val jsLib = req.arguments.str("jsLib")
            val evalCtxId = contextId(req.arguments)
            val usedBaseUrl = req.arguments.str("baseUrl")
                ?: e?.page?.finalUrl
                ?: log?.let { it.finalUrl.ifBlank { it.url } }
                ?: ""
            val inputText: Any? = e?.text ?: log?.responseBody
            val output = app.runtime.evaluate(
                js, usedBaseUrl, inputText,
                HttpOrigin(sourceAnchor = inheritedAnchor(req.arguments, evalCtxId), contextId = evalCtxId, originKind = "eval_js"),
                jsLib,
            )
            // 统一带上下文句柄：e==null（未传 pageId）时也要回 contextId，AI 拿得到任务上下文
            val base = when {
                e != null -> mapOf("contextId" to evalCtxId, "pageId" to e.id, "snapshot" to contexts.metadata(e), "output" to output)
                log != null -> mapOf("contextId" to evalCtxId, "logId" to log.id, "logUrl" to log.finalUrl.ifBlank { log.url }, "output" to output)
                else -> mapOf("contextId" to evalCtxId, "output" to output)
            }
            val result = if (req.arguments.bool("dumpVars") == true) base + mapOf("vars" to mapOf(
                "result" to output.value,
                "baseUrl" to usedBaseUrl,
                "pageId" to (e?.id ?: ""),
                "logId" to (log?.id),
                "jsLibLoaded" to !jsLib.isNullOrBlank(),
                "valueChars" to (output.value?.length ?: 0),
                "logCount" to output.logs.size,
                "evidenceLevel" to "derivation",
                "executionEnvironment" to "studio_rhino_sandbox",
            )) else base
            ok(app.gson.toJson(result))
        }.getOrElse { e ->
            val message = e.message.orEmpty()
            if (message.contains("【API 提示】") || message.contains("[sandbox_capability_gap")) err(message)
            else verificationAware(e)
        }
    }
}

/**
 * fetch_page / inspect_rule 回包里与抓页导航、规则输出截断有关的纯函数。
 * redirectChain 与 [com.mina.legadostudio.network.HttpFetcher.FetchResult.redirectChain] 一致：
 * 各跳请求 URL（含起点与最终落点），没有逐跳 HTTP status，不能编造。
 */
internal object McpPageFetchEvidence {
    const val INSPECT_LIMIT_MAX = 10_000

    data class InspectShape(
        val output: Any?,
        val elements: List<String>?,
        val outputHint: String,
        val valuesOmitted: Boolean,
        val elementsOmitted: Boolean,
        val valuesTruncated: Boolean,
        val valuesReturned: Int,
    )

    fun hostOf(url: String): String? {
        if (url.isBlank()) return null
        return runCatching {
            val uri = java.net.URI(url)
            uri.host?.takeIf { it.isNotBlank() }?.lowercase()
        }.getOrNull()
    }

    fun navigation(requestedUrl: String?, page: com.mina.legadostudio.network.HttpFetcher.FetchResult): Map<String, Any> {
        val chain = page.redirectChain
        val requested = requestedUrl?.takeIf { it.isNotBlank() }
            ?: chain.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: page.finalUrl
        val hosts = LinkedHashSet<String>()
        listOf(requested, page.finalUrl).plus(chain).forEach { hostOf(it)?.let { h -> hosts += h } }
        return mapOf(
            "requestedUrl" to requested,
            "finalUrl" to page.finalUrl,
            "redirectChain" to chain,
            "crossHostRedirect" to (hosts.size > 1),
        )
    }

    fun shapeInspect(
        output: io.legado.app.model.analyzeRule.LegadoRuleEngine.Output?,
        elements: List<String>,
        countOnly: Boolean,
        limit: Int?,
    ): InspectShape {
        val values = output?.values.orEmpty()
        val total = output?.count ?: values.size
        val passthroughHint = "output.values 是逐元素提取后再逐元素套 ##正则## 的列表；output.first 是首个元素。elements 仍是最多100项的选择器命中预览，不与 values 逐项对应。"
        if (countOnly) {
            return InspectShape(
                output = mapOf("count" to total),
                elements = null,
                outputHint = "countOnly=true：只返回 output.count（规则命中条数）。未序列化 values，也未序列化 elements（elements 是选择器预览，不与 values 逐项对应）。",
                valuesOmitted = true,
                elementsOmitted = true,
                valuesTruncated = false,
                valuesReturned = 0,
            )
        }
        if (limit == null) {
            return InspectShape(
                output = output,
                elements = elements,
                outputHint = passthroughHint,
                valuesOmitted = false,
                elementsOmitted = false,
                valuesTruncated = false,
                valuesReturned = values.size,
            )
        }
        val cap = limit.coerceIn(0, INSPECT_LIMIT_MAX)
        val sliced = values.take(cap)
        return InspectShape(
            output = mapOf(
                "values" to sliced,
                "first" to output?.first,
                "count" to total,
            ),
            elements = elements,
            outputHint = passthroughHint,
            valuesOmitted = false,
            elementsOmitted = false,
            valuesTruncated = sliced.size < total,
            valuesReturned = sliced.size,
        )
    }
}
