package com.mina.legadostudio.mcp

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.mina.legadostudio.data.db.DomainGroupCount
import com.mina.legadostudio.data.db.ProjectGroupMember
import com.mina.legadostudio.data.db.ProjectSummary
import com.mina.legadostudio.domain.SourceDedupeAnalyzer
import java.net.URI

/**
 * 书源列表按域名分组与身份键：必须与 web-ui `sourceDomain` / `decideSave` 桶键一致。
 * 纯函数，供 SQL 回填、list_sources(groupByDomain) 与保存候选查询共用。
 */
object SourceListGrouping {
    const val UNKNOWN_DOMAIN = "未识别域名"
    const val DEFAULT_GROUP_ITEM_LIMIT = 20
    const val MAX_GROUP_ITEM_LIMIT = 200

    private val compoundSuffixes = setOf(
        "com.cn", "net.cn", "org.cn", "gov.cn", "edu.cn",
        "co.uk", "org.uk", "com.au", "co.jp", "com.hk", "com.tw",
    )
    private val ipv4 = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

    /** 与 web-ui/src/lib/source-groups.js 的 sourceDomain 对齐。 */
    fun domainKey(siteUrl: String): String {
        val raw = siteUrl.trim()
        if (raw.isEmpty()) return UNKNOWN_DOMAIN
        return try {
            val typed = if (raw.contains(':')) raw else "https://$raw"
            val uri = URI(typed)
            val scheme = uri.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") return raw
            var host = uri.host?.trim().orEmpty()
            if (host.isEmpty()) {
                // java.net.URI 对部分 IPv6 字面量不填 host，退回 authority。
                host = uri.authority?.substringBefore(']')?.trim()?.removePrefix("[")?.orEmpty()
                    ?: ""
            }
            host = host.removePrefix("[").removeSuffix("]").trim('.')
            host = host.lowercase()
            if (host.isEmpty()) return raw
            if (host == "localhost" || host.matches(ipv4) || host.contains(':')) return host
            val parts = host.split('.')
            val suffix = parts.takeLast(2).joinToString(".")
            when {
                parts.size <= 2 -> host
                suffix in compoundSuffixes -> parts.takeLast(3).joinToString(".")
                else -> parts.takeLast(2).joinToString(".")
            }
        } catch (_: Exception) {
            raw
        }
    }

    /** 与 [McpSourceTools.decideSave] 的身份桶键一致。 */
    fun identityKey(siteUrl: String, sourceJson: String): String {
        val obj = runCatching { JsonParser.parseString(sourceJson).asJsonObject }.getOrNull()
            ?: return "s:${siteUrl.trim()}"
        return identityKey(obj, siteUrl)
    }

    fun identityKey(obj: JsonObject, siteUrlFallback: String = ""): String {
        val bookSourceUrl = obj.get("bookSourceUrl")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
        val canonical = SourceDedupeAnalyzer.canonicalUrlOf(bookSourceUrl)
        return when {
            !canonical.isNullOrEmpty() -> "u:$canonical"
            bookSourceUrl.isNotBlank() -> "r:$bookSourceUrl"
            else -> "s:${siteUrlFallback.trim()}"
        }
    }

    fun latestOnly(items: List<ProjectSummary>): List<ProjectSummary> =
        items.groupBy { it.siteUrl.trim() }.values
            .map { group -> group.maxByOrNull { it.updatedAt }!! }
            .sortedByDescending { it.updatedAt }

    fun filterByListQuery(items: List<ProjectSummary>, query: String?): List<ProjectSummary> {
        if (query == null) return items
        return items.filter { it.name.contains(query, ignoreCase = true) || it.siteUrl.contains(query, ignoreCase = true) }
    }

    data class Group(
        val domain: String,
        val items: List<ProjectSummary>,
        val total: Int,
        val latest: ProjectSummary,
    )

    /** 与前端 groupSources 相同：按域名分桶，组内与组间均按 updatedAt 倒序。 */
    fun groupSources(items: List<ProjectSummary>): List<Group> {
        val domains = LinkedHashMap<String, MutableList<ProjectSummary>>()
        for (row in items) {
            domains.getOrPut(domainKey(row.siteUrl)) { mutableListOf() }.add(row)
        }
        return domains.map { (domain, members) ->
            val sorted = members.sortedByDescending { it.updatedAt }
            Group(domain, sorted, sorted.size, sorted.first())
        }.sortedByDescending { it.latest.updatedAt }
    }

    data class GroupPage(
        val groups: List<Group>,
        val groupTotal: Int,
        val sourceTotal: Int,
        val hasMore: Boolean,
        val offset: Int,
        val limit: Int,
    )

    data class DomainItemPage(
        val domain: String,
        val items: List<ProjectSummary>,
        val total: Int,
        val latest: ProjectSummary?,
        val hasMore: Boolean,
        val offset: Int,
        val limit: Int,
        val groupTotal: Int,
        val sourceTotal: Int,
    )


    /**
     * 把 SQL 分组页（已按 latestAt, domainKey 排序）与每组已 LIMIT 的成员装配为 [GroupPage]。
     * 组大小用 SQL total，不因只预带前 itemLimit 条而缩小。
     */
    fun assembleGroupPage(
        groupRows: List<DomainGroupCount>,
        members: Map<String, List<ProjectGroupMember>>,
        groupTotal: Int,
        sourceTotal: Int,
        groupOffset: Int,
        groupLimit: Int,
        itemLimit: Int,
    ): GroupPage {
        val cap = itemLimit.coerceAtLeast(1)
        val groups = groupRows.map { row ->
            val sorted = members[row.domainKey].orEmpty()
                .map { it.toSummary() }
                .sortedByDescending { it.updatedAt }
            require(sorted.isNotEmpty()) { "domainKey=${row.domainKey} 分组计数为 ${row.total} 但没有成员" }
            Group(row.domainKey, sorted.take(cap), row.total, sorted.first())
        }
        return GroupPage(
            groups = groups,
            groupTotal = groupTotal,
            sourceTotal = sourceTotal,
            hasMore = groupOffset + groups.size < groupTotal,
            offset = groupOffset,
            limit = groupLimit,
        )
    }

    /**
     * 先 query/latestOnly 过滤，再按域名分组，再对组做 offset/limit。
     * 每个返回组只带前 [itemLimit] 条（已按更新时间倒序，第一条即 latest）。
     */
    fun pageGroups(
        items: List<ProjectSummary>,
        query: String?,
        latestOnly: Boolean,
        groupOffset: Int,
        groupLimit: Int,
        itemLimit: Int,
    ): GroupPage {
        val viewed = prepare(items, query, latestOnly)
        val allGroups = groupSources(viewed)
        val page = allGroups.drop(groupOffset).take(groupLimit)
        val capped = page.map { group ->
            val slice = group.items.take(itemLimit.coerceAtLeast(1))
            group.copy(items = slice)
        }
        return GroupPage(
            groups = capped,
            groupTotal = allGroups.size,
            sourceTotal = viewed.size,
            hasMore = groupOffset + capped.size < allGroups.size,
            offset = groupOffset,
            limit = groupLimit,
        )
    }

    fun pageDomainItems(
        items: List<ProjectSummary>,
        query: String?,
        latestOnly: Boolean,
        domain: String,
        itemOffset: Int,
        itemLimit: Int,
    ): DomainItemPage {
        val viewed = prepare(items, query, latestOnly)
        val allGroups = groupSources(viewed)
        val group = allGroups.find { it.domain == domain }
        val members = group?.items.orEmpty()
        val page = members.drop(itemOffset).take(itemLimit)
        return DomainItemPage(
            domain = domain,
            items = page,
            total = members.size,
            latest = group?.latest,
            hasMore = itemOffset + page.size < members.size,
            offset = itemOffset,
            limit = itemLimit,
            groupTotal = allGroups.size,
            sourceTotal = viewed.size,
        )
    }

    private fun prepare(items: List<ProjectSummary>, query: String?, latestOnly: Boolean): List<ProjectSummary> {
        val ordered = items.sortedByDescending { it.updatedAt }
        val folded = if (latestOnly) latestOnly(ordered) else ordered
        return filterByListQuery(folded, query)
    }
}
