package com.mina.legadostudio.domain

import android.content.Context
import androidx.annotation.Keep
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonArray
import java.net.URI

/**
 * 语料索引匹配结果
 */
@Keep
data class CorpusMatch(
    val i: Int,
    val domain: String,
    val name: String,
    val type: Int,
    val family: String,
    val flags: Int,
)

/**
 * 族元数据
 */
@Keep
data class CorpusFamilyMeta(
    val family: String,
    val type: Int,
    val searchMethod: String,
    val count: Int,
    val shardBytes: Int,
    val exemplars: List<String>,
)

/**
 * 语料纯逻辑索引类（便于离线及单元测试）
 */
class CorpusIndex(
    indexJson: String,
    private val shardReader: suspend (fid: String) -> String?,
) {
    private data class IndexedRecord(
        val rec: CorpusMatch,
        val domainLower: String,
        val nameLower: String,
    )

    private val records: List<IndexedRecord>
    private val families: Map<String, CorpusFamilyMeta>

    init {
        val root = JsonParser.parseString(indexJson).asJsonObject
        val recArray = root.getAsJsonArray("rec")
        val recList = ArrayList<IndexedRecord>(recArray.size())
        for (elem in recArray) {
            val obj = elem.asJsonObject
            val rec = CorpusMatch(
                i = obj.get("i")?.asInt ?: 0,
                domain = obj.get("d")?.asString.orEmpty(),
                name = obj.get("n")?.asString.orEmpty(),
                type = obj.get("t")?.asInt ?: 0,
                family = obj.get("f")?.asString.orEmpty(),
                flags = obj.get("g")?.asInt ?: 0,
            )
            recList.add(IndexedRecord(rec, rec.domain.lowercase(), rec.name.lowercase()))
        }
        records = recList

        val famObj = root.getAsJsonObject("fam")
        val famMap = LinkedHashMap<String, CorpusFamilyMeta>()
        if (famObj != null) {
            for ((fid, node) in famObj.entrySet()) {
                val fObj = node.asJsonObject
                val exList = mutableListOf<String>()
                fObj.getAsJsonArray("ex")?.forEach {
                    exList.add(it.asString)
                }
                famMap[fid] = CorpusFamilyMeta(
                    family = fid,
                    type = fObj.get("t")?.asInt ?: 0,
                    searchMethod = fObj.get("m")?.asString.orEmpty(),
                    count = fObj.get("c")?.asInt ?: 0,
                    shardBytes = fObj.get("s")?.asInt ?: 0,
                    exemplars = exList,
                )
            }
        }
        families = famMap
    }

    /** 语料书源总数（rec 条数）。 */
    val sourceCount: Int get() = records.size

    /** 模板族总数。 */
    val familyCount: Int get() = families.size

    /**
     * 规范化用户查询，转小写、去空白、去协议前缀和路径
     */
    fun normalizeQuery(query: String): String {
        var q = query.trim().lowercase()
        if (q.isEmpty()) return ""
        // 去除协议头
        if (q.contains("://")) {
            q = q.substringAfter("://")
        }
        // 去除路径和参数
        val slashIdx = q.indexOf('/')
        if (slashIdx != -1) {
            q = q.substring(0, slashIdx)
        }
        val qIdx = q.indexOf('?')
        if (qIdx != -1) {
            q = q.substring(0, qIdx)
        }
        val portIdx = q.indexOf(':')
        if (portIdx != -1) {
            q = q.substring(0, portIdx)
        }
        return q.trim()
    }

    /**
     * 搜索书源语料
     * 排序优先级：
     * 1. 域名精确命中 (domain == query)
     * 2. 域名后缀命中 (query 是 domain 后缀，如 .example.com 或结尾对齐)
     * 3. 域名包含 (domain 包含 query)
     * 4. 名称包含 (name 包含 query, 不区分大小写)
     */
    fun match(query: String, limit: Int = 20): List<CorpusMatch> {
        val cleanQuery = normalizeQuery(query)
        if (cleanQuery.isEmpty()) return emptyList()

        val exactMatches = mutableListOf<CorpusMatch>()
        val suffixMatches = mutableListOf<CorpusMatch>()
        val domainContains = mutableListOf<CorpusMatch>()
        val nameContains = mutableListOf<CorpusMatch>()

        for (row in records) {
            val d = row.domainLower
            val n = row.nameLower

            when {
                d == cleanQuery -> exactMatches.add(row.rec)
                d.endsWith(".$cleanQuery") || (cleanQuery.contains('.') && d.endsWith(cleanQuery)) -> suffixMatches.add(row.rec)
                d.contains(cleanQuery) -> domainContains.add(row.rec)
                n.contains(cleanQuery) -> nameContains.add(row.rec)
            }
        }

        val result = ArrayList<CorpusMatch>(limit)
        fun addAllUntilLimit(list: List<CorpusMatch>) {
            for (item in list) {
                if (result.size >= limit) return
                result.add(item)
            }
        }

        addAllUntilLimit(exactMatches)
        addAllUntilLimit(suffixMatches)
        addAllUntilLimit(domainContains)
        addAllUntilLimit(nameContains)

        return result
    }

    /**
     * 获取指定族样例 ID 列表
     */
    fun familyExemplars(fid: String): List<String> {
        return families[fid]?.exemplars.orEmpty()
    }

    /**
     * 获取指定族元数据
     */
    fun familyMeta(fid: String): CorpusFamilyMeta? {
        return families[fid]
    }

    /**
     * 根据书源全局序号 i 获取所属族 ID。
     * 位置命中必须校验全局序号一致：rec 数组一旦被过滤或重排，位置不再等价于 i，错位时回退按序号查找。
     */
    fun sourceFamily(i: Int): String? {
        if (i in records.indices && records[i].rec.i == i) {
            return records[i].rec.family
        }
        return records.firstOrNull { it.rec.i == i }?.rec?.family
    }

    /**
     * 获取指定书源的完整清洗后 JSON 文本
     */
    suspend fun sourceJson(i: Int): String? {
        val targetFid = sourceFamily(i) ?: return null
        val targetSid = "i$i"

        val shardText = shardReader(targetFid) ?: return null
        try {
            val root = JsonParser.parseString(shardText).asJsonObject
            val idsArray = root.getAsJsonArray("ids") ?: return null
            val nodesArray = root.getAsJsonArray("n") ?: return null

            for (idx in 0 until idsArray.size()) {
                if (idsArray.get(idx).asString == targetSid) {
                    return nodesArray.get(idx).toString()
                }
            }
        } catch (_: Exception) {
            return null
        }
        return null
    }
}

/**
 * 合并多分片文本为单一分片结构。
 * 输入：同一族的各 part 文本（顺序任意，函数内部按 "p" 字段/文件名序号排序），每个 part 为
 * {"f":..,"p":..,"ids":[...],"n":[...]}；输出：{"f":fid,"ids":[合并...],"n":[合并...]} 的 JSON 字符串。
 * 无法解析的 part 跳过；全部失败返回 null。
 */
fun mergeShardParts(fid: String, partTexts: List<String>): String? {
    if (partTexts.isEmpty()) return null

    val parsed = partTexts.mapNotNull { text ->
        try {
            JsonParser.parseString(text).asJsonObject
        } catch (_: Exception) {
            null
        }
    }

    if (parsed.isEmpty()) return null

    val sorted = parsed.sortedBy { obj ->
        val p = obj.get("p")
        if (p != null && p.isJsonPrimitive && p.asJsonPrimitive.isNumber) {
            p.asInt
        } else {
            Int.MAX_VALUE
        }
    }

    val mergedIds = JsonArray()
    val mergedN = JsonArray()

    for (obj in sorted) {
        val ids = obj.getAsJsonArray("ids")
        val n = obj.getAsJsonArray("n")
        if (ids == null || n == null) continue
        if (ids.size() != n.size()) continue
        for (i in 0 until ids.size()) {
            mergedIds.add(ids.get(i))
            mergedN.add(n.get(i))
        }
    }

    if (mergedIds.size() == 0) return null

    val result = JsonObject()
    result.addProperty("f", fid)
    result.add("ids", mergedIds)
    result.add("n", mergedN)
    return result.toString()
}

/**
 * Android 语料仓库薄壳
 */
class CorpusRepository(private val context: Context) {
    private val shardFileNames: List<String> by lazy {
        try {
            context.assets.list("corpus/shards")?.sorted().orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private val index: CorpusIndex by lazy {
        val indexText = context.assets.open("corpus/index.json").bufferedReader().use { it.readText() }
        CorpusIndex(indexText) { fid ->
            readShardText(fid)
        }
    }

    /**
     * 读取指定分片文本，处理普通分片与可能拆分的多分片
     */
    private fun readShardText(fid: String): String? {
        val directName = "$fid.json"
        if (directName in shardFileNames) {
            return runCatching {
                context.assets.open("corpus/shards/$directName").bufferedReader().use { it.readText() }
            }.getOrNull()
        }

        val partNames = shardFileNames
            .filter { it.startsWith("$fid-") && it.endsWith(".json") }
            .map { name ->
                val numStr = name.substringAfter("$fid-").removeSuffix(".json")
                name to numStr.toIntOrNull()
            }
            .filter { it.second != null }
            .sortedBy { it.second }
            .map { it.first }

        if (partNames.isEmpty()) return null

        val partTexts = partNames.mapNotNull { partName ->
            runCatching {
                context.assets.open("corpus/shards/$partName").bufferedReader().use { it.readText() }
            }.getOrNull()
        }

        return mergeShardParts(fid, partTexts)
    }

    val sourceCount: Int get() = index.sourceCount

    val familyCount: Int get() = index.familyCount

    fun match(query: String, limit: Int = 20): List<CorpusMatch> = index.match(query, limit)

    fun familyExemplars(fid: String): List<String> = index.familyExemplars(fid)

    fun familyMeta(fid: String): CorpusFamilyMeta? = index.familyMeta(fid)

    fun sourceFamily(i: Int): String? = index.sourceFamily(i)

    suspend fun sourceJson(i: Int): String? = index.sourceJson(i)
}
