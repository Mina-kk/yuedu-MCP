package com.mina.legadostudio.data.db

import com.mina.legadostudio.domain.SourceBatchImporter

/**
 * Android CursorWindow 默认约 2MB，10MB 级 sourceJson 行在 Room 读回时会失败。
 * 在打开数据库前把窗口提升到与书源上限相同；部分 OEM/JVM 测试没有该字段时静默跳过。
 * 即使提升成功，读出的仍是完整 Java 字符串，100MiB 单行内存不能完全有界。
 */
object StudioSqliteLimits {
    const val CURSOR_WINDOW_BYTES = SourceBatchImporter.MAX_SOURCE_IMPORT_BYTES

    fun applyCursorWindowSize() {
        try {
            val field = Class.forName("android.database.CursorWindow").getDeclaredField("sCursorWindowSize")
            field.isAccessible = true
            if (field.getInt(null) < CURSOR_WINDOW_BYTES) field.setInt(null, CURSOR_WINDOW_BYTES)
        } catch (_: Throwable) {
            // JVM 单元测试或去掉该字段的系统：写入/读取可能仍受系统默认窗口限制。
        }
    }
}
