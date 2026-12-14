import { computed, inject, provide, ref, shallowReactive, watch } from 'vue'
import { createDemo } from './demo.js'
import { enrich, nativeToast, runBridge } from './bridge.js'
import { parseToolFilesIntoAppGroups } from './model.js'

// Keep the last complete frame on refresh. Only the newest request may publish.
export function resource(loader) {
  let revision = 0
  const state = shallowReactive({
    data: null, loading: false, error: '',
    async load(...args) {
      const id = ++revision
      state.loading = true
      state.error = ''
      try {
        const result = await loader(...args)
        if (id === revision) state.data = result
      } catch (e) {
        if (id === revision) state.error = e.message || String(e)
      } finally {
        if (id === revision) state.loading = false
      }
    },
  })
  return state
}

export const useSession = () => inject('session')

export function provideSession(bridge, demo) {
  const metadata = shallowReactive(new Map())
  const connected = Boolean(bridge || demo)
  const execute = demo ? createDemo(metadata) : args => runBridge(bridge, args)
  const run = (...args) => execute(args)
  const label = (pkg, fallback) => metadata.get(pkg)?.appLabel || metadata.get(pkg)?.label || fallback || pkg
  const resolve = names => bridge && enrich(names, metadata)
  const status = resource(async () => {
    const data = await run('status')
    resolve(data.processes?.map(p => p.package) || [])
    return data
  })
  const tools = resource(async () => {
    const data = await run('tools')
    const groups = parseToolFilesIntoAppGroups(data.files || [])
    resolve(groups.map(g => g.pkg))
    return { ...data, groups, count: groups.reduce((sum, g) => sum + g.tools.length, 0) }
  })
  const toast = ref('')
  let timer
  function notify(message) {
    if (bridge && nativeToast(message)) return
    toast.value = message
    clearTimeout(timer)
    timer = setTimeout(() => { toast.value = '' }, 2400)
  }
  const pending = shallowReactive(new Set())
  async function action(key, fn) {
    if (pending.has(key) || !connected) return
    pending.add(key)
    try { await fn() }
    catch (e) { notify(e.message || String(e)) }
    finally { pending.delete(key) }
  }
  async function copy(text) {
    if (!text) return notify('暂无数据')
    try {
      await navigator.clipboard.writeText(text)
      return notify('已复制')
    } catch { /* Android WebView may only support execCommand */ }
    const field = document.createElement('textarea')
    field.value = text
    field.readOnly = true
    field.style.cssText = 'position:fixed;opacity:0;top:0'
    document.body.append(field)
    try {
      field.select()
      notify(document.execCommand('copy') ? '已复制' : '复制失败')
    } catch { notify('复制失败') }
    finally { field.remove() }
  }
  const dialog = ref(null)
  const confirming = ref(false)
  function confirm(title, summary, button, accept, { path, pkg, fallback } = {}) {
    dialog.value = { title, summary, button, accept, path, pkg, fallback }
    confirming.value = true
  }
  const tab = ref('status')
  const overview = ref(0)
  const refreshId = ref(0)
  const refreshing = ref(false)
  const active = computed(() => tab.value === 'status' && overview.value === 1 ? 'logs' : tab.value)
  const session = { bridge, connected, metadata, label, resolve, run, status, tools, toast, notify, copy,
    action, pending, dialog, confirming, confirm, tab, overview, active, refreshId, refreshing }
  provide('session', session)
  return session
}

export function onPage(name, load) {
  const { active, refreshId, connected, refreshing } = useSession()
  if (!connected) return
  watch([active, refreshId], async ([current, id], [, previousId] = []) => {
    if (current !== name) return
    const force = id > 0 && id !== previousId
    refreshing.value = true
    try { await load(force) }
    finally {
      if (current === active.value && id === refreshId.value) refreshing.value = false
    }
  }, { immediate: true })
}
