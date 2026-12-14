import { encode, decode, validateScope, parseToolFilesIntoAppGroups } from './model.js'
import { toolDirs, toolCommand } from './bridge.js'

const shop = 'com.example.shop'
const reader = 'com.demo.reader'
const music = 'com.demo.music'

function contract(pkg, source, entries) {
  const tools = entries.map(([name, description, path, arg]) => ({
    name, description, method: 'GET', stack: 'okhttp',
    endpoint_key: 'GET ' + path,
    input_schema: { type: 'object', properties: { [arg]: { type: 'string' } }, required: [arg] },
    output_schema: { type: 'object', properties: { items: { type: 'array' } } },
  }))
  const content = JSON.stringify(source === 'module'
    ? { apps: [{ package_name: pkg, draft_tools: tools }] }
    : { package: pkg, tools })
  const name = pkg + '.json'
  return {
    source, name, path: toolDirs[Number(source !== 'module')] + '/' + name,
    bytes: new TextEncoder().encode(content).length, content_b64: encode(content),
  }
}

function record(pkg, path, status, duration, data) {
  const host = pkg.split('.').pop() + '.example'
  return JSON.stringify({
    timestamp_ms: Date.now() - duration * 1000, process_name: pkg, package_name: pkg,
    method: 'GET', host, path, normalized_path: path, endpoint_key: 'GET ' + host + path,
    stack: 'okhttp', status_code: status, duration_ms: duration,
    sample_reason: status === 200 ? 'ACCEPT_INITIAL' : 'ACCEPT_ERROR_RESERVE',
    duplicate_suppressed_count: 3, page_activity: pkg + '.HomeActivity',
    query_params: { page: ['1'] }, request_headers: { Accept: 'application/json' },
    response_headers: { 'Content-Type': 'application/json' }, response_body: JSON.stringify(data),
  })
}

export function createDemo(metadata) {
  const apps = [
    [shop, '示例商城', '9.2.1', 'bag'], [reader, '云端阅读', '4.1.0', 'book'],
    [music, '星河音乐', '6.8.3', 'music'], ['com.demo.weather', '天气助手', '2.4.0', 'sun'],
    ['com.demo.travel', '漫游地图', '3.8.0'], ['com.demo.notes', '随手记', '1.3.1'],
    ['com.android.settings', '设置', '17'], ['com.android.vending', '应用商店', '44.2'],
  ]
  for (const [pkg, appLabel, versionName, icon] of apps) metadata.set(pkg, { appLabel, versionName, icon })
  const pids = new Map([[shop, 14208], [reader, 16754], [shop + ':worker', 14291]])
  let raw = ['# ProtoHub', shop + '  # 主进程', reader, music, shop + ':worker', ''].join('\n')
  const records = new Map([
    [shop, [
      record(shop, '/v1/cart', 429, 68, { retry_after: 10 }),
      record(shop, '/v1/items', 200, 41, { items: [{ title: '机械键盘', price: 299 }] }),
    ]],
    [reader, [record(reader, '/v1/books', 200, 53, { items: [{ title: '山海经' }] })]],
    [music, [record(music, '/v2/albums', 200, 89, { items: [{ title: '雨夜' }] })]],
  ])
  const modes = new Map([[reader, 'auth_only'], [music, 'errors_only']])
  let files = [
    contract(shop, 'module', [
      ['shop_get_items', '查询商品详情与库存', 'shop.example/v1/items', 'id'],
      ['shop_cart_query', '获取购物车列表', 'shop.example/v1/cart', 'page'],
      ['shop_search', '搜索商品', 'shop.example/v1/search', 'keyword'],
    ]),
    contract(reader, 'adb', [['reader_search_books', '搜索图书目录', 'reader.example/v1/books', 'q']]),
    contract(music, 'adb', [['music_get_albums', '获取专辑列表', 'music.example/v2/albums', 'artist']]),
  ]
  return async ([command, pkg, arg]) => {
    await new Promise(resolve => setTimeout(resolve, 240))
    const { entries, bytes } = validateScope(raw)
    const packages = [...new Set(entries.map(name => name.split(':')[0]))]
    const processes = entries.map(process => ({
      process, package: process.split(':')[0], running: pids.has(process),
      pid: pids.get(process) || 0, resident_so_maps: 0,
    }))
    const stats = name => {
      const count = records.get(name)?.length || 0
      return {
        package: name, capture_mode: modes.get(name) || 'full', shards: count,
        total_bytes: count * 94650, captured_unique_endpoints: count * 7,
        latest_mtime: count ? Math.floor(Date.now() / 1000) - 45 : 0,
        path: '/sdcard/Android/data/' + name + '/files/protohub_captures',
      }
    }
    switch (command) {
      case 'status': return {
        module: { version: 'v0.2.0', version_code: '2', enabled: true },
        zygisk: { implementation: 'Zygisk Next', version: 'v1.5.2', active: true },
        dex: { exists: true, bytes: 156420, sha256_12: '9a4f31c8b20e' },
        scope: { valid: true, count: entries.length, running_count: processes.filter(p => p.running).length },
        processes,
      }
      case 'restart':
        for (const key of pids.keys()) if (key.split(':')[0] === pkg) pids.delete(key)
        return { stopped: true }
      case 'scope-get': return { raw, entries, bytes, valid: true }
      case 'scope-set':
        raw = decode(pkg)
        return { saved: true }
      case 'packages': return { packages: apps.filter(([name]) => pkg === 'all' || !name.startsWith('com.android.'))
        .map(([name]) => ({ package: name, running: pids.has(name), pid: pids.get(name) })) }
      case 'captures': return { apps: packages.map(stats) }
      case 'capture-mode':
        modes.set(pkg, arg)
        return { mode: arg }
      case 'capture-tail': return {
        lines: (records.get(pkg) || []).slice(-Number(arg)),
        shard_path: stats(pkg).shards ? stats(pkg).path + '/capture-1735689601200-0001.jsonl' : '',
      }
      case 'capture-export': return { exported_files: stats(pkg).shards, export_dir: '/sdcard/Download/ProtoHubCaptures/' + pkg }
      case 'capture-clear': {
        const count = stats(pkg).shards
        records.delete(pkg)
        return { deleted_files: count }
      }
      case 'tools': return { files, storage_dirs: toolDirs, agent_command: toolCommand }
      case 'tool-delete':
        files = files.filter(f => f.source !== pkg || f.name !== arg)
        return { deleted: true }
      case 'sync-settled': return { synced: parseToolFilesIntoAppGroups(files).map(g => ({ rules: g.tools.length })) }
      case 'logs': return {
        diagnostics: ['ProtoHub Zygisk Runtime  v0.2.0', 'Active DEX  156420 bytes', ...processes.map(p => p.process + '  pid=' + p.pid)].join('\n'),
        logcat: [
          '12-14 10:03:02.118 I/ProtoHubZygisk(14208): Runtime ready for com.example.shop',
          '12-14 10:03:02.230 D/ProtoHubZygisk(14208): Loaded classes.dex (156420 bytes)',
          '12-14 10:04:12.804 W/ProtoHubZygisk(14208): Rotated capture-1735689601200-0001.jsonl',
          '12-14 10:05:05.331 E/ProtoHubZygisk(16754): Request timed out',
          '12-14 10:05:08.661 I/ProtoHubZygisk(16754): Retry completed in 53 ms',
        ].join('\n'),
      }
      default: throw new Error('未知命令')
    }
  }
}
