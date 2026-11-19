package com.mina.legadostudio.domain

import java.io.File
import java.io.InputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceBatchImporterTest {
    private fun source(name: String, url: String, jsLib: String = "") =
        if (jsLib.isEmpty()) {
            """{"bookSourceName":"$name","bookSourceUrl":"$url","ruleToc":{"chapterList":"a"},"ruleContent":{"content":"b"}}"""
        } else {
            """{"bookSourceName":"$name","bookSourceUrl":"$url","jsLib":"$jsLib","ruleToc":{"chapterList":"a"},"ruleContent":{"content":"b"}}"""
        }

    private fun tempFile(prefix: String = "source-import-"): File =
        File.createTempFile(prefix, ".json").also { it.deleteOnExit() }

    @Test fun slicesArrayKeepsExactObjectText() {
        val one = source("甲", "https://a.invalid")
        val two = source("乙", "https://b.invalid")
        val text = "[\n  $one,\n  $two\n]"
        assertEquals(listOf(one, two), SourceBatchImporter.slices(text))
    }

    @Test fun importAllReportsPartialFailureAndDoesNotAbort() = runBlocking {
        val text = "[" + (1..5).joinToString(",") { source("n$it", "https://s$it.invalid") } + "]"
        val report = SourceBatchImporter.importAll(text) { src ->
            if (src.contains("n3") || src.contains("n4")) SourceBatchImporter.SaveOutcome(false, error = "校验失败")
            else SourceBatchImporter.SaveOutcome(true, projectId = "id")
        }
        assertEquals(5, report.total)
        assertEquals(3, report.saved)
        assertEquals(2, report.failed)
        assertEquals(2, report.failures.size)
        assertTrue(report.failures[0].contains("n3"))
    }

    @Test fun importAllCapsFailurePreview() = runBlocking {
        val text = "[" + (1..25).joinToString(",") { source("n$it", "https://s$it.invalid") } + "]"
        val report = SourceBatchImporter.importAll(text) { SourceBatchImporter.SaveOutcome(false, error = "x") }
        assertEquals(25, report.failed)
        assertEquals(21, report.failures.size) // 20 samples + summary line
        assertTrue(report.failures.last().contains("另有 5 条失败"))
    }

    @Test fun rejectsOversizeBeforeSaving() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            SourceBatchImporter.requireSize(SourceBatchImporter.MAX_SOURCE_IMPORT_BYTES.toLong() + 1)
        }
        assertTrue(error.message!!.contains("100MB"))
        assertTrue(error.message!!.contains("未写入任何书源"))
        assertEquals(100 * 1024 * 1024, SourceBatchImporter.MAX_SOURCE_IMPORT_BYTES)
    }

    @Test fun utf8ByteLengthCountsChineseAsThreeBytes() {
        assertEquals(3L, SourceBatchImporter.utf8ByteLength("文"))
        assertEquals(9L, SourceBatchImporter.utf8ByteLength("中文书"))
        assertEquals(5L, SourceBatchImporter.utf8ByteLength("ab文"))
    }

    @Test fun slicesMoreThanTwoMegabytes() {
        val items = (1..120).map { i ->
            source("n$i-" + "文".repeat(6000), "https://bulk-$i.invalid/" + "p".repeat(200))
        }
        val text = "[" + items.joinToString(",") + "]"
        val bytes = SourceBatchImporter.utf8ByteLength(text)
        assertTrue("expected >2MiB fixture, got $bytes", bytes > 2 * 1024 * 1024)
        assertTrue(bytes < SourceBatchImporter.MAX_SOURCE_IMPORT_BYTES)
        assertEquals(120, SourceBatchImporter.slices(text).size)
    }

    @Test fun copyBoundedAcceptsJustUnderLimitAndRejectsOverflow() {
        val under = SourceBatchImporter.MAX_SOURCE_IMPORT_BYTES.toLong() - 1000
        val dest = tempFile("copy-under-")
        val written = SourceBatchImporter.copyBoundedToFile(RepeatByteStream('x'.code, under), dest)
        assertEquals(under, written)
        assertEquals(under, dest.length())
        dest.delete()

        val overflowDest = tempFile("copy-over-")
        val error = assertThrows(IllegalArgumentException::class.java) {
            SourceBatchImporter.copyBoundedToFile(
                RepeatByteStream('x'.code, SourceBatchImporter.MAX_SOURCE_IMPORT_BYTES.toLong() + 1),
                overflowDest,
            )
        }
        assertTrue(error.message!!.contains("100MB"))
        assertTrue(!overflowDest.exists() || overflowDest.length() == 0L)
        overflowDest.delete()
    }

    @Test fun importFileStreamsTenMegabyteChineseSource() = runBlocking {
        val jsLib = "文".repeat((10 * 1024 * 1024) / 3)
        val text = source("大书源中文", "https://big-10m.invalid", jsLib)
        val bytes = SourceBatchImporter.utf8ByteLength(text)
        assertTrue("expected ~10MiB UTF-8 source, got $bytes", bytes in (10L * 1024 * 1024 - 16)..(11L * 1024 * 1024))
        val file = tempFile("one-10m-")
        file.writeText(text, Charsets.UTF_8)
        val saved = mutableListOf<String>()
        val report = SourceBatchImporter.importFile(file, file.length()) { src ->
            saved += src
            SourceBatchImporter.SaveOutcome(true, projectId = "p1")
        }
        assertEquals(1, report.total)
        assertEquals(1, report.saved)
        assertEquals(0, report.failed)
        assertEquals(text, saved.single())
        assertTrue(saved.single().contains("文"))
        file.delete()
        Unit
    }

    @Test fun importFileStreamsOverThirtyTwoMegabytesNearHundred() = runBlocking {
        val file = tempFile("near-100m-")
        val pad = "x".repeat(480_000)
        val count = 200
        file.outputStream().buffered(64 * 1024).use { out ->
            out.write('['.code)
            repeat(count) { i ->
                if (i > 0) out.write(','.code)
                out.write(source("n$i", "https://bulk-$i.invalid", pad).toByteArray(Charsets.UTF_8))
            }
            out.write(']'.code)
        }
        val bytes = file.length()
        assertTrue("expected >32MiB fixture, got $bytes", bytes > 32L * 1024 * 1024)
        assertTrue("expected near 100MiB but under the cap, got $bytes", bytes < SourceBatchImporter.MAX_SOURCE_IMPORT_BYTES)
        assertTrue("expected a large stream (~90MiB+), got $bytes", bytes > 90L * 1024 * 1024)
        var saved = 0
        var seenTenMeg = false
        val report = SourceBatchImporter.importFile(file, bytes) { src ->
            saved += 1
            if (SourceBatchImporter.utf8ByteLength(src) > 400_000) seenTenMeg = true
            SourceBatchImporter.SaveOutcome(true, projectId = "p$saved")
        }
        assertEquals(count, report.total)
        assertEquals(count, report.saved)
        assertEquals(count, saved)
        assertTrue(seenTenMeg)
        file.delete()
        Unit
    }

    @Test fun importFileRejectsDamagedJsonWithoutSaving() = runBlocking {
        val file = tempFile("damaged-")
        val valid = source("完好", "https://ok.invalid")
        file.writeText("[$valid, {\"bookSourceName\":\"坏\"", Charsets.UTF_8)
        var saved = 0
        val error = assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                SourceBatchImporter.importFile(file) { _ ->
                    saved += 1
                    SourceBatchImporter.SaveOutcome(true, projectId = "x")
                }
            }
        }
        assertEquals(0, saved)
        assertTrue(error.message!!.contains("书源") || error.message!!.contains("JSON") || error.message!!.contains("切分"))
        file.delete()
        Unit
    }

    private class RepeatByteStream(private val value: Int, private val length: Long) : InputStream() {
        private var remaining = length
        override fun read(): Int {
            if (remaining <= 0) return -1
            remaining -= 1
            return value
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val n = minOf(len.toLong(), remaining).toInt()
            for (i in 0 until n) b[off + i] = value.toByte()
            remaining -= n
            return n
        }
    }
}
