package com.mina.legadostudio.runtime

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.mina.legadostudio.domain.BookSourceValidator
import com.mina.legadostudio.domain.ContentPagination
import com.mina.legadostudio.domain.ContentPlainText
import com.mina.legadostudio.domain.JsTemplates
import com.mina.legadostudio.domain.SourceCheckEvidence
import com.mina.legadostudio.network.HttpFetcher
import com.mina.legadostudio.network.HttpLogRecorder
import com.mina.legadostudio.network.HttpOrigin
import com.mina.legadostudio.verification.DomainModeStore
import com.mina.legadostudio.verification.WebViewPageLoader
import io.legado.app.model.analyzeRule.LegadoRuleEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

class EmbeddedLegadoRuntime(
    private val fetcher: HttpFetcher,
    private val validator: BookSourceValidator,
    private val engine: LegadoRuleEngine = LegadoRuleEngine(),
    private val rhino: RhinoEvaluator,
    private val webViewLoader: WebViewPageLoader? = null,
    private val domainModes: DomainModeStore? = null,
    private val httpLogs: HttpLogRecorder? = null,
) : LegadoRuntime {
    override suspend fun inspect(request: LegadoRuntime.InspectRequest) = withContext(Dispatchers.IO) {
        val origin = HttpOrigin(sourceAnchor = request.sourceAnchor, contextId = request.contextId, originKind = "inspect_rule")
        val response = fetchAbsolute(request.url, request.method, request.headers, request.body, request.charset, origin)
        inspectSnapshot(request, response)
    }
    suspend fun inspectSnapshot(request: LegadoRuntime.InspectRequest, response: HttpFetcher.FetchResult) = withContext(Dispatchers.Default) {
        val origin = HttpOrigin(sourceAnchor = request.sourceAnchor, contextId = request.contextId, originKind = "inspect_rule")
        val values = request.rule.takeIf { it.isNotBlank() }
            ?.let { rule ->
                // inspect 也走规则核：与 debug 字段抽取同一份 getString 语义（src/result、@put/@get、{{}}）
                val session = ruleSession(
                    response.body,
                    response.finalUrl,
                    mapOf(RhinoEvaluator.BINDING_SOURCE_ANCHOR to request.sourceAnchor.orEmpty()),
                    origin,
                )
                session.getStringList(rule).orEmpty()
            }
            .orEmpty()
        val output = values.takeIf { it.isNotEmpty() }?.let { LegadoRuleEngine.Output(it, it.firstOrNull(), it.size) }
        val elementRule = request.rule.takeIf { it.isNotBlank() && !hasJs(it) }
            ?.let { LegadoStringRule.elementRule(it) }.orEmpty()
        val elementAttempt = runCatching { elementRule.takeIf { it.isNotBlank() }
            ?.let { engine.elements(response.body, it, request.kind ?: LegadoRuleEngine.detect(it)).take(100) }.orEmpty() }
        val pseudoSelectorWarning = pseudoSelectorWarning(request.rule)
        val warning = listOfNotNull(
            elementAttempt.exceptionOrNull()?.let { "元素预览不可用：${it.message}" },
            pseudoSelectorWarning,
        ).takeIf { it.isNotEmpty() }?.joinToString("；")
        LegadoRuntime.InspectReport(response.copy(body = response.body.take(300_000)), output,
            elementAttempt.getOrDefault(emptyList()), warning)
    }

    override suspend fun debug(sourceJson: String, entry: String): LegadoRuntime.DebugReport = debug(sourceJson, entry, null)

    /**
     * cacheFetch 按调用传入（每个 MCP 任务一份闭包，指向各自的任务上下文缓存），
     * 并行调试多个书源时互不干扰，也不再需要全局开关与跨任务互斥。
     */
    override suspend fun debug(
        sourceJson: String,
        entry: String,
        cacheFetch: (suspend (HttpFetcher.FetchRequest) -> HttpFetcher.FetchResult)?,
    ): LegadoRuntime.DebugReport = debug(sourceJson, entry, cacheFetch, null)

    override suspend fun debug(
        sourceJson: String,
        entry: String,
        cacheFetch: (suspend (HttpFetcher.FetchRequest) -> HttpFetcher.FetchResult)?,
        origin: HttpOrigin?,
    ): LegadoRuntime.DebugReport = withContext(Dispatchers.IO) {
        val root = JsonParser.parseString(sourceJson).asJsonObject
        val sourceAnchorUrl = root.text("bookSourceUrl").orEmpty()
        // 一次 debug 一份运行状态：变量层（chapter→book→ruleData→source）、jsLib 装载结果、诊断。
        // 不同 MCP 任务各自新建，天然不串。
        val runtimeState = ReaderRuntimeState(sourceAnchorUrl, origin)
        val state = runtimeState.sourceVariables
        // jsLib：内联片段直接进作用域；JSON 映射里的 http(s) 值是远程库，经受限 fetcher 下载
        // （上游 SharedJsScope.evaluateJsLib 同语义）。下载能力不可用时抛 ReaderRuntimeEnvironmentException，
        // 不再静默跳过——跳过会让依赖该库的规则报 ReferenceError 并被误判成书源错误。
        val rawJsLib = root.text("jsLib")?.takeIf { it.isNotBlank() }
        var jsLibNote: String? = null
        if (rawJsLib != null) {
            // 上游 SharedJsScope.evaluateJsLib 236-259：JSON 映射里的 http(s) 值才是远程库；
            // 其余值是内联片段，直接执行。只有真的声明了远程库时才需要下载能力。
            val spec = ReaderRequestTemplate.parseJsLibSpec(rawJsLib)
            val loaded = if (spec.remoteUrls.isEmpty()) {
                ReaderRequestTemplate.JsLibLoadResult(spec.inlineParts, emptyList())
            } else {
                ReaderRequestTemplate.loadJsLib(
                    raw = rawJsLib,
                    sourceUrl = sourceAnchorUrl,
                    fetcher = { url -> fetchJsLibSource(url, origin) },
                )
            }
            runtimeState.jsLibSources = loaded.inlineSources
            runtimeState.jsLibDiagnostics += loaded.diagnostics
            jsLibNote = loaded.diagnostics.takeIf { it.isNotEmpty() }?.joinToString("；")
        }
        // 书源级 enabledCookieJar（官方默认 true；本字段为 false 时该源全部请求不走自动 Cookie jar——
        // 不回带也不吸收 Set-Cookie；用户显式 Cookie 头/验证中心注入不受此开关影响）。
        // 经 bindings 透传给 RhinoEvaluator，JS 内 java.ajax/connect/get/post 的二次请求同口径隔离。
        val sourceCookieJar = root.get("enabledCookieJar")?.takeUnless { it.isJsonNull }?.asBoolean ?: true
        // 官方内置变量 book：一次 debug 里各阶段共享同一实例——
        // origin/originName/type 取书源头字段；detail/list 阶段抽取的字段写回（book.name 等）；
        // book.putVariable 的自定义变量池与 source 变量一样跨规则求值共享。
        val book = BookJsApi().apply {
            this.origin = root.text("bookSourceUrl").orEmpty()
            this.originName = root.text("bookSourceName").orEmpty()
            this.type = root.get("bookSourceType")?.takeUnless { it.isJsonNull }?.let { runCatching { it.asInt }.getOrDefault(0) } ?: 0
        }
        // 观测 cache + JS 日志汇出：整个 debug 生命周期共享一份，
        // 报告里的 jsLogs / cacheSnapshot / recentCachePuts 从这里取（见 enrichReport）。
        val cacheProbe = SnapshottingCache()
        val jsLogLines = mutableListOf<String>()
        val bindings = mutableMapOf<String, Any?>(
            RhinoEvaluator.BINDING_USE_COOKIE_JAR to sourceCookieJar,
            RhinoEvaluator.BINDING_SOURCE_ANCHOR to sourceAnchorUrl,
            RhinoEvaluator.BINDING_VARIABLES to runtimeState.variables(),
            "cache" to cacheProbe,
            RhinoEvaluator.BINDING_JS_LOG to { line: String ->
                while (jsLogLines.size >= 200) jsLogLines.removeAt(0)
                jsLogLines += line.take(500)
            },
        )
        runtimeState.jsLibSources?.let { sources -> bindings[RhinoEvaluator.BINDING_JSLIB] = { sources.joinToString("\n") } }
        val report = when {
            entry.startsWith("--") -> debugContent(root, entry.removePrefix("--"), state, cacheFetch, origin, bindings, book, jsLibNote, runtimeState)
            entry.startsWith("++") -> debugToc(root, entry.removePrefix("++"), state, cacheFetch, origin, bindings, book, jsLibNote, runtimeState)
            entry.contains("::") -> {
                val parts = entry.split("::", limit = 2)
                val explore = root.get("ruleExplore")?.takeUnless { it.isJsonNull }?.asJsonObject
                val bookList = explore?.get("bookList")
                require(bookList == null || bookList.isJsonNull || bookList.isJsonPrimitive) {
                    "ruleExplore.bookList 必须是基本类型或 null"
                }
                // LegadoTeam BookList.kt:84-88: choose a whole block, never merge fields.
                val rules = if (explore?.text("bookList").isNullOrBlank()) {
                    root.get("ruleSearch")?.takeUnless { it.isJsonNull }?.asJsonObject
                } else explore
                debugList(root, rules, requestValue(parts[1], root, mapOf("page" to 1, "source" to state, "book" to book) + bindings, origin, runtimeState), "发现", parts[1], state, cacheFetch, origin, bindings, book, jsLibNote, runtimeState)
            }
            entry.startsWith("http://") || entry.startsWith("https://") -> debugInfo(root, entry, state, cacheFetch, origin, bindings, book, jsLibNote, runtimeState)
            else -> {
                val search = root.text("searchUrl").orEmpty()
                require(search.isNotBlank()) { "书源没有 searchUrl" }
                val value = requestValue(search, root, mapOf("key" to entry, "page" to 1, "source" to state, "book" to book) + bindings, origin, runtimeState)
                debugList(root, root.getAsJsonObject("ruleSearch"), value, "搜索", entry, state, cacheFetch, origin, bindings, book, jsLibNote, runtimeState)
            }
        }
        return@withContext enrichReport(report, jsLogLines + runtimeState.jsLibDiagnostics, cacheProbe)
    }

    /**
     * 远程 jsLib 的受限下载：与规则请求同一 HttpFetcher（大小/超时/取消/日志口径一致），
     * 只放行 http(s)、拒绝内嵌凭据，正文上限 [ReaderRequestTemplate.MAX_JS_LIB_BYTES]。
     * 失败由 [ReaderRequestTemplate.loadJsLib] 包装成 environment 异常。
     */
    private fun fetchJsLibSource(url: String, origin: HttpOrigin?): String {
        val parsed = url.toHttpUrlOrNull()
            ?: throw ReaderRuntimeEnvironmentException("jsLib 远程库 URL 无法解析：${ReaderRequestTemplate.redactUrl(url)}")
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) {
            throw ReaderRuntimeEnvironmentException("jsLib 远程库 URL 不允许内嵌用户名/密码：${ReaderRequestTemplate.redactUrl(url)}")
                .withCapability("remote_js_lib")
        }
        val result = fetcher.fetch(
            HttpFetcher.FetchRequest(
                url = url,
                method = "GET",
                timeoutSec = JS_LIB_TIMEOUT_SEC,
                maxBodyBytes = ReaderRequestTemplate.MAX_JS_LIB_BYTES.toLong(),
                origin = origin?.copy(originKind = "js_lib"),
            ),
        )
        if (result.code !in 200..299) {
            throw ReaderRuntimeEnvironmentException(
                "jsLib 远程库 HTTP ${result.code}：${ReaderRequestTemplate.redactUrl(url)}",
            ).withCapability("remote_js_lib")
        }
        return result.body
    }

    /** 把 jsLogs/cacheSnapshot/recentCachePuts 附到报告上（null 字段 = 无记录，JSON 不输出旧字段之外的噪音）。 */
    private fun enrichReport(report: LegadoRuntime.DebugReport, jsLogLines: List<String>, probe: SnapshottingCache): LegadoRuntime.DebugReport {
        val puts = probe.recentPuts()
        return report.copy(
            jsLogs = jsLogLines.takeIf { it.isNotEmpty() }?.toList(),
            cacheSnapshot = probe.memorySnapshot().takeIf { it.isNotEmpty() },
            recentCachePuts = puts.takeIf { it.isNotEmpty() },
        )
    }

    override suspend fun evaluate(js: String, baseUrl: String, previous: Any?) = withContext(Dispatchers.IO) {
        rhino.evaluate(js, baseUrl, previous)
    }

    override suspend fun evaluate(js: String, baseUrl: String, previous: Any?, origin: HttpOrigin?) = withContext(Dispatchers.IO) {
        rhino.evaluate(js, baseUrl, previous, origin = origin)
    }

    override suspend fun evaluate(
        js: String,
        baseUrl: String,
        previous: Any?,
        origin: HttpOrigin?,
        jsLib: String?,
    ): RhinoEvaluator.Result = withContext(Dispatchers.IO) {
        val rawLib = jsLib?.takeIf { it.isNotBlank() }
        if (rawLib == null) {
            return@withContext rhino.evaluate(js, baseUrl, previous, origin = origin)
        }
        val spec = ReaderRequestTemplate.parseJsLibSpec(rawLib)
        val loaded = if (spec.remoteUrls.isEmpty()) {
            ReaderRequestTemplate.JsLibLoadResult(spec.inlineParts, emptyList())
        } else {
            ReaderRequestTemplate.loadJsLib(
                raw = rawLib,
                sourceUrl = baseUrl,
                fetcher = { url -> fetchJsLibSource(url, origin) },
            )
        }
        val joined = loaded.inlineSources.joinToString("\n")
        val bindings = if (joined.isNotBlank()) mapOf<String, Any?>(RhinoEvaluator.BINDING_JSLIB to { joined }) else emptyMap()
        rhino.evaluate(js, baseUrl, previous, bindings = bindings, origin = origin)
    }

    override fun validate(sourceJson: String) = validator.validate(sourceJson)

    private suspend fun debugInfo(root: JsonObject, value: String, state: MutableMap<String, String>, cacheFetch: (suspend (HttpFetcher.FetchRequest) -> HttpFetcher.FetchResult)?, origin: HttpOrigin?, jsLibBindings: Map<String, Any?> = emptyMap(), book: BookJsApi = BookJsApi(), jsLibNote: String? = null, runtimeState: ReaderRuntimeState? = null): LegadoRuntime.DebugReport {
        val jsNotes = mutableListOf<String>()
        val response = fetchValue(value, root.text("bookSourceUrl").orEmpty(), sourceHeaders(root, runtimeState), cacheFetch, origin, jsLibBindings, cookieJar(jsLibBindings), root.text("loginCheckJs"), jsNotes::add)
        val rules = root.getAsJsonObject("ruleBookInfo") ?: JsonObject()
        val fieldErrors = mutableListOf<String>()
        // 官方详情阶段：book.bookUrl 指向详情页地址；逐字段抽取后写回 book，
        // 后续字段的 JS 规则可以直接用 book.name/book.coverUrl 等已抽出的值。
        book.bookUrl = response.finalUrl
        book.origin = root.text("bookSourceUrl").orEmpty().ifBlank { book.origin }
        book.originName = root.text("bookSourceName").orEmpty().ifBlank { book.originName }
        // 详情阶段变量层：上游 put 走 chapter→book→ruleData→source，详情没有 chapter，落在 book。
        runtimeState?.apply {
            beginItem()
            writeLayer = ReaderRuntimeState.Layer.BOOK
            bookName = book.name
        }
        val bindings = mapOf("source" to state, "book" to book, "fromBookInfo" to true) + jsLibBindings
        val fields = linkedMapOf<String, String?>()
        listOf("name", "author", "kind", "wordCount", "lastChapter", "intro", "coverUrl", "tocUrl").forEach { field ->
            fields[field] = extract(response.body, rules.text(field), response.finalUrl, bindings, origin = origin, field = "ruleBookInfo.$field", fieldErrors = fieldErrors)
                ?.let { resolveIfUrl(response.finalUrl, field, it) }
            when (field) {
                "name" -> book.name = fields[field].orEmpty()
                "author" -> book.author = fields[field].orEmpty()
                "kind" -> book.kind = fields[field].orEmpty()
                "intro" -> book.intro = fields[field].orEmpty()
                "coverUrl" -> book.coverUrl = fields[field].orEmpty()
                "tocUrl" -> book.tocUrl = fields[field].orEmpty()
                "lastChapter" -> book.latestChapterTitle = fields[field].orEmpty()
                else -> {}
            }
            if (field == "name") runtimeState?.bookName = book.name
        }
        // 官方 BookInfo.analyzeBookInfo：tocUrl 规则取空时 book.tocUrl = baseUrl（详情页 URL）。
        // 工坊更严：只在源未配置 tocUrl 规则、存在 ruleToc.chapterList、详情 HTTP 2xx 时回填；
        // 显式 tocUrl 规则取空仍保持空（详情证据 !ok，auto 不推进目录）。404 不回填，空书名仍由证据层判失败。
        if (fields["tocUrl"].isNullOrBlank()
            && rules.text("tocUrl").isNullOrBlank()
            && !root.getAsJsonObject("ruleToc")?.text("chapterList").isNullOrBlank()
            && response.code in 200..299
        ) {
            val fallback = response.finalUrl.ifBlank { value }
            fields["tocUrl"] = fallback
            book.tocUrl = fallback
        }
        return LegadoRuntime.DebugReport("详情", value, listOf("HTTP ${response.code} ${response.finalUrl}", "页面 ${response.body.length} 字符") + listOfNotNull(jsLibNote) + jsNotes + fieldErrors + fields.map { "${it.key}: ${it.value.orEmpty()}" }, fields, fieldErrors = fieldErrors.takeIf { it.isNotEmpty() })
    }

    private suspend fun debugToc(root: JsonObject, value: String, state: MutableMap<String, String>, cacheFetch: (suspend (HttpFetcher.FetchRequest) -> HttpFetcher.FetchResult)?, origin: HttpOrigin?, jsLibBindings: Map<String, Any?> = emptyMap(), book: BookJsApi = BookJsApi(), jsLibNote: String? = null, runtimeState: ReaderRuntimeState? = null): LegadoRuntime.DebugReport {
        val rules = root.getAsJsonObject("ruleToc") ?: error("缺少 ruleToc")
        val fieldErrors = mutableListOf<String>()
        val listRule = rules.text("chapterList").orEmpty()
        val chapters = mutableListOf<Map<String, Any>>()
        val lines = mutableListOf<String>()
        val jsNotes = mutableListOf<String>()
        val visited = hashSetOf<String>()
        var fetched = 0
        var hitLimit = false

        // 官方 BookChapterList：getStringList(isUrl=true) 得到 URL 列表；
        // 0 条结束，1 条链式跟 next（二级页继续取 nextTocUrl），2+ 条一层展开且二级页 getNextUrl=false。
        // 禁止 extract() 把 option@value 拼成一个超长 URL（会 400）。
        suspend fun parsePage(target: String, collectNext: Boolean): List<String> {
            if (fetched >= MAX_TOC_PAGES) return emptyList()
            if (!visited.add(target)) return emptyList()
            fetched++
            val response = fetchValue(target, root.text("bookSourceUrl").orEmpty(), sourceHeaders(root, runtimeState), cacheFetch, origin, jsLibBindings, cookieJar(jsLibBindings), root.text("loginCheckJs"), jsNotes::add)
            if (fetched == 1) book.tocUrl = response.finalUrl
            visited.add(response.finalUrl)
            val pageBindings = mapOf("source" to state, "book" to book, "page" to fetched) + jsLibBindings
            val elements = extractElements(response.body, listRule, response.finalUrl, pageBindings, origin)
            elements.forEach { html ->
                val index = chapters.size
                val chapter = ChapterJsApi().apply {
                    this.index = index
                    this.bookUrl = book.bookUrl
                    this.baseUrl = response.finalUrl
                }
                // 目录阶段变量层：上游 put 落在 chapter（有 chapter 时 chapter 优先）
                runtimeState?.apply {
                    beginItem()
                    writeLayer = ReaderRuntimeState.Layer.CHAPTER
                    this.bookName = book.name
                    chapterTitle = null
                }
                val bindings = pageBindings + ("chapter" to chapter)
                val name = extract(html, rules.text("chapterName"), response.finalUrl, bindings, origin = origin, field = "ruleToc.chapterName", fieldErrors = fieldErrors).orEmpty()
                val chapterUrl = extract(html, rules.text("chapterUrl"), response.finalUrl, bindings, origin = origin, field = "ruleToc.chapterUrl", fieldErrors = fieldErrors).orEmpty()
                val isVolume = SourceCheckEvidence.legadoIsTrue(
                    extract(html, rules.text("isVolume"), response.finalUrl, bindings, origin = origin, field = "ruleToc.isVolume", fieldErrors = fieldErrors),
                )
                chapter.title = name
                runtimeState?.chapterTitle = name
                // 官方空 href：卷名改写成 title+index，非卷名回退 baseUrl。沙箱不合成，避免把卷名伪造成可抓正文的 URL。
                chapter.url = resolve(response.finalUrl, chapterUrl)
                chapters += mapOf("index" to index, "name" to name, "url" to chapter.url, "isVolume" to isVolume)
            }
            lines += "目录第${fetched}页 HTTP ${response.code}，${elements.size} 条"
            if (!collectNext) return emptyList()
            val nextRule = rules.text("nextTocUrl")?.takeIf { it.isNotBlank() } ?: return emptyList()
            return extractUrlList(response.body, nextRule, response.finalUrl, pageBindings, origin, jsNotes, emptyNote = "nextTocUrl <empty> (skipped)")
                .filter { it !in visited }
        }

        val firstNext = parsePage(value, collectNext = true)
        when {
            firstNext.size <= 1 -> {
                var current = firstNext.firstOrNull()
                while (current != null) {
                    if (fetched >= MAX_TOC_PAGES) { hitLimit = true; break }
                    val more = parsePage(current, collectNext = true)
                    current = more.firstOrNull()
                }
            }
            else -> {
                lines += "nextTocUrl 返回 ${firstNext.size} 个 URL，按官方一层展开（二级页不再取 nextTocUrl）"
                for (url in firstNext) {
                    if (fetched >= MAX_TOC_PAGES) { hitLimit = true; break }
                    parsePage(url, collectNext = false)
                }
            }
        }
        val unique = dedupeChaptersByUrl(chapters)
        if (unique.size < chapters.size) {
            lines += "目录按非空章节 URL 去重 ${chapters.size} → ${unique.size}（首页与分页别名同章只计一次；不用章名当身份）"
        }
        if (hitLimit) lines += "目录分页达到上限 ${MAX_TOC_PAGES} 页"
        val endReason = if (hitLimit) "page_limit" else "complete"
        val tocDiagnostics = mapOf(
            "endReason" to endReason,
            "pagesFetched" to fetched,
            "maxPages" to MAX_TOC_PAGES,
            "truncated" to hitLimit,
        )
        return LegadoRuntime.DebugReport(
            "目录", value,
            lines + "目录总数 ${unique.size}" + jsNotes + fieldErrors + unique.take(3).map { "${it["name"]} -> ${it["url"]}" },
            mapOf(
                "totalChapters" to unique.size,
                "chapters" to unique.take(20),
                "tocDiagnostics" to tocDiagnostics,
            ),
            fieldErrors = fieldErrors.takeIf { it.isNotEmpty() },
        )
    }

    /**
     * 阅读 `BookChapterList` 收集后用 `LinkedHashSet<BookChapter>` 去重（官方约 129 行；index 在去重之后才重排）。
     * 本仓库没有 `BookChapter.kt`，官方 equals/hashCode 未核实；沙箱不得声称目录总数与阅读完全一致。
     * 沙箱没有完整实体：对**非空**、已经 resolve 的章节 URL 做有界近似去重，保留先出现的。
     * 空 URL 不参与折叠（卷名/无链接项官方会改写成 title+index 或 baseUrl，沙箱不合成，避免误删）。
     * 章名从不作为身份——同名不同 URL 的分卷章节都会保留。
     */
    private fun dedupeChaptersByUrl(chapters: List<Map<String, Any>>): List<Map<String, Any>> {
        val seen = HashSet<String>()
        val unique = ArrayList<Map<String, Any>>(chapters.size)
        for (chapter in chapters) {
            val url = chapter["url"]?.toString().orEmpty()
            if (url.isNotBlank() && !seen.add(url)) continue
            unique += chapter
        }
        return unique.mapIndexed { index, chapter ->
            mapOf(
                "index" to index,
                "name" to chapter["name"]?.toString().orEmpty(),
                "url" to chapter["url"]?.toString().orEmpty(),
                "isVolume" to SourceCheckEvidence.legadoIsTrue(chapter["isVolume"]),
            )
        }
    }

    private suspend fun debugContent(root: JsonObject, value: String, state: MutableMap<String, String>, cacheFetch: (suspend (HttpFetcher.FetchRequest) -> HttpFetcher.FetchResult)?, origin: HttpOrigin?, jsLibBindings: Map<String, Any?> = emptyMap(), book: BookJsApi = BookJsApi(), jsLibNote: String? = null, runtimeState: ReaderRuntimeState? = null): LegadoRuntime.DebugReport {
        val rules = root.getAsJsonObject("ruleContent") ?: error("缺少 ruleContent")
        val fieldErrors = mutableListOf<String>()
        val contentRule = rules.text("content").orEmpty()
        val pages = mutableListOf<String>()
        val lines = mutableListOf<String>()
        val jsNotes = mutableListOf<String>()
        var current: String? = value
        val visited = hashSetOf<String>()
        var endReason = "complete"
        val pageDiags = mutableListOf<Map<String, Any?>>()
        // 官方 chapter 对象：--章节目录入口时 chapter.url 即目标章节地址；bookUrl 共享本次 debug 的 book
        val chapter = ChapterJsApi().apply {
            url = value
            bookUrl = book.bookUrl
            baseUrl = value
        }
        lines += "该通道无下一章上下文（mNextChapterUrl 为空），分页可能越界；已限制最多 ${MAX_CONTENT_PAGES} 页"
        // 正文阶段变量层：上游 put 落在 chapter（正文有 chapter）
        runtimeState?.apply {
            beginItem()
            writeLayer = ReaderRuntimeState.Layer.CHAPTER
            this.bookName = book.name
        }
        for (page in 0 until MAX_CONTENT_PAGES) {
            val target = current ?: break
            if (!visited.add(target)) { endReason = "cycle"; break }
            val response = fetchValue(target, root.text("bookSourceUrl").orEmpty(), sourceHeaders(root, runtimeState), cacheFetch, origin, jsLibBindings, cookieJar(jsLibBindings), root.text("loginCheckJs"), jsNotes::add) { rawCode, reportedCode, transport, cacheUsed ->
                pageDiags += mapOf("page" to page + 1, "httpStatus" to rawCode, "reportedStatus" to reportedCode, "transport" to transport, "cacheUsed" to cacheUsed)
            }
            val bindings = mapOf("source" to state, "book" to book, "chapter" to chapter, "title" to "", "nextChapterUrl" to "") + jsLibBindings
            val rawContent = extract(response.body, contentRule, response.finalUrl, bindings, unescape = false, origin = origin, field = "ruleContent.content", fieldErrors = fieldErrors).orEmpty()
            val plain = ContentPlainText.formatKeepImg(rawContent, response.finalUrl, trimLines = false)
            pages += plain
            lines += "第${page + 1}页 HTTP ${response.code}，正文 ${plain.length} 字符（replaceRegex 前已 formatKeepImg+逐行 trim）"
            val nextRule = rules.text("nextContentUrl")
            val nextUrls = nextRule?.takeIf { it.isNotBlank() }
                ?.let { extractUrlList(response.body, it, response.finalUrl, bindings, origin, jsNotes, emptyNote = "nextContentUrl <empty> (skipped)") }
                .orEmpty()
            if (nextUrls.size > 1) {
                lines += "nextContentUrl 返回 ${nextUrls.size} 个 URL，官方会并发抓取整表；本通道只串行跟第 1 个"
            }
            val nextUrl = nextUrls.firstOrNull()
            // 自链接（下一页规则指回当前页）不提前丢弃：交给下一轮 visited 判定，
            // 由 endReason=cycle 说明「规则指回本页」；提前过滤会让报告变成 complete，
            // 把书源的分页规则错误伪装成「正常读完」。
            current = if (nextUrl != null && ContentPagination.isNextChapter(target, nextUrl, nextRule.orEmpty())) {
                lines += "已忽略 nextContentUrl：指向下一章而不是下一页"
                endReason = "next_chapter"
                null
            } else nextUrl
        }
        // visited 命中即 break，此时 current 仍指向该地址：只要不是「抓满上限」，
        // 结束原因就是 cycle（自链接 / 环形分页），不是 complete。
        if (endReason == "complete" && current != null && pages.size < MAX_CONTENT_PAGES) {
            endReason = "cycle"
            lines += "nextContentUrl 指回已抓取过的地址（${current.take(120)}），停止翻页"
        }
        if (pages.size == MAX_CONTENT_PAGES && current != null) endReason = "page_limit"
        val merged = pages.joinToString("\n")
        val replaceRule = rules.text("replaceRegex")
        val cleaned = if (replaceRule.isNullOrBlank()) merged else extract(merged.lineSequence().joinToString("\n") { it.trim() }, replaceRule, value, mapOf("source" to state, "book" to book, "chapter" to chapter) + jsLibBindings, unescape = true, origin = origin) ?: ""
        if (!replaceRule.isNullOrBlank()) {
            lines += "合并后 ${merged.length} 字符，全文 replaceRegex 后 ${cleaned.length} 字符（官方：HtmlFormatter.formatKeepImg + 逐行 trim 之后、多页合并之后才清洗，不是 HTML、不是逐页）"
        } else {
            lines += "合并正文 ${merged.length} 字符"
        }
        // 正文一眼可核对的一帧：字数 + 前 50 字预览（报告 contentLength/contentPreview 同值给 MCP 端读）
        val preview = cleaned.take(50)
        lines += "正文字数: ${cleaned.length}，预览: ${preview.replace("\n", "\\n")}${if (cleaned.length > 50) "…" else ""}"
        // 输出裁剪：正文只保留前 4000 字符供核对，replaceRegex 前样本保留 800 字符；全量以 contentTotalChars/mergedTotalChars 标注
        return LegadoRuntime.DebugReport("正文", value, listOfNotNull(jsLibNote) + lines + "合并正文 ${cleaned.length} 字符" + jsNotes + fieldErrors, mapOf(
            "pages" to pages.size, "content" to cleaned.take(4000), "contentTotalChars" to cleaned.length,
            "mergedBeforeReplace" to merged.take(800), "mergedTotalChars" to merged.length,
            "replaceRegexAppliedTo" to "plain_text_after_formatKeepImg_and_line_trim",
            "contentDiagnostics" to mapOf("endReason" to endReason, "pages" to pageDiags.toList()),
        ), contentLength = cleaned.length, contentPreview = preview, fieldErrors = fieldErrors.takeIf { it.isNotEmpty() })
    }

    private suspend fun debugList(root: JsonObject, rules: JsonObject?, requestValue: String, type: String, entry: String, state: MutableMap<String, String>, cacheFetch: (suspend (HttpFetcher.FetchRequest) -> HttpFetcher.FetchResult)?, origin: HttpOrigin?, jsLibBindings: Map<String, Any?> = emptyMap(), book: BookJsApi = BookJsApi(), jsLibNote: String? = null, runtimeState: ReaderRuntimeState? = null): LegadoRuntime.DebugReport {
        requireNotNull(rules) { "缺少 ${if (type == "搜索") "ruleSearch" else "ruleExplore"}" }
        val ruleKey = if (type == "搜索" || rules === root.get("ruleSearch")) "ruleSearch" else "ruleExplore"
        val fieldErrors = mutableListOf<String>()
        val jsNotes = mutableListOf<String>()
        val response = fetchValue(requestValue, root.text("bookSourceUrl").orEmpty(), sourceHeaders(root, runtimeState), cacheFetch, origin, jsLibBindings, cookieJar(jsLibBindings), root.text("loginCheckJs"), jsNotes::add)
        val listRule = rules.text("bookList").orEmpty()
        val elements = extractElements(response.body, listRule, response.finalUrl, mapOf("source" to state, "book" to book) + jsLibBindings, origin)
        val books = elements.take(200).map { html ->
            // 官方搜索/列表阶段：每条结果是独立 book（setRuleData 把当前条目挂到规则上下文），
            // 逐字段抽取后写回该条目 book，后续字段规则可见已抽出的 name 等值
            val itemBook = BookJsApi().apply {
                this.origin = book.origin
                this.originName = book.originName
                this.type = book.type
            }
            // 条目级变量层：清空上一条目的变量，source 级保留（上游 setRuleData 换 ruleData 实例）
            runtimeState?.apply {
                beginItem()
                writeLayer = ReaderRuntimeState.Layer.BOOK
            }
            // 上游 AnalyzeRule.get("bookName") → book.name：条目字段按官方顺序（name 在最前）
            // 抽出来后写回 book，后续字段的 java.get('bookName') 才能读到本条书名。
            // 旧实现只有在 runtimeState 非空时才写 bookName；独立调用 debugList 时该键恒为空。
            val bindings = mapOf("source" to state, "book" to itemBook) + jsLibBindings
            linkedMapOf(
                "name" to extract(html, rules.text("name"), response.finalUrl, bindings, origin = origin, field = "$ruleKey.name", fieldErrors = fieldErrors).orEmpty().also { itemBook.name = it; runtimeState?.bookName = it },
                "author" to extract(html, rules.text("author"), response.finalUrl, bindings, origin = origin, field = "$ruleKey.author", fieldErrors = fieldErrors).orEmpty().also { itemBook.author = it },
                "bookUrl" to resolve(response.finalUrl, extract(html, rules.text("bookUrl"), response.finalUrl, bindings, origin = origin, field = "$ruleKey.bookUrl", fieldErrors = fieldErrors).orEmpty()).also { itemBook.bookUrl = it },
                "coverUrl" to resolve(response.finalUrl, extract(html, rules.text("coverUrl"), response.finalUrl, bindings, origin = origin, field = "$ruleKey.coverUrl", fieldErrors = fieldErrors).orEmpty()).also { itemBook.coverUrl = it },
                "intro" to extract(html, rules.text("intro"), response.finalUrl, bindings, origin = origin, field = "$ruleKey.intro", fieldErrors = fieldErrors).orEmpty().take(120).also { itemBook.intro = it },
                "kind" to extract(html, rules.text("kind"), response.finalUrl, bindings, origin = origin, field = "$ruleKey.kind", fieldErrors = fieldErrors).orEmpty().also { itemBook.kind = it },
                "lastChapter" to extract(html, rules.text("lastChapter"), response.finalUrl, bindings, origin = origin, field = "$ruleKey.lastChapter", fieldErrors = fieldErrors).orEmpty().also { itemBook.latestChapterTitle = it },
            )
        }
        // 输出裁剪：列表只内联前 10 条（总数放 lines），避免大响应挤爆上下文
        val trimmed = books.take(10)
        val challengeLine = siteChallengeLine(response.headers, response.body)
        val rateLimitLine = if (books.isEmpty()) {
            com.mina.legadostudio.domain.SourceCheckEvidence.siteRateLimitSnippet(response.body, response.code)
                ?.let { "${com.mina.legadostudio.domain.SourceCheckEvidence.SITE_RATE_LIMIT_LINE}$it" }
        } else null
        return LegadoRuntime.DebugReport(type, entry,
            listOf("HTTP ${response.code} ${response.finalUrl}", "列表 ${books.size} 条（内联前 ${trimmed.size} 条）") + listOfNotNull(challengeLine, rateLimitLine, jsLibNote) + jsNotes + fieldErrors + trimmed.take(3).map { "${it["name"]} / ${it["author"]}" },
            trimmed, fieldErrors = fieldErrors.takeIf { it.isNotEmpty() })
    }

    private suspend fun fetchValue(
        value: String,
        base: String,
        sourceHeaders: Map<String, String> = emptyMap(),
        cacheFetch: (suspend (HttpFetcher.FetchRequest) -> HttpFetcher.FetchResult)? = null,
        origin: HttpOrigin? = null,
        jsLibBindings: Map<String, Any?> = emptyMap(),
        useCookieJar: Boolean = true,
        /** 书源级 loginCheckJs：与真机 AnalyzeUrl 一致，每个响应拿到后、bodyJs 之前执行。纯 JS 不带 @js: 前缀。 */
        loginCheckJs: String? = null,
        /** JS 内日志（java.log/toast/桩提示）汇出处；null = 丢弃。 */
        jsLog: ((String) -> Unit)? = null,
        observer: ((rawCode: Int?, reportedCode: Int?, transport: String, cacheUsed: Boolean?) -> Unit)? = null,
    ): HttpFetcher.FetchResult {
        val original = LegadoUrlOptions.parse(value)
        val headers = sourceHeaders + original.headers
        val rawBody = original.body
        val shouldEncodeForm = original.method.equals("POST", true) && rawBody != null &&
            headers.keys.none { it.equals("Content-Type", true) } &&
            !LegadoRuleEngine.isJsonContent(rawBody) && !rawBody.trimStart().startsWith("<")
        val parsed = if (shouldEncodeForm) original.copy(body = ReaderRequestTemplate.encodeFormBody(rawBody!!, original.charset)) else original
        val absolute = resolve(base, parsed.url)
        // 规则内逐事务来源：锚点优先取书源自身 bookSourceUrl，其次显式 origin
        val requestOrigin = (origin ?: HttpOrigin())
            .let { o -> o.copy(sourceAnchor = o.sourceAnchor ?: base.takeIf { it.isNotBlank() }) }
        var response = if (parsed.webView || domainModes?.requiresWebView(absolute) == true) {
            val loader = webViewLoader ?: error("当前测试环境没有 WebView Loader")
            val loaded = loader.load(absolute, parsed.webJs, parsed.webViewDelayTime) { m, reqUrl, headers ->
                // WebView 子资源请求（shouldInterceptRequest 观测，statusCode=0）；异步写不阻塞拦截线程
                httpLogs?.recordAsync(HttpLogRecorder.Draft(method = m, url = reqUrl, statusCode = 0, requestHeaders = headers,
                    sourceAnchor = requestOrigin.sourceAnchor, contextId = requestOrigin.contextId, originKind = "webview_resource"))
            }
            observer?.invoke(null, null, "webview", false)
            httpLogs?.record(HttpLogRecorder.Draft(method = "WEBVIEW", url = absolute, finalUrl = loaded.finalUrl, statusCode = 200, durationMs = loaded.elapsedMs, requestHeaders = sourceHeaders + parsed.headers, responseBody = loaded.html, sourceAnchor = requestOrigin.sourceAnchor, contextId = requestOrigin.contextId, originKind = requestOrigin.originKind ?: "webview"))
            if (fetcher.looksLikeVerification(403, loaded.finalUrl, loaded.html)) {
                throw com.mina.legadostudio.verification.VerificationRequiredException(
                    loaded.finalUrl, loaded.finalUrl.toHttpUrlOrNull()?.host.orEmpty(), viaWebView = true,
                    marker = fetcher.verificationMarker(403, loaded.finalUrl, loaded.html) ?: "webview", code = 200,
                )
            }
            // WebView 渲染后仍是挑战页 = 挑战未放行，给出结构化提示而不是把挑战页交给规则解析
            fetcher.requireNoJsChallenge(HttpFetcher.FetchResult(200, loaded.finalUrl, emptyMap(), loaded.html, loaded.elapsedMs))
        } else {
            val request = HttpFetcher.FetchRequest(absolute, parsed.method, sourceHeaders + parsed.headers, parsed.body, parsed.charset, maxBodyBytes = MAX_BODY_BYTES, origin = requestOrigin, useCookieJar = useCookieJar)
            // 200 JS 挑战页必须有结构化提示：cacheFetch 或直接抓取都不许把挑战页当业务数据交给规则解析
            val result = cacheFetch?.invoke(request)
                ?: fetchAbsolute(absolute, parsed.method, sourceHeaders + parsed.headers, parsed.body, parsed.charset, requestOrigin, useCookieJar)
            // cacheFetch 返回值不透明（可能内部 miss 后走 HTTP/WebView）：只记调用方可见的 reportedCode，不猜 raw/命中
            if (cacheFetch != null) observer?.invoke(null, result.code, "cache_fetch", null)
            else observer?.invoke(result.code, result.code, "http", false)
            fetcher.requireNoJsChallenge(result)
        }
        // 上游顺序（SANDBOX_REVIEW_NOTES 第 2 条）：bodyJs 在 AnalyzeUrl.getStrResponseAwait 内
        // （548-551，响应一拿到就执行），loginCheckJs 在 WebBook 各阶段外层（77-82 等）。
        // 因此必须先 bodyJs 再 loginCheckJs；旧实现顺序相反，loginCheckJs 看到的是未改写的正文。
        parsed.bodyJs?.takeIf { it.isNotBlank() }?.let { js ->
            val transformed = rhino.evaluate(js, response.finalUrl, response.body, jsLibBindings, origin = requestOrigin)
            transformed.value?.let { response = response.copy(body = it) }
            transformed.logs.forEach { jsLog?.invoke("bodyJs: $it") }
        }
        // 对齐真机 AnalyzeUrl：拿到响应后执行书源 loginCheckJs（纯 JS，result 为响应对象），
        // JS 可改写/接管响应；返回值按 StrResponse 语义接管（字符串替换 body，对象取 body()/headers()）。
        loginCheckJs?.takeIf { it.isNotBlank() }?.let { js ->
            response = applyLoginCheckJs(js, response, jsLibBindings, requestOrigin, jsLog)
        }
        return response
    }

    /**
     * 执行 loginCheckJs 并把返回值落到 FetchResult：
     * - 返回 null/undefined/原响应本身 → 响应不变（真机不改动时同样原样返回）
     * - 返回字符串 → 替换 body
     * - 返回响应对象（StudioJsResponse 或 {body, headers} 形 Map/JS 对象）→ 取 body()/headers() 替换
     * JS 抛错直接上浮（与真机 evalJS 失败中断该请求一致）。
     */
    private fun applyLoginCheckJs(
        js: String,
        response: HttpFetcher.FetchResult,
        jsLibBindings: Map<String, Any?>,
        origin: HttpOrigin?,
        jsLog: ((String) -> Unit)?,
    ): HttpFetcher.FetchResult {
        // result 绑定为 StudioJsResponse（body()/headers()/code()/url() 与真机 StrResponse 同名可调用）
        val jsResponse = StudioJsResponse(response.code, response.finalUrl, response.body, response.headers, response.elapsedMs, response.rawBytes)
        val raw = rhino.evaluateRaw(js, response.finalUrl, jsResponse, jsLibBindings, origin = origin)
        raw.logs.forEach { jsLog?.invoke("loginCheckJs: $it") }
        return when (val v = com.script.rhino.RhinoScriptEngine.unwrapReturnValue(raw.value)) {
            null -> response
            is String -> response.copy(body = v)
            is StudioJsResponse -> response.copy(body = v.body(), headers = v.headers())
            is Map<*, *> -> {
                val body = (v["body"] ?: v["content"])?.toString()
                @Suppress("UNCHECKED_CAST")
                val headers = (v["headers"] as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value.toString() }
                response.copy(body = body ?: response.body, headers = headers ?: response.headers)
            }
            is org.htmlunit.corejs.javascript.NativeObject -> {
                val body = org.htmlunit.corejs.javascript.ScriptableObject.getProperty(v, "body")
                    .takeIf { it != org.htmlunit.corejs.javascript.Scriptable.NOT_FOUND }?.toString()
                response.copy(body = body ?: response.body)
            }
            else -> response
        }
    }

    private fun fetchAbsolute(url: String, method: String, headers: Map<String, String>, body: String?, charset: String?, origin: HttpOrigin? = null, useCookieJar: Boolean = true): HttpFetcher.FetchResult =
        fetcher.fetch(HttpFetcher.FetchRequest(url, method, headers, body, charset, maxBodyBytes = MAX_BODY_BYTES, origin = origin, useCookieJar = useCookieJar))

    /** bindings 里的书源级 Cookie jar 开关（缺省 true）；false = 仅对自动 jar 禁用，显式用户 cookie 语义不动。 */
    private fun cookieJar(bindings: Map<String, Any?>): Boolean = bindings[RhinoEvaluator.BINDING_USE_COOKIE_JAR] as? Boolean ?: true

    /**
     * URL 模板求值，严格按上游 `AnalyzeUrl.initUrl` 175-183 的顺序：
     * `analyzeJs`（`@js:`/`<js>` 段 + `@result` 拼接）→ `replaceKeyPageJs`（先 `{{表达式}}` 再 `<a,b,c>`）
     * → `analyzeUrl`（切 `,{` 选项、绝对化、`option.js`、query 编码）。
     *
     * - `option.js` 的 `baseUrl` 是站点根（上游 analyzeUrl 里已归一），`result` 是完整 URL；
     * - `key` 的编码交给 query 编码阶段（RFC3986，已编码片段不二次编码），不再在模板里预编码；
     * - 返回 `url,{option}` 形态，选项原文原样透传给 [fetchValue] 解析。
     */
    private fun requestValue(template: String, root: JsonObject, bindings: Map<String, Any?>, origin: HttpOrigin? = null, runtimeState: ReaderRuntimeState? = null): String {
        val sourceUrl = root.text("bookSourceUrl").orEmpty()
        val page = (bindings["page"] as? Number)?.toInt() ?: bindings["page"]?.toString()?.toIntOrNull()
        val evalJs: (String, Any?) -> Any? = { script, result ->
            rhino.evaluateRaw(script, sourceUrl, result, bindings, origin = origin).value
        }
        // 上游 initUrl 175-183 的顺序只走一遍（analyzeJs → replaceKeyPageJs → 切选项），
        // 选项原文要原样透传给 fetchValue，所以这里先算一次模板结果再交给 resolveUrlWithOptionScope。
        val afterJs = ReaderRequestTemplate.analyzeJs(template, evalJs)
        val afterTemplates = ReaderRequestTemplate.replaceTemplates(afterJs, page, evalJs)
        val split = ReaderRequestTemplate.splitUrlOption(afterTemplates)
        // 上游 292-296：option.js 在 URL 绝对化之后执行；其作用域里 baseUrl = 站点根（带尾斜杠），
        // result = 完整 url。baseUrl 必须真的进 JS 绑定（旧实现只算了 siteBase 变量却没注入，
        // 规则里 `baseUrl + '/x'` 直接 ReferenceError）。
        val resolved = ReaderRequestTemplate.resolveUrlFromSplit(
            split = split,
            sourceUrl = sourceUrl,
            evalOptionJs = { script, siteBase, absolute ->
                rhino.evaluateRaw(
                    script,
                    siteBase,
                    absolute,
                    bindings + mapOf("baseUrl" to siteBase),
                    origin = origin,
                ).value
            },
        )
        return if (split.optionText == null) resolved else "$resolved,${split.optionText}"
    }

    private fun toElementHtml(value: Any?): List<String> = when (value) {
        null -> emptyList()
        is org.jsoup.nodes.Element -> listOf(value.outerHtml())
        is org.jsoup.select.Elements -> value.map { it.outerHtml() }
        is org.htmlunit.corejs.javascript.NativeArray -> (0 until value.length.toInt()).flatMap { index ->
            toElementHtml(com.script.rhino.RhinoScriptEngine.unwrapReturnValue(value.get(index, value)))
        }
        is Iterable<*> -> value.mapNotNull { item -> when (item) { is org.jsoup.nodes.Element -> item.outerHtml(); is Map<*, *>, is List<*> -> LegadoRuleEngine.toJson(item); null -> null; else -> item.toString() } }
        is Array<*> -> value.mapNotNull { item -> when (item) { is org.jsoup.nodes.Element -> item.outerHtml(); null -> null; else -> item.toString() } }
        is String -> runCatching {
            val parsed = JsonParser.parseString(value)
            if (parsed.isJsonArray) parsed.asJsonArray.map { it.asString } else listOf(value)
        }.getOrElse { listOf(value) }
        else -> listOf(value.toString())
    }

    /**
     * 字段级取值。`field` 非空时（如 `ruleSearch.bookUrl`），规则解析异常带上字段名与规则原文
     * 写入 `fieldErrors`，不再只抛出无上下文的底层异常文本。
     *
     * 解析走 [ReaderRuleSession]（上游 AnalyzeRule 核）：`src` 是原始内容、`result` 是链中当前段，
     * `@put/@get/{{}}/$n/##替换` 与阅读端同一实现。
     */
    private fun extract(
        content: Any,
        rule: String?,
        baseUrl: String,
        bindings: Map<String, Any?> = emptyMap(),
        unescape: Boolean = true,
        origin: HttpOrigin? = null,
        field: String? = null,
        fieldErrors: MutableList<String>? = null,
    ): String? {
        if (rule.isNullOrBlank()) return null
        val onError: ((Exception) -> Unit)? =
            if (field != null && fieldErrors != null) { e -> recordFieldError(fieldErrors, field, rule, e) } else null
        val session = ruleSession(content, baseUrl, bindings, origin).also { it.onError = onError }
        return try {
            session.getString(rule, null, false, unescape).takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            if (field == null || e is kotlinx.coroutines.CancellationException || e is FieldRuleException) throw e
            throw FieldRuleException(fieldErrorText(field, rule, LegadoStringRule.Mode.Default, e), e)
        }
    }

    /**
     * 规则核会话：`java.*` 与规则链共用同一实例（上游 `bindings["java"] = this`）。
     *
     * - `src` = 本次内容（原始页面/条目 HTML），`result` = 链中当前段；
     * - `java.put/get` 走 [ReaderRuntimeState] 的 chapter→book→ruleData→source 层级；
     * - `java.getString/getStringList/getElement/getElements/setContent` 与规则链同一实现。
     */
    private fun ruleSession(
        content: Any,
        baseUrl: String,
        bindings: Map<String, Any?>,
        origin: HttpOrigin?,
    ): ReaderRuleSession {
        val localVariables = HashMap<String, String>()
        val state = bindings[RhinoEvaluator.BINDING_VARIABLES] as? ReaderRuntimeVariables
        // 延迟引用：evaluator 闭包需要把「同一个 context」传回 JS 求值，但 context 正在构造中。
        // 用局部 holder 在构造完成后回填，闭包只在真正求值 JS 时读它（那时已赋值）。
        lateinit var context: ReaderRuntimeContext
        context = ReaderRuntimeContext(
            content = content,
            baseUrl = baseUrl,
            engine = engine,
            evaluator = { script, result, src ->
                // 同一 context 必须传回 JS 求值（上游 `bindings["java"] = this`）：
                // 否则 RhinoEvaluator 会自建第二个 ReaderRuntimeContext，
                // java.getString/setContent 与规则链就不是同一份 content，回到「两个方言」。
                rhino.evaluateRaw(
                    script,
                    baseUrl,
                    result,
                    bindings + mapOf(
                        RhinoEvaluator.BINDING_SOURCE_CONTENT to src,
                        RhinoEvaluator.BINDING_RUNTIME_CONTEXT to context,
                    ),
                    origin = origin,
                ).value
            },
            variables = state ?: ReaderRuntimeVariables({ localVariables[it].orEmpty() }, { key, value -> localVariables[key] = value }),
            // 上游 AnalyzeRule.get 的 bookName/title 特殊键 → book.name / chapter.title。
            // 这两个 provider 必须接到当前阶段的 book/chapter 上，否则 java.get('bookName')
            // 在 debug 链路里恒为空（ReaderRuleSession.get 的 when 分支永远拿不到值）。
            // 读的是 bindings 里的同一个 BookJsApi/ChapterJsApi 实例，字段抽取写回后立即生效。
            bookName = {
                (bindings["book"] as? BookJsApi)?.name.takeIf { !it.isNullOrEmpty() }
                    ?: (bindings["book"] as? Map<*, *>)?.get("name")?.toString()?.takeIf { it.isNotEmpty() }
                    ?: state?.bookNameOrNull()
            },
            chapterTitle = {
                (bindings["chapter"] as? ChapterJsApi)?.title.takeIf { !it.isNullOrEmpty() }
                    ?: (bindings["chapter"] as? Map<*, *>)?.get("title")?.toString()?.takeIf { it.isNotEmpty() }
                    ?: state?.chapterTitleOrNull()
            },
        )
        return context.session
    }

    /**
     * 列表/元素抽取走规则核 `getElements`（上游 AnalyzeRule.getElements 453-502）：
     * 非列表结果返回空列表、regex capture 保留 typed List、JSON 元素保留 Map。
     */
    private fun extractElements(content: Any, rule: String, baseUrl: String, bindings: Map<String, Any?>, origin: HttpOrigin? = null): List<Any> {
        if (rule.isBlank()) return emptyList()
        val session = ruleSession(content, baseUrl, bindings, origin)
        return session.getElements(rule)
    }

    /** 字段规则执行失败：message 带字段名、规则类型与规则原文，原始异常放 cause。 */
    class FieldRuleException(message: String, cause: Throwable) : IllegalStateException(message, cause)

    private fun ruleKindLabel(rule: String, mode: LegadoStringRule.Mode): String = when (mode) {
        LegadoStringRule.Mode.Js -> "JS"
        LegadoStringRule.Mode.Default -> when (LegadoRuleEngine.detect(rule)) {
            LegadoRuleEngine.Kind.JSON_PATH -> "JSONPath"
            LegadoRuleEngine.Kind.XPATH -> "XPath"
            LegadoRuleEngine.Kind.REGEX -> "正则"
            LegadoRuleEngine.Kind.CSS -> "JSoup/CSS"
        }
    }

    private fun fieldErrorText(field: String, rule: String, mode: LegadoStringRule.Mode, e: Throwable): String {
        val cause = generateSequence(e) { it.cause }.last()
        val reason = (cause.message ?: e.message ?: cause.javaClass.simpleName).take(200)
        return "$field 规则解析失败（${ruleKindLabel(rule, mode)}）：${rule.take(120)} → ${cause.javaClass.simpleName}: $reason"
    }

    private fun recordFieldError(sink: MutableList<String>, field: String, rule: String, e: Exception) {
        if (sink.size >= 8) return
        // 键不存在＝字段取空（官方同样静默），不算规则错误
        if (e is com.jayway.jsonpath.PathNotFoundException) return
        val text = fieldErrorText(field, rule, LegadoStringRule.Mode.Default, e)
        if (text !in sink) sink += text
    }

    /**
     * 书源 `header`（上游 `BaseSource.getHeaderMap` 197-222）：
     * - 纯 JS（整串就是一个 `@js:`/`<js></js>` 段）先求值，结果按 JSON 解析；
     * - 否则直接当 JSON 解析（字符串或对象形态都接受）。
     *
     * header JS 的 `baseUrl` 是书源 URL（上游 BaseSource.evalJS 用 getKey()）。
     * 解析/执行失败不静默：写一条诊断进报告（[headerNotes]），避免作者以为配置生效。
     */
    private fun sourceHeaders(root: JsonObject, runtimeState: ReaderRuntimeState? = null, headerNotes: MutableList<String>? = null): Map<String, String> {
        val value = root.get("header") ?: return emptyMap()
        val raw = when {
            value.isJsonObject -> value.toString()
            value.isJsonPrimitive -> value.asString
            else -> return emptyMap()
        }
        val bindings = runtimeState?.let {
            mapOf(
                RhinoEvaluator.BINDING_VARIABLES to it.variables(),
                RhinoEvaluator.BINDING_SOURCE_ANCHOR to it.sourceUrl,
            )
        }.orEmpty()
        return ReaderRequestTemplate.resolveHeaders(
            rawHeader = raw,
            sourceUrl = root.text("bookSourceUrl").orEmpty(),
            evalJs = { script, result ->
                rhino.evaluateRaw(
                    script,
                    root.text("bookSourceUrl").orEmpty(),
                    result,
                    bindings,
                    origin = runtimeState?.origin,
                ).value
            },
            onError = { note -> headerNotes?.add(note) ?: Unit },
        )
    }

    private fun hasJs(rule: String) = rule.contains("<js>") || rule.startsWith("@js:") || rule.contains("{{")

    /**
     * 启发式告警：规则疑似把 CSS 选择器的 `#id`/`.class` 思路误写成 Legado 的
     * `id.`/`class.`/`tag.` 前缀语法。Legado 前缀后应紧跟**一个**属性值
     * （如 `id.content`、`class.book-list`、`tag.div`），若第二段本身再含 `.`/`#`/`-` 链、
     * 或整段写成 `id.xx.yy`/`class.xx.yy` 的多节点路径，多半是想写 CSS
     * （应为 `#xx.yy` / `.xx.yy` 或 `tag.xx .yy`）。只告警不拦截——合法多段前缀也存在，
     * 沙箱与真机引擎一致时按官方行为走，提示仅帮作者定位「规则能跑但取空」。
     */
    private fun pseudoSelectorWarning(rule: String?): String? {
        if (rule.isNullOrBlank()) return null
        val firstSeg = rule.trimStart().substringBefore('@').substringBefore("<js>")
        // 命中 `id.xxx.yyy` / `class.xxx.yyy` / `id.xxx#yyy` 这类「前缀值里再带点/井」形态
        val m = Regex("^(id|class|tag)\\.([A-Za-z0-9_-]+)[.#](\\S+)").find(firstSeg) ?: return null
        return "选择器疑似 CSS 写法误用 Legado 前缀：`${m.value}` 里的 `${m.groupValues[2]}` 后再接 `${m.groupValues[0].substring(m.groupValues[1].length + m.groupValues[2].length + 1)}`；" +
            "Legado `id.`/`class.`/`tag.` 只接受单个属性值，想写 CSS 请用 `@css:` 前缀（如 `@css:#${m.groupValues[2]} ${m.groupValues[3]}` 或 `@css:.${m.groupValues[2]} .${m.groupValues[3]}`），或直接写 CSS 选择器；此为启发式告警，若阅读端已能正常解析则无需修改"
    }

    /**
     * 分页 URL 列表（上游 `BookChapterList`/正文分页的 `getStringList(rule, isUrl = true)`）：
     * - 走同一个 [ReaderRuleSession]，`isUrl=true` 时 CSS/JSON 无命中回退 baseUrl（上游 getString 语义），
     *   因此这里把「等于 baseUrl 的项」当空结果丢掉，避免把当前页当成下一页无限自指；
     * - 每项按 baseUrl 绝对化并去重（上游 getStringList 286-288 的相对地址解析）；
     * - 规则为空返回空列表；解析异常写进 [notes]（调用方把它并进报告），不静默当「没有下一页」。
     */
    private fun extractUrlList(
        content: Any,
        rule: String?,
        baseUrl: String,
        bindings: Map<String, Any?>,
        origin: HttpOrigin?,
        notes: MutableList<String>? = null,
        emptyNote: String? = null,
    ): List<String> {
        if (rule.isNullOrBlank()) return emptyList()
        val raw = try {
            ruleSession(content, baseUrl, bindings, origin).getStringList(rule, null, false).orEmpty()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            notes?.add("分页规则解析失败（${ruleKindLabel(rule, LegadoStringRule.Mode.Default)}）：${rule.take(120)} → ${e.javaClass.simpleName}: ${(e.message ?: "").take(160)}")
            return emptyList()
        }
        val urls = raw.mapNotNull { item ->
            val trimmed = item.trim()
            if (trimmed.isEmpty()) return@mapNotNull null
            resolve(baseUrl, trimmed)
        }.distinct()
        if (urls.isEmpty() && emptyNote != null) notes?.add(emptyNote)
        return urls
    }

    private fun resolve(base: String, value: String): String = if (value.isBlank()) "" else if (value.startsWith("http://") || value.startsWith("https://")) value else base.toHttpUrlOrNull()?.resolve(value)?.toString() ?: value
    private fun resolveIfUrl(base: String, field: String, value: String): String = if (field in setOf("coverUrl", "tocUrl")) resolve(base, value) else value
    private fun JsonObject.text(key: String): String? = get(key)?.takeUnless { it.isJsonNull }?.asString

    companion object {
        /** debug/check 抓取上限，与 StudioMcpServer.contextFetch 一致：超限报 CONTENT_TOO_LARGE，避免大页 OOM。 */
        internal const val MAX_BODY_BYTES = 4_000_000L
        internal const val MAX_CONTENT_PAGES = 10
        /** 目录分页总请求上限（首页 + 链式/一层展开）；官方无硬顶，沙箱必须有界。 */
        internal const val MAX_TOC_PAGES = 100
        /**
         * 远程 jsLib 下载超时（秒）。与规则请求同一 HttpFetcher，但库文件通常更大、且只在
         * 首次装载时抓一次，给比普通请求更宽的窗口；仍必须有界，避免挂死整条解析链。
         */
        internal const val JS_LIB_TIMEOUT_SEC = 30
        /**
         * 仅供单测核对花括号模板；生产路径用 [JsTemplates] 字符串扫描，不把花括号正则放进静态初始化。
         * 懒编译，失败时不把本类标成 erroneous。
         */
        internal val JS_TEMPLATE: Regex by lazy { Regex("\\{\\{([^{}]+)\\}\\}") }

        /**
         * 搜索/发现行日志的站点挑战标记。固定文案，含 Cloudflare / Just a moment / cf-mitigated，
         * 不回写 header/body 片段，避免 cookie/token 进 lines。
         */
        internal const val SITE_CHALLENGE_LINE = "【站点挑战】Cloudflare Just a moment / cf-mitigated"

        /**
         * 只认明确挑战：响应头 `cf-mitigated`，或正文 `Just a moment` / `cf_chl` / `challenge-platform`。
         * 裸 403/Forbidden 不算 Cloudflare。
         */
        internal fun looksLikeSiteChallenge(headers: Map<String, String>, body: String): Boolean {
            if (headers.keys.any { it.equals("cf-mitigated", ignoreCase = true) }) return true
            val head = body.take(20_000)
            return head.contains("Just a moment", ignoreCase = true) ||
                head.contains("cf_chl", ignoreCase = true) ||
                head.contains("challenge-platform", ignoreCase = true)
        }

        internal fun siteChallengeLine(headers: Map<String, String>, body: String): String? =
            if (looksLikeSiteChallenge(headers, body)) SITE_CHALLENGE_LINE else null
    }
}
