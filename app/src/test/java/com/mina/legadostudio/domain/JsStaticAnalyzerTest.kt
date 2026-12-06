package com.mina.legadostudio.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JsStaticAnalyzerTest {
    @Test
    fun analyzesHtmlScriptsAndFontUrlsWithoutExecution() {
        val html = """
            <html>
            <head>
              <style>@font-face { src: url('https://cdn.example.com/fonts/book.woff2?v=2'); }</style>
              <script src="https://cdn.example.com/static/crypto.js" type="text/javascript"></script>
              <script type="module">
                const token = CryptoJS.AES.encrypt("hello", secret).toString();
                fetch("/api/chapters?sign=" + token);
              </script>
            </head>
            <body><p>content</p></body>
            </html>
        """.trimIndent()

        val report = JsStaticAnalyzer.analyze(
            content = html,
            contentKind = "auto",
            pattern = "CryptoJS\\.AES",
        )

        assertEquals("observation", report.evidenceLevel)
        assertTrue(report.staticOnly)
        assertTrue(report.staticNotice.isNotBlank())
        assertEquals("html", report.coverage.contentKind)
        assertEquals(2, report.coverage.scriptsTotal)
        assertEquals(1, report.coverage.scriptsAnalyzed)
        assertFalse(report.coverage.truncated)

        assertEquals("https://cdn.example.com/static/crypto.js", report.scripts[0].src)
        assertEquals(0, report.scripts[0].inlineChars)
        assertEquals("module", report.scripts[1].type)
        assertTrue(report.scripts[1].inlineChars > 0)

        assertTrue(report.signals.crypto.contains("CryptoJS"))
        assertTrue(report.signals.crypto.contains("AES"))
        assertTrue(report.signals.signing.contains("token"))
        assertTrue(report.signals.signing.contains("sign"))
        assertTrue(report.signals.network.contains("fetch("))
        assertTrue(report.signals.network.contains("/api/"))
        assertTrue(report.signals.antiBotOrFont.contains("@font-face"))
        assertEquals(listOf("https://cdn.example.com/fonts/book.woff2?v=2"), report.signals.fontUrls)

        assertEquals(1, report.hits.size)
        assertEquals("CryptoJS.AES", report.hits[0].match)
        assertTrue(report.hits[0].snippet.contains("CryptoJS.AES.encrypt"))
        assertTrue(report.nextSteps.isNotEmpty())
    }

    @Test
    fun classifiesObfuscationAndBoundsHitsWithContextSlice() {
        val js = """
            var _0x1a2b = ["\x68\x65\x6c\x6c\x6f", "\u0077\u006f\u0072\u006c\u0064"];
            var _0x3c4d = "\x61\x62\x63\x64\x65";
            var _0x5e6f = "\u0031\u0032\u0033\u0034\u0035";
            function check(a) {
              debugger;
              if (navigator.webdriver) return eval("1+1");
              return WebAssembly.instantiate(buf);
            }
            var s1 = createSign("SHA256withRSA");
            var s2 = createSign("MD5withRSA");
            var s3 = createSign("SHA1withRSA");
        """.trimIndent()

        val report = JsStaticAnalyzer.analyze(
            content = js,
            contentKind = "js",
            pattern = "createSign",
            maxHits = 2,
            contextChars = 40,
            formatSnippets = false,
        )

        assertEquals("js", report.coverage.contentKind)
        assertEquals(1, report.coverage.scriptsAnalyzed)
        val obf = report.signals.obfuscationInference
        assertEquals("vm_or_wasm_suspect", obf.level)
        assertTrue(obf.hexIdentifiers >= 3)
        assertTrue(obf.escapedSequences >= 8)
        assertTrue(obf.evalOrFunctionCalls >= 1)
        assertEquals(1, obf.debuggerStatements)
        assertEquals(1, obf.wasmMentions)
        assertTrue(obf.reasons.isNotEmpty())
        assertTrue(report.signals.antiBotOrFont.contains("webdriver"))
        assertTrue(report.signals.crypto.contains("createSign"))

        val obfOnly = JsStaticAnalyzer.analyze(
            content = "var _0x1=1,_0x2=2,_0x3=3,_0x4=4,_0x5=5;",
            contentKind = "js",
        )
        assertEquals("obfuscated", obfOnly.signals.obfuscationInference.level)

        assertEquals(2, report.hits.size)
        assertTrue(report.hitsTruncated)
        assertTrue(report.hits[0].snippet.length <= 140)
    }

    @Test
    fun truncatesOversizedInputAndRejectsInvalidRegex() {
        val huge = "a".repeat(JsStaticAnalyzer.MAX_SCAN_CHARS + 500)
        val report = JsStaticAnalyzer.analyze(huge, contentKind = "js")
        assertTrue(report.coverage.truncated)
        assertEquals(JsStaticAnalyzer.MAX_SCAN_CHARS + 500, report.coverage.totalChars)
        assertEquals(JsStaticAnalyzer.MAX_SCAN_CHARS, report.coverage.scannedChars)

        val err = runCatching {
            JsStaticAnalyzer.analyze("var x = 1;", contentKind = "js", pattern = "[unclosed")
        }.exceptionOrNull()
        assertTrue(err is IllegalArgumentException)
        assertTrue(err!!.message!!.contains("pattern"))
    }
}
