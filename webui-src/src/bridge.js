import { decode, parsed } from './model.js'

const script = '/data/adb/modules/protohub_zygisk/webui.sh'
export const toolDirs = ['/data/adb/modules/protohub_zygisk/tools', '/data/adb/protohub/tools']
export const toolCommand = 'PROTOHUB_RAW_JSON=1 sh ' + script + ' tools'
const quote = value => "'" + String(value).replace(/'/g, "'\"'\"'") + "'"
const hosts = () => [window.ksu, window.kernelsu].filter(Boolean)
export const detectBridge = () => hosts().find(host => typeof host.exec === 'function')

export function decodePayload(result) {
  const { stdout, stderr, errno } = typeof result === 'object' && result ? result : { stdout: result }
  const line = String(stdout ?? '').trim().split(/\r?\n/).pop()
  if (!line) throw new Error(stderr || '命令返回为空 (' + (errno ?? '?') + ')')
  let payload
  try {
    payload = JSON.parse(line.startsWith('{') ? line : decode(line.replace(/^PROTOHUB_B64:/, '')))
  } catch {
    throw new Error(stderr || '响应解码失败')
  }
  if (!payload || payload.ok === false) throw new Error(payload?.error || stderr || '命令执行失败')
  return payload
}

let serial = 0
export async function runBridge(bridge, args) {
  const cmd = 'sh ' + [script, ...args].map(quote).join(' ')
  const cbName = '__protohub_ksu_cb_' + (++serial)
  let timer
  try {
    const result = await new Promise((resolve, reject) => {
      timer = setTimeout(() => reject(new Error('命令执行超时 (15s)')), 15000)
      window[cbName] = (errno, stdout, stderr) => resolve({ errno, stdout, stderr })
      let returned
      if (bridge.exec.length === 1) {
        returned = bridge.exec(cmd)
      } else {
        // Some native methods have no declared arity and reject extra arguments.
        try {
          returned = bridge.exec(cmd, '{}', cbName)
        } catch {
          returned = bridge.exec(cmd)
        }
      }
      // Callback bridges return void. A Promise, an object or stdout also works.
      if (returned && ['object', 'string'].includes(typeof returned)) resolve(returned)
    })
    return decodePayload(result)
  } finally {
    clearTimeout(timer)
    delete window[cbName]
  }
}

export function nativeToast(text) {
  for (const host of hosts()) {
    if (typeof host.toast !== 'function') continue
    try { host.toast(text); return true } catch { /* use the in-page toast */ }
  }
  return false
}

function provider(method) {
  for (const host of hosts()) {
    try {
      const pm = host.pm?.()
      if (typeof pm?.[method] === 'function') return arg => pm[method](arg)
    } catch { /* some WebViews expose methods directly */ }
    if (typeof host[method] === 'function') return arg => host[method](arg)
  }
}

function list(value) {
  const data = typeof value === 'string' ? parsed(value) : value
  return Array.isArray(data) ? data : []
}

export async function nativePackages(filter) {
  const fetchList = provider('listPackages')
  if (!fetchList) return []
  try {
    return list(await fetchList(filter)).map(item => typeof item === 'string'
      ? { package: item }
      : { ...item, package: item?.packageName || item?.package }
    ).filter(item => item.package && (filter === 'all' || !item.isSystem))
  } catch { return [] }
}

export async function enrich(names, metadata) {
  const getInfo = provider('getPackagesInfo')
  if (!getInfo) return
  const missing = [...new Set(names)].filter(pkg => pkg && !metadata.has(pkg))
  for (let i = 0; i < missing.length; i += 60) {
    const batch = missing.slice(i, i + 60)
    let items
    try { items = list(await getInfo(JSON.stringify(batch))) }
    catch {
      try { items = list(await getInfo(batch)) } catch { continue }
    }
    for (const info of items) {
      if (info?.packageName) metadata.set(info.packageName, info)
    }
  }
}
