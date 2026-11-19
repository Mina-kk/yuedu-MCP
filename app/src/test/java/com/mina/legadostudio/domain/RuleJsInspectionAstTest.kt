package com.mina.legadostudio.domain

import java.io.File
import org.htmlunit.corejs.javascript.ast.VariableInitializer
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class RuleJsInspectionAstTest {
    private val validator = BookSourceValidator()

    @Test fun visitAstDoesNotThrowWhenVariableTargetIsNull() {
        val node = VariableInitializer()
        org.junit.Assert.assertNull(node.target)
        var visited = 0
        RuleJsInspection.visitAst(node) {
            visited += 1
            true
        }
        assertTrue(visited >= 1)
        // 旧实现 node.target.visit(...) 会在此处 NPE
        RuleJsInspection.unresolvedReads("const { url } = source; url;", setOf("url", "isFromBookInfo"))
    }

    @Test fun fanqieZhiqiuSampleDoesNotNpeAndKeepsHttpUrlRule() {
        val json = javaClass.getResourceAsStream("/com/mina/legadostudio/domain/fanqie-zhiqiu-sample.json")
            ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
        assertNotNull(json)
        val report = validator.validate(json!!)
        assertTrue(
            "expected field-level URL issue, got ${report.issues}",
            report.issues.any { it.path == "bookSourceUrl" && it.message.contains("HTTP/HTTPS") },
        )
        assertFalse(report.isValid)
        assertFalse(report.issues.any { it.message.contains("null object", ignoreCase = true) })
        assertFalse(report.issues.any { it.message.contains("AstNode") })
    }

    @Test fun yckceoCollectionIfPresentDoesNotNpeOnValidate() {
        val file = File("/tmp/yuedu-issue2-samples/1334.json")
        assumeTrue("optional local corpus", file.isFile)
        val raw = file.readText(Charsets.UTF_8)
        val array = com.google.gson.JsonParser.parseString(raw).asJsonArray
        var crashes = 0
        var checked = 0
        val details = mutableListOf<String>()
        for (element in array) {
            if (!element.isJsonObject) continue
            checked += 1
            val json = element.toString()
            val result = runCatching { validator.validate(json) }
            if (result.isFailure) {
                val error = result.exceptionOrNull()!!
                if (error is NullPointerException || error.message.orEmpty().contains("AstNode")) {
                    crashes += 1
                    val name = element.asJsonObject.get("bookSourceName")?.asString ?: "?"
                    if (details.size < 8) details += "$name: ${error.javaClass.simpleName}: ${error.message}"
                }
            }
        }
        assertTrue("checked $checked", checked >= 2000)
        assertTrue("NPE during validate: $details", crashes == 0)
    }
}
