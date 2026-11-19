package com.mina.legadostudio.domain

import com.google.gson.JsonParser
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * 书源导入：合集文件与单条对象均允许至 [MAX_SOURCE_IMPORT_BYTES]（100MiB，按 UTF-8 字节计）。
 * 宿主侧从临时文件按对象切分流式读取，不把整包 JSON 一次解析成数组，也不经 2MB 桥接回传给 Web UI。
 * 超过上限时给出明确错误，不做截断导入。单条 100MiB 对象在保存/校验时仍会在内存中持有该条 JSON 字符串
 * （另加解析树），内存无法对单对象完全有界。
 */
object SourceBatchImporter {
    const val MAX_SOURCE_IMPORT_BYTES = 100 * 1024 * 1024
    const val MAX_REPORTED_FAILURES = 20

    data class SaveOutcome(val saved: Boolean, val projectId: String? = null, val error: String? = null)

    data class Report(
        val total: Int,
        val saved: Int,
        val failed: Int,
        val failures: List<String>,
    )

    fun sizeLabel(limit: Int = MAX_SOURCE_IMPORT_BYTES): String =
        if (limit % (1024 * 1024) == 0) "${limit / (1024 * 1024)}MB" else "${limit / 1024}KB"

    fun oversizeMessage(bytes: Long, limit: Int = MAX_SOURCE_IMPORT_BYTES): String =
        "文件超过 ${sizeLabel(limit)} 上限（当前 $bytes 字节）。请拆分后再导入；已拒绝整文件，未写入任何书源。"

    fun oversizeObjectMessage(bytes: Long, limit: Int = MAX_SOURCE_IMPORT_BYTES): String =
        "单条书源超过 ${sizeLabel(limit)} 上限（当前 $bytes 字节）。未写入该条。"

    fun requireSize(bytes: Long, limit: Int = MAX_SOURCE_IMPORT_BYTES) {
        require(bytes <= limit.toLong()) { oversizeMessage(bytes, limit) }
    }

    fun requireSize(bytes: Int, limit: Int = MAX_SOURCE_IMPORT_BYTES) = requireSize(bytes.toLong(), limit)

    /** 按 UTF-8 计字节，不额外分配整段 byte[]。 */
    fun utf8ByteLength(text: CharSequence): Long {
        var n = 0L
        var i = 0
        val len = text.length
        while (i < len) {
            val cp = Character.codePointAt(text, i)
            n += when {
                cp <= 0x7F -> 1
                cp <= 0x7FF -> 2
                cp <= 0xFFFF -> 3
                else -> 4
            }
            i += Character.charCount(cp)
        }
        return n
    }

    /** 把输入流复制到输出，超过 [maxBytes] 立即失败，不静默截断。 */
    fun copyBounded(input: InputStream, output: OutputStream, maxBytes: Int = MAX_SOURCE_IMPORT_BYTES): Long {
        val chunk = ByteArray(64 * 1024)
        var total = 0L
        val limit = maxBytes.toLong()
        while (true) {
            val read = input.read(chunk)
            if (read <= 0) break
            total += read
            if (total > limit) throw IllegalArgumentException(oversizeMessage(total, maxBytes))
            output.write(chunk, 0, read)
        }
        return total
    }

    fun copyBoundedToFile(input: InputStream, dest: File, maxBytes: Int = MAX_SOURCE_IMPORT_BYTES): Long {
        return try {
            dest.outputStream().use { output -> copyBounded(input, output, maxBytes) }
        } catch (error: Exception) {
            dest.delete()
            throw error
        }
    }

    fun requireUtf8File(file: File) {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        file.inputStream().buffered().use { input ->
            val raw = ByteArray(64 * 1024)
            val incoming = ByteBuffer.allocate(64 * 1024 + 16)
            val chars = CharBuffer.allocate(64 * 1024)
            incoming.limit(0)
            while (true) {
                val n = input.read(raw)
                val last = n <= 0
                incoming.compact()
                if (n > 0) incoming.put(raw, 0, n)
                incoming.flip()
                val result = decoder.decode(incoming, chars, last)
                chars.clear()
                if (result.isError) throw IOException("文件不是合法 UTF-8 文本")
                if (last) {
                    val flushed = decoder.flush(chars)
                    if (flushed.isError) throw IOException("文件不是合法 UTF-8 文本")
                    if (incoming.hasRemaining()) throw IOException("文件不是合法 UTF-8 文本")
                    break
                }
            }
        }
    }

    /** 扫描合集或单对象，返回每个顶层对象的 UTF-8 字节区间（不含数组括号与逗号）。 */
    fun objectSpans(file: File): List<LongRange> {
        file.inputStream().buffered(64 * 1024).use { input ->
            return JsonObjectSpanScanner(input).scan()
        }
    }

    fun readSpan(file: File, span: LongRange): String {
        val size = span.last - span.first + 1
        require(size <= MAX_SOURCE_IMPORT_BYTES.toLong()) { oversizeObjectMessage(size) }
        val bytes = ByteArray(size.toInt())
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(span.first)
            raf.readFully(bytes)
        }
        return decodeUtf8Strict(bytes)
    }

    fun decodeUtf8Strict(bytes: ByteArray): String {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (error: CharacterCodingException) {
            throw IOException("文件不是合法 UTF-8 文本", error)
        }
    }

    /** 与前端 sourceJsonSlices 相同：校验对象形状，但提交原文切片，不经 JS 数字重序列化。 */
    fun slices(text: String): List<String> {
        val raw = text.trim()
        val parsed = JsonParser.parseString(raw)
        val entries = if (parsed.isJsonArray) parsed.asJsonArray.toList() else listOf(parsed)
        if (entries.any { !it.isJsonObject }) error("每条书源必须是 JSON 对象")
        if (!parsed.isJsonArray) return listOf(raw)
        val slices = mutableListOf<String>()
        var start = -1
        var depth = 0
        var quoted = false
        var escaped = false
        for (i in 1 until raw.length - 1) {
            val ch = raw[i]
            if (quoted) {
                if (escaped) escaped = false
                else if (ch == '\\') escaped = true
                else if (ch == '"') quoted = false
                continue
            }
            when (ch) {
                '"' -> quoted = true
                '{', '[' -> {
                    if (depth == 0) start = i
                    depth += 1
                }
                '}', ']' -> {
                    depth -= 1
                    if (depth == 0 && start >= 0) {
                        slices += raw.substring(start, i + 1)
                        start = -1
                    }
                }
            }
        }
        require(slices.size == entries.size) { "书源数组切分失败" }
        return slices
    }

    suspend fun importAll(
        text: String,
        bytes: Long = utf8ByteLength(text),
        save: suspend (String) -> SaveOutcome,
    ): Report {
        requireSize(bytes)
        return finish(slices(text), save)
    }

    suspend fun importAll(
        text: String,
        bytes: Int,
        save: suspend (String) -> SaveOutcome,
    ): Report = importAll(text, bytes.toLong(), save)

    /**
     * 从已落盘的 UTF-8 文件流式导入。先扫描全部对象区间，结构损坏时不写入；
     * 扫描成功后逐条读取并保存，单条失败不影响其他条目。
     */
    suspend fun importFile(file: File, bytes: Long = file.length(), save: suspend (String) -> SaveOutcome): Report {
        requireSize(bytes)
        requireUtf8File(file)
        val spans = objectSpans(file)
        var saved = 0
        val failures = mutableListOf<String>()
        for (span in spans) {
            val src = try {
                readSpan(file, span)
            } catch (error: Exception) {
                val reason = error.message.orEmpty().ifBlank { error.javaClass.simpleName }
                if (failures.size < MAX_REPORTED_FAILURES) failures += "无法读取条目：$reason"
                continue
            }
            record(src, runCatching { save(src) }.getOrElse {
                SaveOutcome(false, error = it.message.orEmpty().ifBlank { it.javaClass.simpleName })
            }, failures).also { if (it) saved += 1 }
        }
        return report(spans.size, saved, failures)
    }

    private suspend fun finish(items: List<String>, save: suspend (String) -> SaveOutcome): Report {
        var saved = 0
        val failures = mutableListOf<String>()
        for (src in items) {
            val bytes = utf8ByteLength(src)
            val outcome = if (bytes > MAX_SOURCE_IMPORT_BYTES.toLong()) {
                SaveOutcome(false, error = oversizeObjectMessage(bytes))
            } else {
                runCatching { save(src) }.getOrElse { SaveOutcome(false, error = it.message.orEmpty().ifBlank { it.javaClass.simpleName }) }
            }
            if (record(src, outcome, failures)) saved += 1
        }
        return report(items.size, saved, failures)
    }

    private fun record(src: String, outcome: SaveOutcome, failures: MutableList<String>): Boolean {
        if (outcome.saved) return true
        val name = runCatching {
            JsonParser.parseString(src).asJsonObject
                .get("bookSourceName")?.takeIf { it.isJsonPrimitive }?.asString
        }.getOrNull().orEmpty().ifBlank { "未命名" }
        val reason = outcome.error.orEmpty().ifBlank { "保存失败" }
        if (failures.size < MAX_REPORTED_FAILURES) failures += "$name：$reason"
        return false
    }

    private fun report(total: Int, saved: Int, failures: List<String>): Report {
        val failed = total - saved
        val listed = if (failed > failures.size) {
            failures + "…另有 ${failed - failures.size} 条失败未全部列出"
        } else failures
        return Report(total = total, saved = saved, failed = failed, failures = listed)
    }
}

/** 按 UTF-8 字节扫描 JSON 数组或单对象，只记录顶层对象区间，不在内存中组装全文。 */
internal class JsonObjectSpanScanner(private val input: InputStream) {
    private val buf = ByteArray(64 * 1024)
    private var bufLen = 0
    private var bufIdx = 0
    private var pos = 0L
    private var current = -1
    private var hasCurrent = false

    fun scan(): List<LongRange> {
        skipBom()
        skipWs()
        val first = peek()
        when (first) {
            '{'.code -> {
                val span = readObject()
                skipWs()
                require(peek() < 0) { "书源 JSON 在对象结束后仍有多余内容" }
                return listOf(span)
            }
            '['.code -> return readArray()
            -1 -> error("导入文件为空")
            else -> error("书源文件必须是 JSON 对象或对象数组")
        }
    }

    private fun readArray(): List<LongRange> {
        expect('['.code)
        val spans = mutableListOf<LongRange>()
        skipWs()
        if (peek() == ']'.code) {
            read()
            skipWs()
            require(peek() < 0) { "书源 JSON 在数组结束后仍有多余内容" }
            return spans
        }
        while (true) {
            skipWs()
            require(peek() == '{'.code) { "每条书源必须是 JSON 对象" }
            spans += readObject()
            skipWs()
            when (peek()) {
                ','.code -> {
                    read()
                    skipWs()
                    require(peek() != ']'.code) { "书源数组切分失败" }
                }
                ']'.code -> {
                    read()
                    skipWs()
                    require(peek() < 0) { "书源 JSON 在数组结束后仍有多余内容" }
                    return spans
                }
                else -> error("书源数组切分失败")
            }
        }
    }

    private fun readObject(): LongRange {
        expect('{'.code)
        val start = pos - 1
        var depth = 1
        var quoted = false
        var escaped = false
        while (depth > 0) {
            val ch = read()
            require(ch >= 0) { "书源 JSON 不完整" }
            if (quoted) {
                if (escaped) escaped = false
                else if (ch == '\\'.code) escaped = true
                else if (ch == '"'.code) quoted = false
                continue
            }
            when (ch) {
                '"'.code -> quoted = true
                '{'.code, '['.code -> depth += 1
                '}'.code, ']'.code -> depth -= 1
            }
        }
        return start..(pos - 1)
    }

    private fun skipBom() {
        if (peek() != 0xEF) return
        read()
        require(read() == 0xBB && read() == 0xBF) { "文件不是合法 UTF-8 文本" }
    }

    private fun skipWs() {
        while (true) {
            when (peek()) {
                ' '.code, '\t'.code, '\n'.code, '\r'.code -> read()
                else -> return
            }
        }
    }

    private fun expect(code: Int) {
        val ch = read()
        require(ch == code) { "书源文件必须是 JSON 对象或对象数组" }
    }

    private fun peek(): Int {
        if (!hasCurrent) {
            current = readRaw()
            hasCurrent = true
        }
        return current
    }

    private fun read(): Int {
        val ch = peek()
        hasCurrent = false
        if (ch >= 0) pos += 1
        return ch
    }

    private fun readRaw(): Int {
        if (bufIdx >= bufLen) {
            bufLen = input.read(buf)
            bufIdx = 0
            if (bufLen <= 0) return -1
        }
        val value = buf[bufIdx].toInt() and 0xFF
        bufIdx += 1
        return value
    }
}
