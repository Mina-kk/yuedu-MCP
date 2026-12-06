package com.mina.legadostudio.domain

import androidx.annotation.Keep
import com.google.gson.annotations.SerializedName

/**
 * 纯 JVM 静态 JS / HTML-内联脚本逆向分析器（配合 REA 证据分级方法论）。
 *
 * 只做静态扫描与有界切片，不执行 JS、不发起网络请求。
 * 产出严格区分「observation（脚本清单、命中片段、信号计数）」与
 * 「inference（混淆级别推断）」及「coverage（扫描边界/截断状态）」。
 * 注意：正则不使用未转义花括号，避免 Android ICU PatternSyntaxException。
 */
object JsStaticAnalyzer {
    const val MAX_SCAN_CHARS = 512_000
    const val DEFAULT_MAX_HITS = 20
    const val MAX_HITS_CAP = 100
    const val DEFAULT_CONTEXT_CHARS = 180
    const val MIN_CONTEXT_CHARS = 40
    const val MAX_CONTEXT_CHARS = 600

    @Keep
    data class Coverage(
        @SerializedName("totalChars") val totalChars: Int,
        @SerializedName("scannedChars") val scannedChars: Int,
        @SerializedName("truncated") val truncated: Boolean,
        @SerializedName("scriptsTotal") val scriptsTotal: Int,
        @SerializedName("scriptsAnalyzed") val scriptsAnalyzed: Int,
        @SerializedName("contentKind") val contentKind: String,
    )

    @Keep
    data class ScriptEntry(
        @SerializedName("index") val index: Int,
        @SerializedName("src") val src: String?,
        @SerializedName("type") val type: String?,
        @SerializedName("inlineChars") val inlineChars: Int,
        @SerializedName("offset") val offset: Int,
        @SerializedName("preview") val preview: String,
    )

    @Keep
    data class ObfuscationInference(
        @SerializedName("level") val level: String,
        @SerializedName("hexIdentifiers") val hexIdentifiers: Int,
        @SerializedName("escapedSequences") val escapedSequences: Int,
        @SerializedName("evalOrFunctionCalls") val evalOrFunctionCalls: Int,
        @SerializedName("debuggerStatements") val debuggerStatements: Int,
        @SerializedName("wasmMentions") val wasmMentions: Int,
        @SerializedName("reasons") val reasons: List<String>,
    )

    @Keep
    data class SignalSummary(
        @SerializedName("crypto") val crypto: List<String>,
        @SerializedName("signing") val signing: List<String>,
        @SerializedName("network") val network: List<String>,
        @SerializedName("antiBotOrFont") val antiBotOrFont: List<String>,
        @SerializedName("fontUrls") val fontUrls: List<String>,
        @SerializedName("obfuscationInference") val obfuscationInference: ObfuscationInference,
    )

    @Keep
    data class SearchHit(
        @SerializedName("offset") val offset: Int,
        @SerializedName("line") val line: Int,
        @SerializedName("match") val match: String,
        @SerializedName("snippet") val snippet: String,
    )

    @Keep
    data class Report(
        @SerializedName("evidenceLevel") val evidenceLevel: String,
        @SerializedName("staticOnly") val staticOnly: Boolean,
        @SerializedName("staticNotice") val staticNotice: String,
        @SerializedName("coverage") val coverage: Coverage,
        @SerializedName("scripts") val scripts: List<ScriptEntry>,
        @SerializedName("signals") val signals: SignalSummary,
        @SerializedName("pattern") val pattern: String?,
        @SerializedName("hits") val hits: List<SearchHit>,
        @SerializedName("hitsTruncated") val hitsTruncated: Boolean,
        @SerializedName("nextSteps") val nextSteps: List<String>,
    )

    private val SCRIPT_TAG_REGEX = Regex(
        """(?is)<script([^>]*)>(.*?)</script>"""
    )
    private val ATTR_SRC_REGEX = Regex("""(?is)\bsrc\s*=\s*["']([^"']+)["']""")
    private val ATTR_TYPE_REGEX = Regex("""(?is)\btype\s*=\s*["']([^"']+)["']""")
    private val FONT_URL_REGEX = Regex("""(?i)https?://[^\s"'()<>]+\.(?:woff2|woff|ttf|otf)(?:\?[^\s"'()<>]*)?""")
    private val HEX_IDENT_REGEX = Regex("""\b_0x[0-9a-fA-F]+\b""")
    private val ESCAPE_SEQ_REGEX = Regex("""\\x[0-9a-fA-F][0-9a-fA-F]|\\u[0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F]""")
    private val EVAL_FUNC_REGEX = Regex("""\b(?:eval|Function)\s*\(""")
    private val DEBUGGER_REGEX = Regex("""\bdebugger\b""")
    private val WASM_REGEX = Regex("""(?i)\bWebAssembly\b|\.wasm\b""")

    private val CRYPTO_KEYWORDS = listOf(
        "CryptoJS", "JSEncrypt", "AES", "DES", "RSA", "HMAC", "MD5",
        "SHA1", "SHA256", "SHA512", "SM2", "SM3", "SM4", "SubtleCrypto",
        "createSymmetricCrypto", "createAsymmetricCrypto", "createSign", "atob", "btoa",
    )
    private val SIGNING_KEYWORDS = listOf(
        "signature", "sign", "nonce", "timestamp", "token", "Authorization", "X-Sign", "secret", "salt",
    )
    private val NETWORK_KEYWORDS = listOf(
        "fetch(", "XMLHttpRequest", "axios", "$.ajax", "$.get", "$.post", "/api/",
    )
    private val ANTIBOT_KEYWORDS = listOf(
        "turnstile", "cf-chl", "challenges.cloudflare", "captcha", "@font-face",
        ".woff2", ".woff", ".ttf", "webdriver", "headless",
    )

    fun analyze(
        content: String,
        contentKind: String = "auto",
        pattern: String? = null,
        scriptIndex: Int? = null,
        maxHits: Int = DEFAULT_MAX_HITS,
        contextChars: Int = DEFAULT_CONTEXT_CHARS,
        formatSnippets: Boolean = true,
    ): Report {
        val totalChars = content.length
        val truncated = totalChars > MAX_SCAN_CHARS
        val scanned = if (truncated) content.substring(0, MAX_SCAN_CHARS) else content
        val clampedHits = maxHits.coerceIn(1, MAX_HITS_CAP)
        val clampedCtx = contextChars.coerceIn(MIN_CONTEXT_CHARS, MAX_CONTEXT_CHARS)

        val resolvedKind = when (contentKind.lowercase().trim()) {
            "html" -> "html"
            "js" -> "js"
            else -> if (looksLikeHtml(scanned)) "html" else "js"
        }

        val scripts = if (resolvedKind == "html") extractScripts(scanned) else emptyList()
        val fontUrls = FONT_URL_REGEX.findAll(scanned).map { it.value }.distinct().take(20).toList()

        val targetText: String
        val scriptsAnalyzed: Int
        if (resolvedKind == "html") {
            if (scriptIndex != null) {
                require(scriptIndex in scripts.indices) {
                    "scriptIndex=$scriptIndex 越界（共 ${scripts.size} 个 <script> 标签）"
                }
                val body = extractScriptBody(scanned, scriptIndex)
                targetText = body
                scriptsAnalyzed = 1
            } else {
                val inlineBodies = scripts.indices.map { idx -> extractScriptBody(scanned, idx) }.filter { it.isNotBlank() }
                targetText = if (inlineBodies.isNotEmpty()) inlineBodies.joinToString("\n/* --- next script --- */\n") else scanned
                scriptsAnalyzed = scripts.count { it.inlineChars > 0 }
            }
        } else {
            require(scriptIndex == null || scriptIndex == 0) {
                "纯 JS 输入不支持 scriptIndex=$scriptIndex"
            }
            targetText = scanned
            scriptsAnalyzed = if (scanned.isNotBlank()) 1 else 0
        }

        val cryptoHits = matchWordTokens(targetText, CRYPTO_KEYWORDS)
        val signingHits = matchWordTokens(targetText, SIGNING_KEYWORDS)
        val networkHits = matchSubstringTokens(targetText, NETWORK_KEYWORDS)
        val antiBotHits = matchSubstringTokens(scanned, ANTIBOT_KEYWORDS)
        val obf = classifyObfuscation(targetText)

        val compiledPattern = pattern?.takeIf { it.isNotBlank() }?.let { raw ->
            runCatching { Regex(raw, setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)) }
                .getOrElse { throw IllegalArgumentException("pattern 不是合法正则：${it.message}") }
        }
        val hits = ArrayList<SearchHit>()
        var hitsTruncated = false
        if (compiledPattern != null) {
            for (m in compiledPattern.findAll(targetText)) {
                if (hits.size >= clampedHits) {
                    hitsTruncated = true
                    break
                }
                val start = m.range.first
                val line = countLineNumber(targetText, start)
                val rawSnippet = sliceSnippet(targetText, start, m.range.last + 1, clampedCtx)
                val snippet = if (formatSnippets) formatIfMinified(rawSnippet) else rawSnippet
                hits += SearchHit(
                    offset = start,
                    line = line,
                    match = m.value.take(160),
                    snippet = snippet,
                )
            }
        }

        val nextSteps = buildNextSteps(scripts, cryptoHits, networkHits, antiBotHits, fontUrls, obf)

        return Report(
            evidenceLevel = "observation",
            staticOnly = true,
            staticNotice = "静态分析仅证明代码文本与模式在本次扫描边界内存在，不证明运行时执行路径或站点真实行为；" +
                "请结合 eval_js(jsLib, logId) / webview_eval / capture_once / reader_web_debug 取运行时证据。",
            coverage = Coverage(
                totalChars = totalChars,
                scannedChars = scanned.length,
                truncated = truncated,
                scriptsTotal = scripts.size,
                scriptsAnalyzed = scriptsAnalyzed,
                contentKind = resolvedKind,
            ),
            scripts = scripts.take(60),
            signals = SignalSummary(
                crypto = cryptoHits,
                signing = signingHits,
                network = networkHits,
                antiBotOrFont = antiBotHits,
                fontUrls = fontUrls,
                obfuscationInference = obf,
            ),
            pattern = pattern?.takeIf { it.isNotBlank() },
            hits = hits,
            hitsTruncated = hitsTruncated,
            nextSteps = nextSteps,
        )
    }

    private fun looksLikeHtml(text: String): Boolean {
        val head = text.trimStart().take(2048).lowercase()
        return head.startsWith("<") && (
            "<html" in head || "<!doctype" in head || "<script" in head || "<head" in head || "<body" in head
            )
    }

    private fun extractScripts(html: String): List<ScriptEntry> {
        val entries = ArrayList<ScriptEntry>()
        var idx = 0
        for (m in SCRIPT_TAG_REGEX.findAll(html)) {
            val attrs = m.groupValues[1]
            val body = m.groupValues[2]
            val src = ATTR_SRC_REGEX.find(attrs)?.groupValues?.get(1)?.trim()
            val type = ATTR_TYPE_REGEX.find(attrs)?.groupValues?.get(1)?.trim()
            val trimmed = body.trim()
            entries += ScriptEntry(
                index = idx++,
                src = src,
                type = type,
                inlineChars = body.length,
                offset = m.range.first,
                preview = trimmed.replace('\n', ' ').replace('\r', ' ').take(160),
            )
        }
        return entries
    }

    private fun extractScriptBody(html: String, targetIdx: Int): String {
        var idx = 0
        for (m in SCRIPT_TAG_REGEX.findAll(html)) {
            if (idx == targetIdx) return m.groupValues[2]
            idx++
        }
        return ""
    }

    private fun matchWordTokens(text: String, tokens: List<String>): List<String> =
        tokens.filter { tok ->
            Regex("""\b""" + Regex.escape(tok) + """\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)
        }

    private fun matchSubstringTokens(text: String, tokens: List<String>): List<String> {
        val lower = text.lowercase()
        return tokens.filter { it.lowercase() in lower }
    }

    private fun classifyObfuscation(text: String): ObfuscationInference {
        val hexIds = HEX_IDENT_REGEX.findAll(text).take(500).count()
        val escapes = ESCAPE_SEQ_REGEX.findAll(text).take(500).count()
        val evals = EVAL_FUNC_REGEX.findAll(text).take(100).count()
        val debuggers = DEBUGGER_REGEX.findAll(text).take(50).count()
        val wasms = WASM_REGEX.findAll(text).take(50).count()
        val avgLineLen = text.lines().take(200).let { lines ->
            if (lines.isEmpty()) 0 else lines.sumOf { it.length } / lines.size
        }

        val reasons = ArrayList<String>()
        if (hexIds >= 5) reasons += "检测到大量 _0x* 十六进制混淆标识符($hexIds)"
        if (escapes >= 10) reasons += "检测到高频 \\xNN/\\uNNNN 转义序列($escapes)"
        if (evals > 0) reasons += "检测到动态执行 eval/Function($evals)"
        if (debuggers > 0) reasons += "检测到反调试 debugger 语句($debuggers)"
        if (wasms > 0) reasons += "检测到 WebAssembly/.wasm 引用($wasms)"
        if (avgLineLen > 240) reasons += "平均行长较高($avgLineLen 字符)，属压缩/单行打包代码"

        val level = when {
            wasms > 0 || (hexIds >= 20 && evals > 0) -> "vm_or_wasm_suspect"
            hexIds >= 5 || escapes >= 10 || (evals > 0 && avgLineLen > 240) -> "obfuscated"
            avgLineLen > 240 -> "minified"
            else -> "plain"
        }
        return ObfuscationInference(
            level = level,
            hexIdentifiers = hexIds,
            escapedSequences = escapes,
            evalOrFunctionCalls = evals,
            debuggerStatements = debuggers,
            wasmMentions = wasms,
            reasons = reasons,
        )
    }

    private fun countLineNumber(text: String, offset: Int): Int {
        var line = 1
        val limit = offset.coerceIn(0, text.length)
        for (i in 0 until limit) {
            if (text[i] == '\n') line++
        }
        return line
    }

    private fun sliceSnippet(text: String, start: Int, end: Int, ctx: Int): String {
        val from = (start - ctx).coerceAtLeast(0)
        val to = (end + ctx).coerceAtMost(text.length)
        val prefix = if (from > 0) "…" else ""
        val suffix = if (to < text.length) "…" else ""
        return prefix + text.substring(from, to) + suffix
    }

    private fun formatIfMinified(snippet: String): String {
        val maxLine = snippet.lines().maxOfOrNull { it.length } ?: 0
        if (maxLine <= 240) return snippet
        return snippet
            .replace(";", ";\n")
            .replace("{", "{\n  ")
            .replace("}", "\n}\n")
            .replace(Regex("\n\n+"), "\n")
            .trim()
    }

    private fun buildNextSteps(
        scripts: List<ScriptEntry>,
        crypto: List<String>,
        network: List<String>,
        antiBot: List<String>,
        fontUrls: List<String>,
        obf: ObfuscationInference,
    ): List<String> {
        val steps = ArrayList<String>()
        val external = scripts.mapNotNull { it.src }.filter { it.isNotBlank() }
        if (external.isNotEmpty()) {
            steps += "发现 ${external.size} 个外链脚本；需看外链源码时用 fetch_page(url=脚本URL, responseMode=\"auto\") 后再 analyze_js(pageId)"
        }
        if (crypto.isNotEmpty()) {
            steps += "命中加密/编码线索(${crypto.joinToString(",")})；可用 eval_js(jsLib=提取函数, logId=抓包ID, dumpVars=true) 在沙箱复现"
        }
        if (obf.level == "vm_or_wasm_suspect" || obf.level == "obfuscated") {
            steps += "脚本存在强混淆/反调试迹象(${obf.level})；若静态逆向成本过高，优先用 webview_eval 或 startBrowserAwait 借真实页面求值"
        }
        if (fontUrls.isNotEmpty() || antiBot.any { it.contains("font", true) || it.contains("woff", true) }) {
            steps += "发现字体反爬线索；用 fetch_font + get_font_map 核对 cmap，或沙箱 java.queryTTF/replaceFont"
        }
        if (network.isNotEmpty()) {
            steps += "发现前端异步接口线索(${network.joinToString(",")})；用 capture_once 或 webview_capture 获取实际请求头/体"
        }
        if (steps.isEmpty()) {
            steps += "未见强混淆或加密关键字；可用 inspect_rule / analyze_html 直接验证目标节点或用 eval_js 测试规则片段"
        }
        return steps
    }
}
