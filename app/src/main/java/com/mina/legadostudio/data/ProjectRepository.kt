package com.mina.legadostudio.data

import com.mina.legadostudio.data.db.ProjectEntity
import com.mina.legadostudio.data.db.ProjectGroupMember
import com.mina.legadostudio.data.db.ProjectSummary
import com.mina.legadostudio.data.db.SourceRevisionEntity
import com.mina.legadostudio.data.db.StudioDao
import com.mina.legadostudio.domain.SourceDedupeAnalyzer
import com.mina.legadostudio.mcp.SourceListGrouping
import kotlinx.coroutines.flow.Flow

class ProjectRepository(private val dao: StudioDao) {
    fun observe(): Flow<List<ProjectEntity>> = dao.observeProjects()
    suspend fun list(): List<ProjectEntity> = dao.allProjects()
    suspend fun listSummaries(): List<ProjectSummary> = dao.allProjectSummaries()
    suspend fun listSummaries(limit: Int, offset: Int): List<ProjectSummary> = dao.projectSummaries(limit, offset)
    suspend fun listSummariesByNameOrUrl(query: String, limit: Int, offset: Int): List<ProjectSummary> =
        dao.projectSummariesByNameOrUrl(likeContains(query), limit, offset)
    suspend fun count(): Int = dao.projectCount()
    suspend fun countByNameOrUrl(query: String): Int = dao.projectCountByNameOrUrl(likeContains(query))
    suspend fun countBySiteUrl(url: String): Int = dao.projectCountBySiteUrl(url.trim())
    suspend fun listBySiteUrl(url: String): List<ProjectEntity> = dao.projectsBySiteUrl(url.trim())
    suspend fun versionCounts(): Map<String, Int> = dao.projectVersionCounts().associate { it.siteUrl to it.versionCount }
    suspend fun versionCountsForUrls(urls: List<String>): Map<String, Int> {
        val keys = urls.map { it.trim() }.distinct()
        if (keys.isEmpty()) return emptyMap()
        return keys.chunked(900).flatMap { dao.projectVersionCountsForUrls(it) }.associate { it.siteUrl to it.versionCount }
    }

    /**
     * 无搜索时按 domainKey 在 SQL 层分组、排序、分页，只取当前页组的成员与计数，不读全库摘要。
     * 有搜索时必须走 [SourceListGrouping.filterByListQuery]（Unicode 大小写不敏感 contains），
     * SQLite LIKE COLLATE NOCASE 无法保持原语义，因此该路径仍会读全部摘要再在内存过滤。
     */
    suspend fun listGroupedSources(
        query: String?,
        latestOnly: Boolean,
        groupOffset: Int,
        groupLimit: Int,
        itemLimit: Int,
    ): SourceListGrouping.GroupPage {
        if (query != null) {
            return SourceListGrouping.pageGroups(dao.allProjectSummaries(), query, latestOnly, groupOffset, groupLimit, itemLimit)
        }
        val groups = if (latestOnly) dao.latestDomainGroups(groupLimit, groupOffset) else dao.domainGroups(groupLimit, groupOffset)
        val groupTotal = if (latestOnly) dao.latestDomainGroupCount() else dao.domainGroupCount()
        val sourceTotal = if (latestOnly) dao.latestProjectCount() else dao.projectCount()
        val members = summariesInDomains(groups.map { it.domainKey }, latestOnly, itemLimit)
        return SourceListGrouping.assembleGroupPage(groups, members, groupTotal, sourceTotal, groupOffset, groupLimit, itemLimit)
    }

    /**
     * 指定域名分组的条目分页：无搜索时只读该组当前页成员；有搜索时仍为 Unicode 语义全摘要过滤。
     * 历史展开（offset>=20）走此路径，可取完超过每页 20 条的全部版本。
     */
    suspend fun listDomainItems(
        query: String?,
        latestOnly: Boolean,
        domain: String,
        itemOffset: Int,
        itemLimit: Int,
    ): SourceListGrouping.DomainItemPage {
        if (query != null) {
            return SourceListGrouping.pageDomainItems(dao.allProjectSummaries(), query, latestOnly, domain, itemOffset, itemLimit)
        }
        val items = if (latestOnly) {
            dao.latestProjectSummariesInDomain(domain, itemLimit, itemOffset)
        } else {
            dao.projectSummariesInDomain(domain, itemLimit, itemOffset)
        }.map { it.toSummary() }
        val total = if (latestOnly) dao.latestProjectCountInDomain(domain) else dao.projectCountInDomain(domain)
        val latest = if (latestOnly) dao.latestOnlyInDomain(domain) else dao.latestInDomain(domain)
        val groupTotal = if (latestOnly) dao.latestDomainGroupCount() else dao.domainGroupCount()
        val sourceTotal = if (latestOnly) dao.latestProjectCount() else dao.projectCount()
        return SourceListGrouping.DomainItemPage(
            domain = domain,
            items = items,
            total = total,
            latest = latest?.toSummary(),
            hasMore = itemOffset + items.size < total,
            offset = itemOffset,
            limit = itemLimit,
            groupTotal = groupTotal,
            sourceTotal = sourceTotal,
        )
    }

    private suspend fun summariesInDomains(domains: List<String>, latestOnly: Boolean, itemLimit: Int): Map<String, List<ProjectGroupMember>> {
        if (domains.isEmpty()) return emptyMap()
        val cap = itemLimit.coerceAtLeast(1)
        // 每组单独 LIMIT，避免某一域名下版本极多时一次 IN 把该组全部摘要读出。
        return domains.associateWith { key ->
            if (latestOnly) dao.latestProjectSummariesInDomain(key, cap, 0)
            else dao.projectSummariesInDomain(key, cap, 0)
        }
    }

    /**
     * 保存身份候选：按 identityKey 精确取同桶行，并并入尚未回填（空键）的行以免漏判。
     * 不做全表 sourceJson 扫描；空键集在迁移后应为空。
     */
    suspend fun listByIdentityKey(key: String): List<ProjectEntity> {
        val direct = dao.projectsByIdentityKey(key)
        val pending = dao.projectsWithBlankIdentityKey()
        if (pending.isEmpty()) return direct
        val extra = pending.filter { SourceListGrouping.identityKey(it.siteUrl, it.sourceJson) == key }
        if (extra.isEmpty()) return direct
        return (direct + extra).distinctBy { it.id }
    }

    suspend fun get(id: String): ProjectEntity? = dao.project(id)
    suspend fun save(value: ProjectEntity): ProjectEntity {
        val old = dao.project(value.id)
        val next = annotate(value.copy(updatedAt = System.currentTimeMillis()))
        dao.saveProject(next)
        if (old?.sourceJson != next.sourceJson) dao.addRevision(SourceRevisionEntity(projectId = next.id, sourceJson = next.sourceJson, note = next.stage))
        return next
    }
    suspend fun delete(ids: List<String>): Int = if (ids.isEmpty()) 0 else dao.deleteProjects(ids.distinct())
    suspend fun deleteFromSnapshot(expected: List<ProjectEntity>, ids: List<String>): Int =
        dao.deleteProjectsFromSnapshot(expected, ids)
    suspend fun export(id: String): String = dao.project(id)?.sourceJson ?: error("项目不存在")

    /** 保守去重扫描入口（纯函数包装）：只出报告，绝不删数据。供 MCP/UI 稍后接线。 */
    suspend fun dedupeReport(): SourceDedupeAnalyzer.DedupeReport =
        SourceDedupeAnalyzer.analyze(dao.allProjects())

    /** SQLite LIKE 子串模式：拉丁 COLLATE NOCASE，中文按字面包含；转义用户输入中的通配符。 */
    private fun likeContains(query: String): String =
        "%" + query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"

    private fun annotate(value: ProjectEntity): ProjectEntity = value.copy(
        domainKey = SourceListGrouping.domainKey(value.siteUrl),
        identityKey = SourceListGrouping.identityKey(value.siteUrl, value.sourceJson),
    )
}
