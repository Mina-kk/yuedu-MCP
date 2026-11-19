package com.mina.legadostudio.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.mina.legadostudio.mcp.SourceListGrouping

@Database(
    entities = [ProjectEntity::class, SourceRevisionEntity::class, HttpLogEntity::class, VerificationSessionEntity::class, OperationLogEntity::class, DiagnosticSnapshotEntity::class],
    version = 15,
    exportSchema = true,
)
abstract class StudioDatabase : RoomDatabase() {
    abstract fun dao(): StudioDao

    companion object {
        @Volatile private var instance: StudioDatabase? = null

        /**
         * v11 → v12：为 http_logs 追加归属三列 + 两个索引。
         * 非破坏性：旧数据三列保持 NULL，由归属器按 URL/Referer 证据离线判定。
         */
        private val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `http_logs` ADD COLUMN `sourceAnchor` TEXT")
                db.execSQL("ALTER TABLE `http_logs` ADD COLUMN `contextId` TEXT")
                db.execSQL("ALTER TABLE `http_logs` ADD COLUMN `originKind` TEXT")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_http_logs_sourceAnchor` ON `http_logs` (`sourceAnchor`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_http_logs_contextId` ON `http_logs` (`contextId`)")
            }
        }

        /** v12 → v13：verification_sessions 追加 kind/answer/imageData 三列支撑图片验证码会话。 */
        private val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `verification_sessions` ADD COLUMN `kind` TEXT NOT NULL DEFAULT 'webview'")
                db.execSQL("ALTER TABLE `verification_sessions` ADD COLUMN `answer` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `verification_sessions` ADD COLUMN `imageData` TEXT NOT NULL DEFAULT ''")
            }
        }

        /** v13 → v14：为 projects.updatedAt 建索引，支撑 list_sources 按更新时间排序分页，避免每页全表排序。 */
        private val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_projects_updatedAt` ON `projects` (`updatedAt`)")
            }
        }

        /**
         * v14 → v15：projects 增加 domainKey / identityKey 并回填。
         * 非破坏性：保留全部行与 sourceJson；键由既有 siteUrl / sourceJson 计算，供分组分页与保存候选查询。
         */
        private val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `projects` ADD COLUMN `domainKey` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `projects` ADD COLUMN `identityKey` TEXT NOT NULL DEFAULT ''")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_projects_domainKey` ON `projects` (`domainKey`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_projects_identityKey` ON `projects` (`identityKey`)")
                val cursor = db.query("SELECT `id`, `siteUrl`, `sourceJson` FROM `projects`")
                try {
                    while (cursor.moveToNext()) {
                        val id = cursor.getString(0)
                        val siteUrl = cursor.getString(1).orEmpty()
                        val sourceJson = cursor.getString(2).orEmpty()
                        val domain = SourceListGrouping.domainKey(siteUrl)
                        val identity = SourceListGrouping.identityKey(siteUrl, sourceJson)
                        db.execSQL(
                            "UPDATE `projects` SET `domainKey` = ?, `identityKey` = ? WHERE `id` = ?",
                            arrayOf(domain, identity, id),
                        )
                    }
                } finally {
                    cursor.close()
                }
            }
        }

        fun get(context: Context): StudioDatabase = instance ?: synchronized(this) {
            StudioSqliteLimits.applyCursorWindowSize()
            instance ?: Room.databaseBuilder(context.applicationContext, StudioDatabase::class.java, "studio-v1.db")
                .addMigrations(MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15)
                // A version mismatch must fail closed rather than erase saved sources.
                .build().also { instance = it }
        }
    }
}
