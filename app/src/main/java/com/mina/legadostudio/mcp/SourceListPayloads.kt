package com.mina.legadostudio.mcp

import com.mina.legadostudio.data.db.ProjectSummary

/** list_sources 分组/组内页的 JSON 成形，供工具实现与回归测试共用。 */
internal object SourceListPayloads {
    fun listedMap(item: ProjectSummary, counts: Map<String, Int>) = linkedMapOf(
        "projectId" to item.id,
        "bookSourceName" to item.name,
        "bookSourceUrl" to item.siteUrl,
        "stage" to item.stage,
        "createdAt" to item.createdAt,
        "updatedAt" to item.updatedAt,
        "versionCount" to (counts[item.siteUrl.trim()] ?: 1),
    )

    fun groupedPage(
        page: SourceListGrouping.GroupPage,
        counts: Map<String, Int>,
        query: String?,
        latestOnly: Boolean,
    ) = linkedMapOf<String, Any?>(
        "groupByDomain" to true,
        "groups" to page.groups.map { group ->
            linkedMapOf(
                "domain" to group.domain,
                "total" to group.total,
                "latest" to listedMap(group.latest, counts),
                "items" to group.items.map { listedMap(it, counts) },
            )
        },
        "groupTotal" to page.groupTotal,
        "sourceTotal" to page.sourceTotal,
        "total" to page.sourceTotal,
        "offset" to page.offset,
        "limit" to page.limit,
        "hasMore" to page.hasMore,
        "query" to query,
        "latestOnly" to latestOnly,
        "collapseIdentical" to false,
        "collapsedAway" to 0,
        "items" to page.groups.flatMap { group -> group.items.map { listedMap(it, counts) } },
        "hint" to "groupByDomain=true：limit/offset 按域名组分页，items 为当前页各组预带摘要；指定 domain 继续取该组后续条目。扁平分页请去掉该参数。",
    )

    fun domainPage(
        page: SourceListGrouping.DomainItemPage,
        counts: Map<String, Int>,
        query: String?,
        latestOnly: Boolean,
    ) = linkedMapOf<String, Any?>(
        "groupByDomain" to true,
        "domain" to page.domain,
        "items" to page.items.map { listedMap(it, counts) },
        "total" to page.total,
        "offset" to page.offset,
        "limit" to page.limit,
        "hasMore" to page.hasMore,
        "query" to query,
        "latestOnly" to latestOnly,
        "groupTotal" to page.groupTotal,
        "sourceTotal" to page.sourceTotal,
        "latest" to page.latest?.let { listedMap(it, counts) },
    )
}
