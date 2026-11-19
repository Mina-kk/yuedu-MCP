// Display-only counterpart of SourceCatalog / DomainKey. Rows remain untouched.
const compoundSuffixes = new Set(['com.cn', 'net.cn', 'org.cn', 'gov.cn', 'edu.cn', 'co.uk', 'org.uk', 'com.au', 'co.jp', 'com.hk', 'com.tw'])
export function sourceDomain(siteUrl) {
  const raw = String(siteUrl ?? '').trim()
  if (!raw) return '未识别域名'
  try {
    const url = new URL(raw.includes(':') ? raw : `https://${raw}`)
    if (!['http:', 'https:'].includes(url.protocol)) return raw
    const host = url.hostname.replace(/^\[|\]$/g, '').replace(/^\.+|\.+$/g, '').toLowerCase()
    if (!host) return raw
    if (host === 'localhost' || /^\d{1,3}(\.\d{1,3}){3}$/.test(host) || host.includes(':')) return host
    const parts = host.split('.')
    const suffix = parts.slice(-2).join('.')
    return parts.length <= 2 ? host : parts.slice(compoundSuffixes.has(suffix) ? -3 : -2).join('.')
  } catch { return raw }
}
export function groupSources(rows) {
  const domains = new Map()
  for (const row of rows) {
    const domain = sourceDomain(row.bookSourceUrl)
    if (!domains.has(domain)) domains.set(domain, [])
    domains.get(domain).push(row)
  }
  return [...domains].map(([domain, items]) => {
    items.sort((a, b) => (Number(b.updatedAt) || 0) - (Number(a.updatedAt) || 0))
    return { domain, items, total: items.length, latest: items[0] }
  }).sort((a, b) => (Number(b.latest.updatedAt) || 0) - (Number(a.latest.updatedAt) || 0))
}
// Source-list references use TaskContextStore.read: body is a UTF-16 character slice.
// Bound one referenced summary result, not the size of the user's source library.
const MAX_RESULT_CHARS = 8 * 1024 * 1024
export function listErrorMessage(data, text) {
  if (data && typeof data.error === 'string' && data.error) return data.error
  if (typeof text === 'string' && text.trim()) return text
  return ''
}
export function listCountsFromPayload(data) {
  if (!data || typeof data !== 'object') return null
  const sourceTotal = Number.isSafeInteger(data.sourceTotal) ? data.sourceTotal : (Number.isSafeInteger(data.total) ? data.total : null)
  const groupTotal = Number.isSafeInteger(data.groupTotal) ? data.groupTotal : null
  if (sourceTotal == null && groupTotal == null) return null
  return { sourceTotal, groupTotal }
}
export async function readSourceListResult(parsed, readResult, isCurrent = () => true) {
  function dataOf(response) {
    if (response.threw || response.isError) throw new Error(response.threw || listErrorMessage(response.data, response.text) || '书源列表读取失败')
    return response.data
  }
  const data = dataOf(parsed)
  if (data == null) throw new Error(parsed.text || '书源列表读取失败')
  if (data.error && !data.resultId && !data.resultContextId) throw new Error(listErrorMessage(data, parsed.text))
  if (!data?.resultId && !data?.resultContextId) return data
  const resultId = data.resultId
  const resultContextId = data.resultContextId
  const resultChars = Number(data.resultChars)
  const totalChars = data.totalChars == null ? resultChars : Number(data.totalChars)
  if (typeof resultId !== 'string' || !resultId || typeof resultContextId !== 'string' || !resultContextId || !Number.isSafeInteger(resultChars) || resultChars <= 0 || resultChars > MAX_RESULT_CHARS || totalChars !== resultChars) throw new Error('书源列表引用无效或超过读取上限')
  const chunks = []
  let offset = 0
  while (offset < resultChars) {
    if (!isCurrent()) return null
    const response = await readResult({ resultId, contextId: resultContextId, offset, limit: 6000 })
    if (!isCurrent()) return null
    const part = dataOf(response)
    if (!part || part.id !== resultId || part.contextId !== resultContextId || part.kind !== 'result' || part.found !== true || part.totalChars !== resultChars || part.offset !== offset || typeof part.body !== 'string' || !part.body.length || part.body.length > 6000 || !Number.isSafeInteger(part.nextOffset) || part.nextOffset !== offset + part.body.length || part.nextOffset > resultChars || part.hasMore !== (part.nextOffset < resultChars)) throw new Error('书源列表引用分片无效或未前进')
    chunks.push(part.body)
    offset = part.nextOffset
  }
  const raw = chunks.join('')
  if (raw.length !== resultChars) throw new Error('书源列表引用总长度不一致')
  try { return JSON.parse(raw) } catch { throw new Error('书源列表引用不是完整 JSON') }
}

// Validate every summary page before it can contribute to a complete UI group.
export function validateSourcePage(data, { total, offset, seen, limit }) {
  if (!data || !Array.isArray(data.items) || typeof data.hasMore !== 'boolean') throw new Error('书源列表分页格式错误')
  if (!Number.isSafeInteger(data.total) || data.total < 0 || (total !== null && total !== data.total)) throw new Error('书源列表总数无效或读取期间发生变化，请刷新')
  if (data.items.length > limit) throw new Error('书源列表分页超过请求上限')
  const batchIds = new Set()
  for (const row of data.items) {
    if (typeof row?.projectId !== 'string' || !row.projectId.trim() || seen.has(row.projectId) || batchIds.has(row.projectId)) throw new Error('书源列表分页重复或项目 ID 无效')
    batchIds.add(row.projectId)
  }
  const nextOffset = offset + data.items.length
  if (nextOffset > data.total || data.hasMore !== (nextOffset < data.total)) throw new Error('书源列表分页与总数不一致')
  if (data.hasMore && !data.items.length) throw new Error('书源列表分页未前进')
  return { items: data.items, total: data.total, hasMore: data.hasMore, nextOffset }
}

export function validateSourceGroupPage(data, { offset, limit }) {
  if (data?.resultId || data?.resultContextId) throw new Error('书源列表引用尚未展开')
  if (data?.error) throw new Error(listErrorMessage(data))
  if (!data || data.groupByDomain !== true || !Array.isArray(data.groups) || typeof data.hasMore !== 'boolean') {
    throw new Error('书源分组分页格式错误')
  }
  if (!Number.isSafeInteger(data.groupTotal) || data.groupTotal < 0) throw new Error('书源分组总数无效')
  if (!Number.isSafeInteger(data.sourceTotal) || data.sourceTotal < 0) throw new Error('书源条数无效')
  if (data.groups.length > limit) throw new Error('书源分组分页超过请求上限')
  const seen = new Set()
  for (const group of data.groups) {
    if (typeof group?.domain !== 'string' || !group.domain) throw new Error('书源分组域名无效')
    if (!Number.isSafeInteger(group.total) || group.total < 0 || !Array.isArray(group.items) || group.items.length > group.total) {
      throw new Error('书源分组条目无效')
    }
    if (!group.latest || typeof group.latest.projectId !== 'string' || !group.latest.projectId) throw new Error('书源分组缺少 latest')
    if (group.items.length && group.items[0].projectId !== group.latest.projectId) throw new Error('书源分组 latest 必须是组内最新一条')
    for (const row of group.items) {
      if (typeof row?.projectId !== 'string' || !row.projectId.trim() || seen.has(row.projectId)) throw new Error('书源分组分页重复或项目 ID 无效')
      seen.add(row.projectId)
    }
  }
  const nextOffset = offset + data.groups.length
  if (nextOffset > data.groupTotal || data.hasMore !== (nextOffset < data.groupTotal)) throw new Error('书源分组分页与总数不一致')
  if (data.hasMore && !data.groups.length) throw new Error('书源分组分页未前进')
  return { groups: data.groups, groupTotal: data.groupTotal, sourceTotal: data.sourceTotal, hasMore: data.hasMore, nextOffset }
}

export function validateSourceDomainPage(data, { domain, offset, limit }) {
  if (!data || data.groupByDomain !== true || data.domain !== domain || !Array.isArray(data.items) || typeof data.hasMore !== 'boolean') {
    throw new Error('书源分组条目分页格式错误')
  }
  if (!Number.isSafeInteger(data.total) || data.total < 0 || data.items.length > limit) throw new Error('书源分组条目无效')
  const seen = new Set()
  for (const row of data.items) {
    if (typeof row?.projectId !== 'string' || !row.projectId.trim() || seen.has(row.projectId)) throw new Error('书源分组条目重复或项目 ID 无效')
    seen.add(row.projectId)
  }
  const nextOffset = offset + data.items.length
  if (nextOffset > data.total || data.hasMore !== (nextOffset < data.total)) throw new Error('书源分组条目分页与总数不一致')
  if (data.hasMore && !data.items.length) throw new Error('书源分组条目分页未前进')
  return { items: data.items, total: data.total, hasMore: data.hasMore, nextOffset }
}
