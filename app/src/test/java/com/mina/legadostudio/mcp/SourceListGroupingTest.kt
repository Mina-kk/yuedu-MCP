package com.mina.legadostudio.mcp

import com.mina.legadostudio.data.db.ProjectEntity
import com.mina.legadostudio.data.db.ProjectSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceListGroupingTest {

    private fun summary(id: String, url: String, name: String = id, updatedAt: Long = 0, stage: String = "VALIDATED") =
        ProjectSummary(id, name, url, stage, createdAt = updatedAt, updatedAt = updatedAt)

    @Test fun domainKeyMatchesRegistrableAndSpecialHosts() {
        assertEquals("未识别域名", SourceListGrouping.domainKey(""))
        assertEquals("example.com", SourceListGrouping.domainKey("https://a.example.com/path"))
        assertEquals("example.com.cn", SourceListGrouping.domainKey("https://www.foo.example.com.cn"))
        assertEquals("co.jp", SourceListGrouping.domainKey("https://co.jp"))
        assertEquals("localhost", SourceListGrouping.domainKey("http://localhost:8080/x"))
        assertEquals("1.2.3.4", SourceListGrouping.domainKey("http://1.2.3.4/a"))
        assertEquals("example.com", SourceListGrouping.domainKey("a.example.com"))
        assertEquals("not a url", SourceListGrouping.domainKey("not a url"))
    }

    @Test fun identityKeyUsesCanonicalUrlAndDoesNotMergeSlash() {
        val a = """{"bookSourceUrl":"https://h.com/x"}"""
        val b = """{"bookSourceUrl":"https://h.com/x/"}"""
        val c = """{"bookSourceUrl":"https://H.COM/x"}"""
        assertEquals(SourceListGrouping.identityKey("https://h.com/x", a), SourceListGrouping.identityKey("https://H.COM/x", c))
        assertTrue(SourceListGrouping.identityKey("https://h.com/x", a) != SourceListGrouping.identityKey("https://h.com/x/", b))
        assertEquals("s:https://orphan", SourceListGrouping.identityKey("https://orphan", "not-json"))
    }

    @Test fun groupPagesDoNotDropOrDuplicateAcrossPages() {
        val items = (0 until 25).map { i -> summary("p$i", "https://site-$i.example", updatedAt = i.toLong()) }
        val first = SourceListGrouping.pageGroups(items, query = null, latestOnly = false, groupOffset = 0, groupLimit = 20, itemLimit = 20)
        val second = SourceListGrouping.pageGroups(items, query = null, latestOnly = false, groupOffset = 20, groupLimit = 20, itemLimit = 20)
        assertEquals(25, first.groupTotal)
        assertEquals(25, first.sourceTotal)
        assertTrue(first.hasMore)
        assertFalse(second.hasMore)
        assertEquals(20, first.groups.size)
        assertEquals(5, second.groups.size)
        val ids = (first.groups + second.groups).flatMap { g -> g.items.map { it.id } }
        assertEquals(25, ids.size)
        assertEquals(25, ids.toSet().size)
        // 最新的 site-24 应在第一页（updatedAt 最大）
        assertEquals("p24", first.groups.first().latest.id)
    }

    @Test fun searchAndLatestOnlyChangeGroupMembership() {
        val items = listOf(
            summary("old", "https://a.example/x", name = "旧版", updatedAt = 1),
            summary("new", "https://a.example/x", name = "新版", updatedAt = 2),
            summary("other", "https://b.example/y", name = "其它", updatedAt = 3),
        )
        val latest = SourceListGrouping.pageGroups(items, query = null, latestOnly = true, groupOffset = 0, groupLimit = 20, itemLimit = 20)
        assertEquals(2, latest.sourceTotal)
        assertEquals(setOf("new", "other"), latest.groups.flatMap { it.items.map { s -> s.id } }.toSet())
        val q = SourceListGrouping.pageGroups(items, query = "新", latestOnly = false, groupOffset = 0, groupLimit = 20, itemLimit = 20)
        assertEquals(1, q.sourceTotal)
        assertEquals("new", q.groups.single().latest.id)
        val caseInsensitive = SourceListGrouping.filterByListQuery(items, "EXAMPLE")
        assertEquals(3, caseInsensitive.size)
    }

    @Test fun decideSaveOnIdentityCandidatesMatchesFullScan() {
        fun entity(id: String, url: String, json: String, updatedAt: Long) = ProjectEntity(
            id, "n", url, json, "VALIDATED", "", updatedAt, updatedAt,
        )
        val now = 1000L
        val keep = """{"bookSourceName":"n","bookSourceUrl":"https://h.com/x"}"""
        val other = """{"bookSourceName":"n","bookSourceUrl":"https://h.com/x","searchUrl":"/s"}"""
        val unrelated = """{"bookSourceName":"z","bookSourceUrl":"https://other.com/z"}"""
        val all = listOf(
            entity("a", "https://h.com/x", keep, 10),
            entity("b", "https://h.com/x", other, 20),
            entity("c", "https://other.com/z", unrelated, 30),
        )
        val obj = com.google.gson.JsonParser.parseString("""{"bookSourceName":"n","bookSourceUrl":"https://H.com/x"}""").asJsonObject
        val key = SourceListGrouping.identityKey(obj, "https://H.com/x")
        val candidates = all.filter { SourceListGrouping.identityKey(it.siteUrl, it.sourceJson) == key }
        assertEquals(listOf("a", "b"), candidates.map { it.id })
        val fromAll = McpSourceTools.decideSave(obj, false, all, now)
        val fromCandidates = McpSourceTools.decideSave(obj, false, candidates, now)
        assertEquals(fromAll.identityKey, fromCandidates.identityKey)
        assertEquals(fromAll.conflicts.toSet(), fromCandidates.conflicts.toSet())
        assertEquals(fromAll.note, fromCandidates.note)
        assertTrue(fromAll is McpSourceTools.SaveDecision.NewVersion)
        assertTrue(fromCandidates is McpSourceTools.SaveDecision.NewVersion)
        val overwriteAll = McpSourceTools.decideSave(
            com.google.gson.JsonParser.parseString(keep).asJsonObject, false, all, now
        )
        val overwriteCandidates = McpSourceTools.decideSave(
            com.google.gson.JsonParser.parseString(keep).asJsonObject, false, candidates, now
        )
        assertTrue(overwriteAll is McpSourceTools.SaveDecision.Overwrite)
        assertEquals(overwriteAll.project.id, overwriteCandidates.project.id)
        assertEquals("a", overwriteAll.project.id)
    }

    @Test fun identityKeyMatchesDecideSaveAndExistingRowSemantics() {
        fun incoming(json: String, fallback: String = ""): Pair<String, String> {
            val obj = com.google.gson.JsonParser.parseString(json).asJsonObject
            val decided = McpSourceTools.decideSave(obj, false, emptyList(), 1L).identityKey
            return SourceListGrouping.identityKey(obj, fallback) to decided
        }
        fun existing(siteUrl: String, json: String) = SourceListGrouping.identityKey(siteUrl, json)

        incoming("""{"bookSourceName":"n","bookSourceUrl":"https://h.com/x"}""").also { (k, d) ->
            assertEquals(k, d)
            assertTrue(k.startsWith("u:"))
        }
        incoming("""{"bookSourceName":"n","bookSourceUrl":""}""").also { (k, d) ->
            // 入站空 URL：decideSave 的 siteUrl 也来自 bookSourceUrl，桶是 "s:"。
            assertEquals("s:", k)
            assertEquals("s:", d)
        }
        // 已存行若 JSON URL 为空但列上仍有 siteUrl，键是 "s:$siteUrl"，与 decideSave 扫描既有行时一致。
        assertEquals("s:https://orphan", existing("https://orphan", """{"bookSourceName":"n","bookSourceUrl":""}"""))
        incoming("""{"bookSourceName":"n","bookSourceUrl":"not a url"}""").also { (k, d) ->
            assertEquals("r:not a url", k)
            assertEquals(k, d)
        }
        incoming("""{"bookSourceName":"n","bookSourceUrl":"javascript:void(0)"}""").also { (k, d) ->
            assertEquals("r:javascript:void(0)", k)
            assertEquals(k, d)
        }
        incoming("""{"bookSourceName":"n","bookSourceUrl":"https://user:pass@h.com/x"}""").also { (k, d) ->
            assertEquals("r:https://user:pass@h.com/x", k)
            assertEquals(k, d)
        }
        incoming("""{"bookSourceName":"n","bookSourceUrl":"ftp://h.com/x"}""").also { (k, d) ->
            assertEquals("r:ftp://h.com/x", k)
            assertEquals(k, d)
        }
        val slash = incoming("""{"bookSourceName":"n","bookSourceUrl":"https://h.com/x/"}""")
        val noSlash = incoming("""{"bookSourceName":"n","bookSourceUrl":"https://h.com/x"}""")
        assertTrue(slash.first != noSlash.first)
        val mixedCase = incoming("""{"bookSourceName":"n","bookSourceUrl":"https://H.COM/x"}""")
        assertEquals(noSlash.first, mixedCase.first)
        val tagged = incoming("""{"bookSourceName":"n","bookSourceUrl":"https://h.com/x#tag"}""")
        assertTrue(tagged.first.endsWith("#tag"))
        assertEquals("s:https://orphan", existing("https://orphan", "not-json"))
        assertEquals("s:https://orphan", existing("https://orphan", "[]"))
    }

    @Test fun historyExpandBeyondTwentyReturnsAllVersionsWithoutDuplicates() {
        val items = (1..45).map { i -> summary("v$i", "https://www.example.com/x", updatedAt = i.toLong()) } +
            summary("other", "https://www.other.com/y", updatedAt = 100)
        val p0 = SourceListGrouping.pageDomainItems(items, null, false, "example.com", 0, 20)
        val p1 = SourceListGrouping.pageDomainItems(items, null, false, "example.com", 20, 20)
        val p2 = SourceListGrouping.pageDomainItems(items, null, false, "example.com", 40, 20)
        assertEquals(45, p0.total)
        assertEquals(20, p0.items.size)
        assertEquals(20, p1.items.size)
        assertEquals(5, p2.items.size)
        assertTrue(p0.hasMore && p1.hasMore)
        assertFalse(p2.hasMore)
        val ids = (p0.items + p1.items + p2.items).map { it.id }
        assertEquals(45, ids.size)
        assertEquals(45, ids.toSet().size)
        assertEquals("v45", p0.latest?.id)
        assertEquals("v45", p1.latest?.id)
        val afterDelete = items.filter { it.id != "v45" }
        val d0 = SourceListGrouping.pageDomainItems(afterDelete, null, false, "example.com", 0, 20)
        val d1 = SourceListGrouping.pageDomainItems(afterDelete, null, false, "example.com", 20, 20)
        val d2 = SourceListGrouping.pageDomainItems(afterDelete, null, false, "example.com", 40, 20)
        val afterIds = (d0.items + d1.items + d2.items).map { it.id }
        assertEquals(44, afterIds.size)
        assertEquals(44, afterIds.toSet().size)
        assertEquals("v44", d0.latest?.id)
        assertFalse(afterIds.contains("v45"))
        val added = afterDelete + summary("v46", "https://www.example.com/x", updatedAt = 46)
        val s0 = SourceListGrouping.pageDomainItems(added, null, false, "example.com", 0, 20)
        assertEquals("v46", s0.latest?.id)
        assertEquals(45, s0.total)
    }

    @Test fun assembleGroupPageCapsItemsButKeepsSqlTotal() {
        val rows = listOf(
            com.mina.legadostudio.data.db.DomainGroupCount("example.com", 45, 45),
            com.mina.legadostudio.data.db.DomainGroupCount("other.com", 10, 2),
        )
        val members = mapOf(
            "example.com" to (1..20).map { i ->
                com.mina.legadostudio.data.db.ProjectGroupMember(
                    "v$i", "n", "https://www.example.com/x", "VALIDATED", i.toLong(), i.toLong(), "example.com"
                )
            },
            "other.com" to listOf(
                com.mina.legadostudio.data.db.ProjectGroupMember(
                    "o1", "n", "https://b.other.com/y", "VALIDATED", 10, 10, "other.com"
                ),
                com.mina.legadostudio.data.db.ProjectGroupMember(
                    "o2", "n", "https://c.other.com/z", "VALIDATED", 9, 9, "other.com"
                ),
            ),
        )
        val page = SourceListGrouping.assembleGroupPage(rows, members, groupTotal = 2, sourceTotal = 47, groupOffset = 0, groupLimit = 20, itemLimit = 20)
        assertEquals(2, page.groups.size)
        assertEquals(45, page.groups[0].total)
        assertEquals(20, page.groups[0].items.size)
        assertEquals("v20", page.groups[0].latest.id)
        assertEquals(47, page.sourceTotal)
        assertFalse(page.hasMore)
    }
}
