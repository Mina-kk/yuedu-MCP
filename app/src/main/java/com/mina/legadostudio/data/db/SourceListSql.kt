package com.mina.legadostudio.data.db

/**
 * 书源按 domainKey 分组分页的真实 SQL。StudioDao @Query 引用这些常量；
 * 宿主回归测试从本文件抽取同一语句，避免手写简化 SQL 冒充当前查询。
 *
 * latest-only 用 NOT EXISTS 取每个 trim(siteUrl) 的最新行；同 updatedAt 时以更大 rowid 为胜，
 * 保证分页稳定。Kotlin latestOnly 在时间戳并列时不规定第二键，并列本就少见。
 */
object SourceListSql {
    const val LATEST_ONLY_PRED = "NOT EXISTS (SELECT 1 FROM projects p2 WHERE trim(p2.siteUrl) = trim(p.siteUrl) AND (p2.updatedAt > p.updatedAt OR (p2.updatedAt = p.updatedAt AND p2.rowid > p.rowid)))"

    const val DOMAIN_GROUPS = "SELECT domainKey AS domainKey, MAX(updatedAt) AS latestAt, COUNT(*) AS total FROM projects GROUP BY domainKey ORDER BY latestAt DESC, domainKey ASC LIMIT :limit OFFSET :offset"

    const val DOMAIN_GROUP_COUNT = "SELECT COUNT(DISTINCT domainKey) FROM projects"

    const val PROJECT_SUMMARIES_BY_DOMAIN_KEYS = "SELECT id, name, siteUrl, stage, createdAt, updatedAt, domainKey FROM projects WHERE domainKey IN (:domains) ORDER BY updatedAt DESC, rowid DESC"

    const val PROJECT_SUMMARIES_IN_DOMAIN = "SELECT id, name, siteUrl, stage, createdAt, updatedAt, domainKey FROM projects WHERE domainKey = :domain ORDER BY updatedAt DESC, rowid DESC LIMIT :limit OFFSET :offset"

    const val PROJECT_COUNT_IN_DOMAIN = "SELECT COUNT(*) FROM projects WHERE domainKey = :domain"

    const val LATEST_IN_DOMAIN = "SELECT id, name, siteUrl, stage, createdAt, updatedAt, domainKey FROM projects WHERE domainKey = :domain ORDER BY updatedAt DESC, rowid DESC LIMIT 1"

    const val LATEST_DOMAIN_GROUPS = "SELECT p.domainKey AS domainKey, MAX(p.updatedAt) AS latestAt, COUNT(*) AS total FROM projects p WHERE NOT EXISTS (SELECT 1 FROM projects p2 WHERE trim(p2.siteUrl) = trim(p.siteUrl) AND (p2.updatedAt > p.updatedAt OR (p2.updatedAt = p.updatedAt AND p2.rowid > p.rowid))) GROUP BY p.domainKey ORDER BY latestAt DESC, domainKey ASC LIMIT :limit OFFSET :offset"

    const val LATEST_DOMAIN_GROUP_COUNT = "SELECT COUNT(*) FROM (SELECT p.domainKey FROM projects p WHERE NOT EXISTS (SELECT 1 FROM projects p2 WHERE trim(p2.siteUrl) = trim(p.siteUrl) AND (p2.updatedAt > p.updatedAt OR (p2.updatedAt = p.updatedAt AND p2.rowid > p.rowid))) GROUP BY p.domainKey)"

    const val LATEST_PROJECT_COUNT = "SELECT COUNT(DISTINCT trim(siteUrl)) FROM projects"

    const val LATEST_PROJECT_SUMMARIES_BY_DOMAIN_KEYS = "SELECT p.id AS id, p.name AS name, p.siteUrl AS siteUrl, p.stage AS stage, p.createdAt AS createdAt, p.updatedAt AS updatedAt, p.domainKey AS domainKey FROM projects p WHERE p.domainKey IN (:domains) AND NOT EXISTS (SELECT 1 FROM projects p2 WHERE trim(p2.siteUrl) = trim(p.siteUrl) AND (p2.updatedAt > p.updatedAt OR (p2.updatedAt = p.updatedAt AND p2.rowid > p.rowid))) ORDER BY p.updatedAt DESC, p.rowid DESC"

    const val LATEST_PROJECT_SUMMARIES_IN_DOMAIN = "SELECT p.id AS id, p.name AS name, p.siteUrl AS siteUrl, p.stage AS stage, p.createdAt AS createdAt, p.updatedAt AS updatedAt, p.domainKey AS domainKey FROM projects p WHERE p.domainKey = :domain AND NOT EXISTS (SELECT 1 FROM projects p2 WHERE trim(p2.siteUrl) = trim(p.siteUrl) AND (p2.updatedAt > p.updatedAt OR (p2.updatedAt = p.updatedAt AND p2.rowid > p.rowid))) ORDER BY p.updatedAt DESC, p.rowid DESC LIMIT :limit OFFSET :offset"

    const val LATEST_PROJECT_COUNT_IN_DOMAIN = "SELECT COUNT(*) FROM projects p WHERE p.domainKey = :domain AND NOT EXISTS (SELECT 1 FROM projects p2 WHERE trim(p2.siteUrl) = trim(p.siteUrl) AND (p2.updatedAt > p.updatedAt OR (p2.updatedAt = p.updatedAt AND p2.rowid > p.rowid)))"

    const val LATEST_ONLY_IN_DOMAIN = "SELECT p.id AS id, p.name AS name, p.siteUrl AS siteUrl, p.stage AS stage, p.createdAt AS createdAt, p.updatedAt AS updatedAt, p.domainKey AS domainKey FROM projects p WHERE p.domainKey = :domain AND NOT EXISTS (SELECT 1 FROM projects p2 WHERE trim(p2.siteUrl) = trim(p.siteUrl) AND (p2.updatedAt > p.updatedAt OR (p2.updatedAt = p.updatedAt AND p2.rowid > p.rowid))) ORDER BY p.updatedAt DESC, p.rowid DESC LIMIT 1"

    const val VERSION_COUNTS_FOR_URLS = "SELECT trim(siteUrl) AS siteUrl, COUNT(*) AS versionCount FROM projects WHERE trim(siteUrl) IN (:urls) GROUP BY trim(siteUrl)"
}
