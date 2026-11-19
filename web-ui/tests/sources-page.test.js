import { afterEach, describe, it, expect } from 'vitest'
import { enableAutoUnmount, mount, flushPromises } from '@vue/test-utils'
enableAutoUnmount(afterEach)
import { createStore } from '../src/store.js'
import SourcesPage from '../src/pages/SourcesPage.vue'
import { groupSources } from '../src/lib/source-groups.js'
import { sourceJsonSlices, MAX_SOURCE_IMPORT_BYTES } from '../src/lib/files.js'

// 书源页：save_source 后必须 get_source 回读；冲突不自动覆盖；
// 保存提交的是用户原文（不做重新序列化，避免 >2^53 数字丢精度）。

function fakeBridge(handlers = {}) {
  const calls = []
  return {
    calls,
    kind: 'android',
    connected: true,
    call: async (method, params) => {
      const name = method === 'tools.call' ? params.name : method
      const args = method === 'tools.call' ? params.arguments : params
      calls.push([name, args])
      const fn = handlers[name]
      if (!fn) throw Object.assign(new Error(`unsupported ${name}`), { code: 'unsupported' })
      return fn(args)
    },
    onEvent: () => () => {},
    dispose: () => {},
    describe: () => ({ kind: 'android', connected: true })
  }
}

const BOOTSTRAP = { service: { running: true, port: 8787, endpoints: [] }, capabilities: { toolCount: 73 } }

const LIST = {
  total: 1,
  hasMore: false,
  items: [{ projectId: 'p1', bookSourceName: '测试源', bookSourceUrl: 'https://a.example', versionCount: 1, updatedAt: 1 }]
}

// 大整数：JSON.parse 会把它变成 1e+20，若前端重新序列化就会破坏原文。
const RAW = '{"bookSourceName":"测试源","bookSourceUrl":"https://a.example","weight":12345678901234567890}'

async function mountPage(handlers) {
  const bridge = fakeBridge({ 'app.bootstrap': async () => BOOTSTRAP, ...handlers })
  const store = createStore({ bridge, storage: null })
  await store.bootstrap()
  const wrapper = mount(SourcesPage, { attachTo: document.body, props: { store } })
  await flushPromises()
  return { wrapper, store, bridge }
}

const result = (data) => ({ content: [{ type: 'text', text: typeof data === 'string' ? data : JSON.stringify(data) }] })
const notFound = () => ({ content: [{ type: 'text', text: '未找到书源' }], isError: true })
function foldLatest(rows) {
  const map = new Map()
  for (const row of rows) {
    const key = String(row.bookSourceUrl || '').trim()
    const prev = map.get(key)
    if (!prev || (Number(row.updatedAt) || 0) >= (Number(prev.updatedAt) || 0)) map.set(key, row)
  }
  return [...map.values()]
}
function filterQuery(rows, query) {
  const q = String(query || '').trim()
  if (!q) return rows
  const needle = q.toLowerCase()
  return rows.filter((row) => String(row.bookSourceName || '').toLowerCase().includes(needle) || String(row.bookSourceUrl || '').toLowerCase().includes(needle))
}
function groupedPayload(rows, args = {}) {
  const { offset = 0, limit = 20, query, latestOnly, domain, groupItemLimit = 20 } = args
  let items = latestOnly ? foldLatest(rows) : rows.slice()
  items = filterQuery(items, query)
  const allGroups = groupSources(items)
  if (domain) {
    const group = allGroups.find((g) => g.domain === domain)
    const total = group?.total || 0
    const slice = (group?.items || []).slice(offset, offset + limit)
    return {
      groupByDomain: true, domain, items: slice, total, hasMore: offset + slice.length < total,
      groupTotal: allGroups.length, sourceTotal: items.length, latest: group?.latest || null, offset, limit,
    }
  }
  const page = allGroups.slice(offset, offset + limit)
  const groups = page.map((g) => ({ domain: g.domain, total: g.total, latest: g.latest, items: g.items.slice(0, groupItemLimit) }))
  return {
    groupByDomain: true, groups, groupTotal: allGroups.length, sourceTotal: items.length, total: items.length,
    offset, limit, hasMore: offset + page.length < allGroups.length, items: groups.flatMap((g) => g.items),
  }
}
const summaries = (rows) => async (args = {}) => result(groupedPayload(rows, args))
const siteRows = (count) => Array.from({ length: count }, (_, i) => ({ ...LIST.items[0], projectId: `site-${i}`, bookSourceUrl: `https://site-${i}.example` }))
const button = (wrapper, text) => wrapper.findAll('button').find((b) => b.isVisible() && b.text() === text)
async function selectAll(wrapper) {
  for (const toggle of wrapper.findAll('[data-source-group-toggle][aria-expanded="false"]')) await toggle.trigger('click')
  if (!wrapper.find('input[aria-label="全选当前页"]').exists()) await button(wrapper, '管理').trigger('click')
  await wrapper.find('input[aria-label="全选当前页"]').setValue(true)
}
async function requestDelete(wrapper) {
  if (!button(wrapper, '删除书源')) await button(wrapper, '更多').trigger('click')
  await button(wrapper, '删除书源').trigger('click')
}
async function acceptDialog(store) {
  const accept = store.state.dialog.onAccept
  store.closeDialog()
  await accept()
  await flushPromises()
}

describe('SourcesPage', () => {
  it('折叠再展开高级面板保留过滤与分析快照，不重置用户决定', async () => {
    const { wrapper, bridge } = await mountPage({
      list_sources: summaries(LIST.items),
      'sources.analyze': async () => ({ token: 'snapshot-persist', total: 1, keptCount: 1, excludedCount: 0, groups: [], kept: [], excluded: [], clusters: [], conflicts: [] }),
      'sources.deliver': async () => ({ copied: true })
    })
    await wrapper.find('[data-advanced-toggle]').trigger('click')
    await wrapper.find('.options input').setValue(true)
    await button(wrapper, '全库分析与分组').trigger('click'); await flushPromises()
    await wrapper.find('[data-advanced-toggle]').trigger('click')
    expect(button(wrapper, '全库分析与分组')).toBeUndefined()
    await wrapper.find('[data-advanced-toggle]').trigger('click')
    expect(wrapper.find('.options input').element.checked).toBe(true)
    await button(wrapper, '复制完整数组').trigger('click'); await flushPromises()
    expect(bridge.calls.at(-1)).toEqual(['sources.deliver', { token: 'snapshot-persist', action: 'copy' }])
    expect(bridge.calls.filter(([method]) => method === 'sources.analyze')).toHaveLength(1)
  })
  it.each([
    ['copy', '复制', { copied: false }], ['save', '导出', { saved: 'true' }],
    ['share', '分享', { launched: false }], ['save', '导出', { cancelled: true, saved: true }]
  ])('单条%s失败/取消不报成功也不打开详情', async (action, label, receipt) => {
    const { wrapper, bridge, store } = await mountPage({ list_sources: summaries(LIST.items), 'sources.deliver': async () => receipt })
    await button(wrapper.find('.source-entry'), label).trigger('click'); await flushPromises()
    expect(bridge.calls.at(-1)).toEqual(['sources.deliver', { projectIds: ['p1'], action }])
    expect(store.state.toast).toBeNull()
    expect(wrapper.find('textarea').exists()).toBe(false)
    expect(wrapper.find('[role="alert"]').exists()).toBe(true)
  })
  it('列表交付期间防重，返回列表保留选择和原滚动', async () => {
    let finish
    const { wrapper, bridge } = await mountPage({
      list_sources: summaries(LIST.items), get_source: async () => result(RAW),
      'sources.deliver': () => new Promise(resolve => { finish = resolve })
    })
    await selectAll(wrapper)
    const page = wrapper.find('.page').element
    page.scrollTop = 230
    await wrapper.find('[data-source-action="save"]').trigger('click')
    await wrapper.find('[data-source-action="save"]').trigger('click')
    expect(bridge.calls.filter(([method]) => method === 'sources.deliver')).toHaveLength(1)
    expect(wrapper.find('[data-export-all]').attributes('disabled')).toBeDefined()
    finish({ saved: false, cancelled: true }); await flushPromises()
    await wrapper.find('.source-row').trigger('click'); await flushPromises()
    await wrapper.find('[data-detail-back]').trigger('click'); await flushPromises()
    expect(wrapper.text()).toContain('已选 1 条')
    expect(wrapper.find('input[aria-label="全选当前页"]').element.checked).toBe(true)
    expect(page.scrollTop).toBe(230)
  })
  it('单条更多中的导入阅读保留精确ID，选包只报告待确认', async () => {
    const { wrapper, bridge, store } = await mountPage({
      list_sources: summaries(LIST.items),
      'sources.deliver': async ({ action }) => action === 'targets' ? { targets: [{ packageName: 'reader.test', label: '阅读测试' }, { packageName: 'reader.other', label: '另一阅读' }] } : { launched: true, confirmed: false, confirmation: 'pending_user' }
    })
    await wrapper.find('[data-source-more]').trigger('click')
    await button(wrapper, '导入阅读').trigger('click'); await flushPromises()
    expect(bridge.calls.at(-1)).toEqual(['sources.deliver', { projectIds: ['p1'], action: 'targets' }])
    expect(document.querySelector('[role="dialog"][aria-label="导入阅读"]')).not.toBeNull()
    expect(document.querySelectorAll('[data-reader-target]')).toHaveLength(2)
    document.querySelector('[data-reader-target="reader.test"]').click(); await flushPromises()
    expect(bridge.calls.at(-1)).toEqual(['sources.deliver', { projectIds: ['p1'], action: 'reader', packageName: 'reader.test' }])
    expect(store.state.toast.text).toContain('待用户确认')
    expect(bridge.calls.some(([method]) => ['get_source', 'sources.analyze'].includes(method))).toBe(false)
  })
  it('超过500条选择明确拒绝且不截断，仍可一键全库导出', async () => {
    const { wrapper, bridge } = await mountPage({
      list_sources: summaries(siteRows(501)),
      'sources.deliver': async () => ({ saved: true })
    })
    await wrapper.find('[data-selection-toggle]').trigger('click')
    await wrapper.find('input[aria-label="全选当前页"]').setValue(true)
    while (!wrapper.find('.pager button:last-child').element.disabled) {
      await wrapper.find('.pager button:last-child').trigger('click'); await flushPromises()
      await wrapper.find('input[aria-label="全选当前页"]').setValue(true)
    }
    await wrapper.find('[data-export-selected]').trigger('click'); await flushPromises()
    expect(wrapper.find('[role="alert"]').text()).toContain('500')
    expect(wrapper.text()).toContain('已选 501 条')
    expect(bridge.calls.some(([method]) => method === 'sources.deliver')).toBe(false)
    await wrapper.find('[data-export-all]').trigger('click'); await flushPromises()
    expect(bridge.calls.at(-1)).toEqual(['sources.deliver', { scope: 'all', action: 'save' }])
  }, 30000)
  it('详情常用动作位于JSON之前，交付当前未保存草稿且不偷偷保存或重排大整数', async () => {
    const { wrapper, bridge, store } = await mountPage({
      list_sources: summaries(LIST.items), get_source: async () => result(RAW),
      'sources.deliver': async ({ action }) => ({ copied: action === 'copy', saved: action === 'save', launched: action === 'share' })
    })
    await wrapper.find('.source-row').trigger('click'); await flushPromises()
    const draft = ` \n${RAW}  `
    await wrapper.find('textarea').setValue(draft)
    expect(wrapper.text()).toContain('当前草稿')
    for (const [label, action] of [['复制', 'copy'], ['导出', 'save'], ['分享', 'share']]) {
      const control = button(wrapper, label)
      expect(control?.isVisible()).toBe(true)
      expect(control.element.compareDocumentPosition(wrapper.find('textarea').element) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
      await control.trigger('click'); await flushPromises()
      expect(bridge.calls.at(-1)).toEqual(['sources.deliver', { source: draft, action }])
    }
    expect(bridge.calls.some(([method]) => method === 'save_source')).toBe(false)
    expect(wrapper.find('textarea').element.value).toBe(draft)
    expect(wrapper.vm.handleBack()).toBe(true)
    expect(store.state.dialog.kind).toBe('discard')
  })
  it('全库直接交付不受搜索、分页、版本与高级过滤影响，默认全部版本', async () => {
    const { wrapper, bridge } = await mountPage({
      list_sources: summaries(siteRows(41)),
      'sources.deliver': async ({ action }) => ({ saved: action === 'save', launched: action === 'share' })
    })
    expect(bridge.calls.find(([method]) => method === 'list_sources')[1].latestOnly).not.toBe(true)
    await wrapper.find('input[type="search"]').setValue('only-one')
    await wrapper.find('button[aria-expanded]').trigger('click')
    await button(wrapper, '列出全部版本').trigger('click'); await flushPromises()
    await wrapper.find('.options input').setValue(true)
    await button(wrapper, '下一页').trigger('click'); await flushPromises()
    for (const [label, action] of [['导出全部', 'save'], ['分享全部', 'share']]) {
      await button(wrapper, label).trigger('click'); await flushPromises()
      expect(bridge.calls.at(-1)).toEqual(['sources.deliver', { scope: 'all', action }])
    }
    expect(bridge.calls.some(([method]) => ['get_source', 'sources.analyze', 'file.export'].includes(method))).toBe(false)
  })
  it('跨页选择只交付精确ID，取消选择清空；取消或失败不显示成功', async () => {
    let receipt = { saved: false, cancelled: true }
    const { wrapper, bridge, store } = await mountPage({
      list_sources: summaries([LIST.items[0], ...siteRows(19), { ...LIST.items[0], projectId: 'p2', bookSourceUrl: 'https://second.example' }]),
      'sources.deliver': async () => receipt
    })
    await button(wrapper, '管理').trigger('click')
    await wrapper.find('.source-entry[data-project-id="p1"] input').setValue(true)
    await button(wrapper, '下一页').trigger('click'); await flushPromises()
    await selectAll(wrapper)
    expect(wrapper.text()).toContain('跨页保留选择')
    expect(wrapper.text()).toContain('已选 2 条')
    for (const [label, action] of [['导出选中', 'save'], ['分享选中', 'share']]) {
      await button(wrapper, label).trigger('click'); await flushPromises()
      expect(bridge.calls.at(-1)).toEqual(['sources.deliver', { projectIds: ['p1', 'p2'], action }])
      expect(store.state.toast).toBeNull()
    }
    receipt = { saved: false }
    await button(wrapper, '导出选中').trigger('click'); await flushPromises()
    expect(wrapper.find('[role="alert"]').text()).toContain('文件保存未确认')
    expect(store.state.toast).toBeNull()
    expect(wrapper.text()).toContain('已选 2 条')
    await button(wrapper, '取消选择').trigger('click')
    expect(wrapper.findAll('input[type="checkbox"]')).toHaveLength(0)
    await button(wrapper, '管理').trigger('click')
    expect(wrapper.text()).toContain('已选 0 条')
  })
  it('首屏只保留常用操作，单条复制导出分享直接按精确ID交付，不读JSON或分析', async () => {
    const { wrapper, bridge } = await mountPage({
      list_sources: summaries([{ ...LIST.items[0], stage: 'VALIDATED', versionCount: 3 }, ...siteRows(40)]),
      'sources.deliver': async ({ action }) => ({ copied: action === 'copy', saved: action === 'save', launched: action === 'share' })
    })
    expect(wrapper.findAll('input[type="checkbox"]')).toHaveLength(0)
    for (const label of ['导入', '导出全部', '分享全部', '管理']) expect(button(wrapper, label)?.isVisible()).toBe(true)
    expect(wrapper.find('[aria-expanded="false"]').text()).toContain('高级分析与过滤')
    const row = wrapper.find('.source-entry')
    expect(row.text()).toContain('静态校验通过')
    expect(row.findAll('button button')).toHaveLength(0)
    expect(button(row, '删除书源')).toBeUndefined()
    for (const [label, action] of [['复制', 'copy'], ['导出', 'save'], ['分享', 'share']]) {
      await button(row, label).trigger('click'); await flushPromises()
      expect(bridge.calls.at(-1)).toEqual(['sources.deliver', { projectIds: ['p1'], action }])
      expect(wrapper.find('textarea').exists()).toBe(false)
    }
    expect(bridge.calls.some(([method]) => ['get_source', 'sources.analyze', 'save_source'].includes(method))).toBe(false)
  })
  it('详情删除失败仍显示持久错误', async () => {
    const { wrapper, store } = await mountPage({ list_sources: summaries(LIST.items), get_source: async () => result(RAW), delete_projects: async () => { throw new Error('删除断线') } })
    await wrapper.find('.source-row').trigger('click'); await flushPromises()
    await wrapper.findAll('button').find(b => b.isVisible() && b.text() === '删除书源').trigger('click')
    await acceptDialog(store)
    expect(wrapper.findAll('[role="alert"]').some(e => e.isVisible() && e.text().includes('删除未完全确认'))).toBe(true)
  })
  it('独立详情仍提供可见的单条删除入口', async () => {
    const { wrapper, store } = await mountPage({ list_sources: summaries(LIST.items), get_source: async () => result(RAW) })
    await wrapper.find('.source-row').trigger('click'); await flushPromises()
    const remove = wrapper.findAll('button').find(b => b.isVisible() && b.text() === '删除书源')
    expect(remove).toBeTruthy()
    await remove.trigger('click')
    expect(store.state.dialog.kind).toBe('delete')
  })

  it.each([true, false])('加载时可返回，迟到回包不重开详情；失败可见=%s', async (fail) => {
    let finish
    const { wrapper } = await mountPage({ list_sources: summaries(LIST.items), get_source: () => new Promise(resolve => { finish = resolve }) })
    await wrapper.find('.source-row').trigger('click')
    expect(wrapper.find('.source-row').isVisible()).toBe(false)
    expect(wrapper.find('[data-detail-back]').exists()).toBe(true)
    if (!fail) {
      expect(wrapper.vm.handleBack()).toBe(true)
      await flushPromises()
    }
    finish({ content: [{ type: 'text', text: fail ? '读取失败证据' : '迟到内容' }], isError: fail })
    await flushPromises()
    if (fail) {
      expect(wrapper.text()).toContain('读取失败证据')
      expect(wrapper.vm.handleBack()).toBe(true)
      await flushPromises()
    }
    expect(wrapper.find('textarea').exists()).toBe(false)
    expect(wrapper.find('.source-row').isVisible()).toBe(true)
  })

  it('系统返回保护未保存内容，取消保留、确认才退出', async () => {
    const { wrapper, store } = await mountPage({ list_sources: summaries(LIST.items), get_source: async () => result(RAW) })
    await wrapper.find('.source-row').trigger('click'); await flushPromises()
    await wrapper.find('textarea').setValue('未保存草稿')
    expect(wrapper.vm.handleBack()).toBe(true)
    expect(store.state.dialog?.kind).toBe('discard')
    store.closeDialog()
    expect(wrapper.find('textarea').element.value).toBe('未保存草稿')
    expect(wrapper.vm.handleBack()).toBe(true)
    const accept = store.state.dialog.onAccept
    store.closeDialog(); await accept(); await flushPromises()
    expect(wrapper.find('textarea').exists()).toBe(false)
    expect(wrapper.find('.source-row').isVisible()).toBe(true)
  })

  it('详情独立展示，顶部返回恢复列表与滚动且不聚焦表单', async () => {
    const { wrapper } = await mountPage({ list_sources: summaries(LIST.items), get_source: async () => result(RAW) })
    const page = wrapper.find('.page').element
    page.scrollTop = 320
    const list = wrapper.find('.source-row').element.parentElement
    list.scrollTop = 75
    await wrapper.find('.source-row').trigger('click'); await flushPromises()
    expect(wrapper.find('.source-row').isVisible()).toBe(false)
    const back = wrapper.find('[data-detail-back]')
    expect(back.exists()).toBe(true)
    expect(back.isVisible()).toBe(true)
    expect(page.scrollTop).toBe(0)
    expect(document.activeElement?.tagName).not.toMatch(/INPUT|TEXTAREA/)
    await back.trigger('click'); await flushPromises()
    expect(wrapper.find('.source-row').isVisible()).toBe(true)
    expect(page.scrollTop).toBe(320)
    expect(list.scrollTop).toBe(75)
    expect(wrapper.vm.handleBack()).toBe(false)
  })

  it('删除后 get_source 仍能读到该书源时不能清除选择或报成功', async () => {
    let deleted = false
    const { wrapper, store } = await mountPage({
      list_sources: async (args) => summaries(LIST.items)(args),
      get_source: async ({ key }) => key === 'p1' ? result(RAW) : notFound(),
      delete_projects: async () => { deleted = true; return result('已删除 1 个项目') }
    })
    await selectAll(wrapper)
    await button(wrapper, '删除选中').trigger('click'); await acceptDialog(store)
    expect(deleted).toBe(true)
    expect(store.state.toast.kind).toBe('err')
    expect(wrapper.text()).toContain('已选 1 条')
  })
  it('删除后 get_source 回读失败时保留选择，不宣称成功', async () => {
    const { wrapper, store } = await mountPage({
      list_sources: summaries(LIST.items),
      get_source: async () => { throw new Error('回读断线') },
      delete_projects: async () => result('已删除 1 个项目')
    })
    await selectAll(wrapper)
    await button(wrapper, '删除选中').trigger('click'); await acceptDialog(store)
    expect(store.state.toast.kind).toBe('err')
    expect(wrapper.text()).toContain('已选 1 条')
  })
  it('列表刷新返回非 JSON 不可宣称删除成功', async () => {
    let deleted = false
    const { wrapper, store } = await mountPage({
      list_sources: async (args) => deleted ? result('非法回包') : summaries(LIST.items)(args),
      get_source: async () => deleted ? notFound() : result(RAW),
      delete_projects: async () => { deleted = true; return result('已删除 1 个项目') }
    })
    await requestDelete(wrapper); await acceptDialog(store)
    expect(store.state.toast.kind).toBe('err')
    expect(wrapper.text()).toContain('列表刷新失败')
  })
  it('未保存编辑必须先确认丢弃，取消保留草稿，删除与回读期间锁定操作并防重复', async () => {
    let resolveDelete
    let deleted = false
    const { wrapper, store, bridge } = await mountPage({
      list_sources: async (args) => summaries(deleted ? [] : LIST.items)(args),
      get_source: async () => deleted ? notFound() : result(RAW),
      delete_projects: () => new Promise((resolve) => { resolveDelete = () => { deleted = true; resolve(result('已删除 1 个项目')) } })
    })
    await wrapper.find('.source-row').trigger('click'); await flushPromises()
    await wrapper.find('textarea').setValue(RAW + ' ')
    await requestDelete(wrapper)
    expect(store.state.dialog.kind).toBe('discard')
    store.closeDialog()
    expect(wrapper.find('textarea').element.value).toBe(RAW + ' ')
    await requestDelete(wrapper); await acceptDialog(store)
    expect(store.state.dialog.kind).toBe('delete')
    const accept = store.state.dialog.onAccept
    store.closeDialog()
    const pending = accept(); await flushPromises()
    expect(wrapper.find('fieldset').element.disabled).toBe(true)
    await accept()
    expect(bridge.calls.filter(([m]) => m === 'delete_projects')).toHaveLength(1)
    resolveDelete(); await pending; await flushPromises()
    expect(wrapper.find('fieldset').element.disabled).toBe(false)
    expect(wrapper.find('textarea').exists()).toBe(false)
  })
  it.each(['partial', 'error', 'readback', 'malformed', 'still-present'])('删除 %s 不假成功，保留未确认选择并显示持久错误', async (mode) => {
    let attempted = false
    const rows = [LIST.items[0], { ...LIST.items[0], projectId: 'p2', bookSourceUrl: 'https://b.example' }]
    const { wrapper, store } = await mountPage({
      list_sources: summaries(rows),
      get_source: async ({ key }) => {
        if (!attempted) return result(RAW)
        if (mode === 'readback') throw new Error('回读断线')
        if (mode === 'partial') return key === 'p1' ? notFound() : result(RAW)
        if (mode === 'still-present') return result(RAW)
        return notFound()
      },
      delete_projects: async () => {
        attempted = true
        if (mode === 'error') throw new Error('删除断线')
        return result(mode === 'malformed' ? '{"deleted":2}' : `已删除 ${mode === 'partial' ? 1 : 2} 个项目`)
      }
    })
    await selectAll(wrapper)
    await button(wrapper, '删除选中').trigger('click'); await acceptDialog(store)
    expect(store.state.toast.kind).toBe('err')
    expect(wrapper.text()).toContain('删除未完全确认')
    expect(wrapper.text()).toContain(mode === 'partial' ? '已选 1 条' : '已选 2 条')
  })
  it('删除末页后回退有效页，用 get_source 确认而不是整库翻页', async () => {
    let deleted = false
    const rows = [...siteRows(20), LIST.items[0]]
    const { wrapper, store, bridge } = await mountPage({
      list_sources: async (args) => summaries(deleted ? siteRows(20) : rows)(args),
      get_source: async ({ key }) => (deleted && key === 'p1') ? notFound() : result(RAW),
      delete_projects: async () => { deleted = true; return result('已删除 1 个项目') }
    })
    await button(wrapper, '下一页').trigger('click'); await flushPromises()
    await requestDelete(wrapper); await acceptDialog(store)
    expect(wrapper.text()).toContain('偏移 0')
    expect(wrapper.findAll('.source-row')).toHaveLength(20)
    const afterDelete = bridge.calls.slice(bridge.calls.findIndex(([m]) => m === 'delete_projects') + 1)
    expect(afterDelete[0][0]).toBe('get_source')
    expect(afterDelete[0][1]).toEqual({ key: 'p1' })
    expect(afterDelete.some(([m, a]) => m === 'list_sources' && a.groupByDomain === true && a.limit === 20)).toBe(true)
    expect(afterDelete.some(([m, a]) => m === 'list_sources' && a.limit === 20000)).toBe(false)
  })
  it('全选仅当前页、取消和计数，批量确认后精确删除选中项目', async () => {
    const rows = [LIST.items[0], { ...LIST.items[0], projectId: 'p2', bookSourceUrl: 'https://b.example' }]
    let deleted = false
    const { wrapper, store, bridge } = await mountPage({
      list_sources: async (args) => summaries(deleted ? [{ ...rows[0], projectId: 'unloaded', updatedAt: 0 }] : [...rows, { ...rows[0], projectId: 'unloaded', updatedAt: 0 }])(args),
      get_source: async ({ key }) => (deleted && (key === 'p1' || key === 'p2')) ? notFound() : result(RAW),
      delete_projects: async () => { deleted = true; return result('已删除 2 个项目') }
    })
    await button(wrapper, '管理').trigger('click')
    expect(wrapper.find('input[aria-label="全选当前页"]').exists()).toBe(true)
    await wrapper.find('input[aria-label="全选当前页"]').setValue(true)
    expect(wrapper.text()).toContain('已选 2 条')
    await button(wrapper, '取消选择').trigger('click')
    expect(wrapper.find('input[aria-label="全选当前页"]').exists()).toBe(false)
    await button(wrapper, '管理').trigger('click')
    expect(wrapper.text()).toContain('已选 0 条')
    await wrapper.find('input[aria-label="全选当前页"]').setValue(true)
    await button(wrapper, '删除选中').trigger('click')
    expect(store.state.dialog.message).toContain('2 条')
    await acceptDialog(store)
    expect(bridge.calls.find(([m]) => m === 'delete_projects')[1]).toEqual({ ids: ['p1', 'p2'] })
    expect(wrapper.text()).toContain('已选 0 条')
  })
  it('单条删除精确 projectId，确认不可恢复且不删除阅读端，真实文本回执后回读', async () => {
    let deleted = false
    const { wrapper, store, bridge } = await mountPage({
      list_sources: async (args) => summaries(deleted ? [] : LIST.items)(args),
      get_source: async ({ key }) => (deleted && key === 'p1') ? notFound() : result(RAW),
      delete_projects: async ({ ids }) => { expect(ids).toEqual(['p1']); deleted = true; return result('已删除 1 个项目') }
    })
    await button(wrapper, '更多').trigger('click')
    expect(button(wrapper, '删除书源')).toBeTruthy()
    await requestDelete(wrapper)
    expect(store.state.dialog.message).toContain('不可恢复')
    expect(store.state.dialog.message).toContain('不删除阅读端')
    expect(store.state.dialog.message).toContain('p1')
    expect(deleted).toBe(false)
    store.closeDialog()
    expect(deleted).toBe(false)
    await requestDelete(wrapper)
    await acceptDialog(store)
    expect(bridge.calls.find(([m]) => m === 'delete_projects')[1]).toEqual({ ids: ['p1'] })
    expect(bridge.calls.filter(([m]) => m === 'list_sources').length).toBeGreaterThan(1)
    expect(wrapper.findAll('.source-row')).toHaveLength(0)
    expect(store.state.toast.text).toContain('已删除')
  })
  it('导入数组切分保留大整数与转义原文', () => {
    const SECOND = '{ "bookSourceName": "另一源", "bookSourceUrl": "https://b.example", "weight": 12345678901234567891 }'
    expect(sourceJsonSlices(`[\n${RAW},\n${SECOND}\n]`)).toEqual([RAW, SECOND])
  })
  it('书源合集与单条导入上限为 100MB，不再使用 32MB 或 2MB', () => {
    expect(MAX_SOURCE_IMPORT_BYTES).toBe(100 * 1024 * 1024)
  })

  it('Android 书源合集走 file.importSources，不经桥接回传全文、不逐条 save_source', async () => {

    const { wrapper, bridge, store } = await mountPage({
      list_sources: summaries(LIST.items),
      'file.importSources': async () => ({ name: 'sources.json', total: 2, saved: 2, failed: 0, failures: [] }),
    })
    await wrapper.findAll('button').find((b) => b.text() === '导入').trigger('click')
    await flushPromises()
    expect(bridge.calls.filter(([m]) => m === 'file.importSources')).toHaveLength(1)
    expect(bridge.calls.filter(([m]) => m === 'file.import' || m === 'save_source')).toHaveLength(0)
    expect(store.state.toast.text).toContain('已导入 2 条书源')
  })
  it('Android 导入部分失败时保留成功计数并列出失败原因', async () => {
    const { wrapper, bridge } = await mountPage({
      list_sources: summaries(LIST.items),
      'file.importSources': async () => ({
        name: 'sources.json', total: 3, saved: 2, failed: 1,
        failures: ['坏源：书源验证未通过'],
      }),
    })
    await wrapper.findAll('button').find((b) => b.text() === '导入').trigger('click')
    await flushPromises()
    expect(bridge.calls.filter(([m]) => m === 'save_source')).toHaveLength(0)
    expect(wrapper.text()).toContain('导入 2 条成功，1 条失败')
    expect(wrapper.text()).toContain('坏源：书源验证未通过')
  })
  it('列表来自 list_sources，点开用 get_source 读取原文', async () => {
    const { wrapper, bridge } = await mountPage({
      list_sources: summaries(LIST.items),
      'get_source': async () => ({ content: [{ type: 'text', text: RAW }] })
    })
    expect(wrapper.text()).toContain('测试源')
    await wrapper.find('.source-row').trigger('click')
    await flushPromises()
    const ta = wrapper.find('textarea')
    expect(ta.element.value).toBe(RAW)
    expect(bridge.calls.some(([m, p]) => m === 'get_source' && p.key === 'p1')).toBe(true)
  })

  it('保存提交用户原文，保存后 get_source 回读', async () => {
    const { wrapper, bridge } = await mountPage({
      list_sources: summaries(LIST.items),
      'get_source': async () => ({ content: [{ type: 'text', text: RAW }] }),
      'save_source': async () => ({ content: [{ type: 'text', text: '{"projectId":"p1"}' }] })
    })
    await wrapper.find('.source-row').trigger('click')
    await flushPromises()
    await wrapper.find('textarea').setValue(RAW)
    const saveBtn = wrapper.findAll('button').find((b) => b.text().includes('保存并回读'))
    await saveBtn.trigger('click')
    await flushPromises()
    const save = bridge.calls.find(([m]) => m === 'save_source')
    expect(save).toBeTruthy()
    // 原文原样提交：字符串里仍是大整数文本，没有被 JSON.stringify 重排
    expect(save[1].source).toBe(RAW)
    const reads = bridge.calls.filter(([m]) => m === 'get_source')
    expect(reads.length).toBeGreaterThanOrEqual(2)
  })

  it('冲突回执已保存新版本，按回执 projectId 回读而不再次保存', async () => {
    const { wrapper, bridge } = await mountPage({
      list_sources: summaries(LIST.items),
      'get_source': async () => ({ content: [{ type: 'text', text: RAW }] }),
      'save_source': async () => ({
        content: [{ type: 'text', text: '{"conflict":true,"projectId":"p2","message":"同 URL 不同内容"}' }]
      })
    })
    await wrapper.find('.source-row').trigger('click')
    await flushPromises()
    await wrapper.find('textarea').setValue('{"bookSourceUrl":"https://a.example","weight":1}')
    await wrapper.findAll('button').find((b) => b.text().includes('保存并回读')).trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain('版本冲突')
    expect(bridge.calls.filter(([m]) => m === 'get_source').at(-1)[1]).toEqual({ key: 'p2' })
    expect(wrapper.text()).toContain('已保留为新版本')
    // 没有自动带 newVersion 再写一次
    expect(bridge.calls.filter(([m, p]) => m === 'save_source' && p.newVersion).length).toBe(0)
  })

  it('回读新版本而不是仍读取编辑前的旧 projectId', async () => {
    const NEW_RAW = RAW.replace('测试源', '更新的源')
    const { wrapper, bridge } = await mountPage({
      list_sources: summaries(LIST.items),
      get_source: async ({ key }) => ({ content: [{ type: 'text', text: key === 'p2' ? NEW_RAW : RAW }] }),
      save_source: async () => ({ content: [{ type: 'text', text: '{"projectId":"p2","action":"new_version"}' }] })
    })
    await wrapper.find('.source-row').trigger('click')
    await flushPromises()
    await wrapper.find('textarea').setValue(NEW_RAW)
    await wrapper.findAll('button').find((b) => b.text().includes('保存并回读')).trigger('click')
    await flushPromises()
    expect(bridge.calls.filter(([m]) => m === 'get_source').at(-1)[1]).toEqual({ key: 'p2' })
    expect(wrapper.find('textarea').element.value).toBe(NEW_RAW)
  })

  it('确认放弃后切换书源，不重复弹出确认', async () => {
    const { wrapper, store, bridge } = await mountPage({
      list_sources: summaries(LIST.items),
      get_source: async () => ({ content: [{ type: 'text', text: RAW }] })
    })
    await wrapper.find('.source-row').trigger('click')
    await flushPromises()
    await wrapper.find('textarea').setValue(RAW + ' ')
    await wrapper.find('.source-row').trigger('click')
    const accept = store.state.dialog.onAccept
    store.closeDialog()
    await accept()
    await flushPromises()
    expect(store.state.dialog).toBeNull()
    expect(bridge.calls.filter(([m]) => m === 'get_source')).toHaveLength(2)
  })

  it('JSON 非法时本地报错，不调用 save_source', async () => {
    const { wrapper, bridge } = await mountPage({
      list_sources: summaries(LIST.items),
      'get_source': async () => ({ content: [{ type: 'text', text: RAW }] })
    })
    await wrapper.find('.source-row').trigger('click')
    await flushPromises()
    await wrapper.find('textarea').setValue('{bad json')
    await wrapper.findAll('button').find((b) => b.text().includes('保存并回读')).trigger('click')
    await flushPromises()
    expect(bridge.calls.some(([m]) => m === 'save_source')).toBe(false)
    expect(wrapper.text()).toMatch(/JSON/)
  })

  it('列表读取失败如实显示错误，不造条目', async () => {
    const { wrapper } = await mountPage({
      'list_sources': async () => ({ content: [{ type: 'text', text: '数据库不可用' }], isError: true })
    })
    expect(wrapper.text()).toContain('数据库不可用')
    expect(wrapper.findAll('.source-row')).toHaveLength(0)
  })
  it('首屏只请求一页分组，不循环拉全库', async () => {
    const rows = siteRows(45)
    const { wrapper, bridge } = await mountPage({ list_sources: summaries(rows) })
    const listCalls = bridge.calls.filter(([m]) => m === 'list_sources')
    expect(listCalls).toHaveLength(1)
    expect(listCalls[0][1]).toMatchObject({ groupByDomain: true, limit: 20, offset: 0, groupItemLimit: 20 })
    expect(wrapper.findAll('.source-row')).toHaveLength(20)
    expect(wrapper.text()).toContain('45 个站点')
    expect(wrapper.text()).toContain('45 条记录')
  })
  it('分组跨页不丢失、不重复，翻页再请求下一组页', async () => {
    const rows = siteRows(25)
    const { wrapper, bridge } = await mountPage({ list_sources: summaries(rows) })
    const first = wrapper.findAll('.source-entry').map((row) => row.attributes('data-project-id'))
    expect(first).toHaveLength(20)
    await button(wrapper, '下一页').trigger('click'); await flushPromises()
    const second = wrapper.findAll('.source-entry').map((row) => row.attributes('data-project-id'))
    expect(second).toHaveLength(5)
    expect(new Set([...first, ...second]).size).toBe(25)
    expect(first.some((id) => second.includes(id))).toBe(false)
    const listCalls = bridge.calls.filter(([m]) => m === 'list_sources')
    expect(listCalls).toHaveLength(2)
    expect(listCalls[1][1]).toMatchObject({ groupByDomain: true, limit: 20, offset: 20 })
  })
  it('搜索把 query 交给服务端分组接口，不先拉全库再过滤', async () => {
    const rows = [...siteRows(30), { ...LIST.items[0], projectId: 'hit', bookSourceName: '特殊书源', bookSourceUrl: 'https://unique.example' }]
    const { wrapper, bridge } = await mountPage({ list_sources: summaries(rows) })
    await wrapper.find('input[type="search"]').setValue('特殊书源')
    await wrapper.find('input[type="search"]').trigger('keyup.enter'); await flushPromises()
    const last = bridge.calls.filter(([m]) => m === 'list_sources').at(-1)[1]
    expect(last).toMatchObject({ groupByDomain: true, query: '特殊书源', offset: 0, limit: 20 })
    expect(wrapper.findAll('.source-row')).toHaveLength(1)
    expect(wrapper.text()).toContain('特殊书源')
  })
})
