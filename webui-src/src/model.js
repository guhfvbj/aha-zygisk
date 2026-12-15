export function encode(text) {
  const bytes = new TextEncoder().encode(text)
  let binary = ''
  for (const byte of bytes) binary += String.fromCharCode(byte)
  return btoa(binary)
}

export function decode(text) {
  const binary = atob(text.replace(/\s+/g, ''))
  const bytes = new Uint8Array(binary.length)
  for (let i = 0; i < bytes.length; i++) bytes[i] = binary.charCodeAt(i)
  return new TextDecoder().decode(bytes)
}

export function size(bytes) {
  if (bytes < 1024) return bytes + ' B'
  if (bytes < 1048576) return (bytes / 1024).toFixed(1) + ' KiB'
  return (bytes / 1048576).toFixed(2) + ' MiB'
}

export function time(epoch) {
  if (!epoch) return ''
  return new Date(epoch < 1e12 ? epoch * 1000 : epoch).toLocaleString('zh-CN', { hour12: false })
}

export const pretty = value => JSON.stringify(value, null, 2)
export function parsed(raw) {
  try { return JSON.parse(raw) } catch { return null }
}

// Keep the byte limits, ASCII whitespace and scope entry grammar in sync with scope.hpp.
const scopeEntry = /^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+(:([a-zA-Z0-9_][a-zA-Z0-9_.]*\*?|\*))?$/
const strip = line => line.split('#', 1)[0].replace(/^[ \t\r\v\f]+|[ \t\r\v\f]+$/g, '')
const byteLength = text => new TextEncoder().encode(text).length

export function validateScope(text) {
  const bytes = byteLength(text)
  const invalid = error => ({ bytes, entries: [], error })
  if (bytes > 65536) return invalid('文件超过 64 KiB')
  if (text.includes('\0')) return invalid('包含非法 NUL 字节')
  const entries = []
  for (const [i, raw] of text.split('\n').entries()) {
    const line = strip(raw)
    if (!line) continue
    if (entries.length >= 256) return invalid('进程超过 256 条')
    if (byteLength(line) > 255) return invalid('第 ' + (i + 1) + ' 行超过 255 字节')
    if (!scopeEntry.test(line)) return invalid('第 ' + (i + 1) + ' 行进程名无效 · ' + line)
    entries.push(line)
  }
  return { bytes, entries, error: '' }
}

// Change only this exact main process. Keep inline comments even after deselection.
export function togglePackage(text, pkg, checked) {
  const eol = text.includes('\r\n') ? '\r\n' : '\n'
  if (checked) return text + (text && !text.endsWith('\n') ? eol : '') + pkg + eol
  const kept = []
  for (const raw of text.split('\n')) {
    if (strip(raw) !== pkg) kept.push(raw)
    else if (raw.includes('#')) kept.push(raw.slice(raw.indexOf('#')))
  }
  return kept.join('\n')
}

export function parseToolFilesIntoAppGroups(files) {
  const groups = new Map()
  for (const file of files) {
    let doc
    try { doc = JSON.parse(decode(file.content_b64)) } catch { continue }
    // Accept draft.v1 multi-app contracts and standalone app files.
    for (const app of Array.isArray(doc?.apps) ? doc.apps : [doc]) {
      if (!app || typeof app !== 'object') continue
      const pkg = app.package_name || app.package || file.name.replace(/\.json$/i, '')
      const group = groups.get(pkg) || { pkg, label: '', tools: [], sources: [] }
      groups.set(pkg, group)
      group.label ||= app.app_name || app.appLabel || ''
      if (!group.sources.includes(file)) group.sources.push(file)
      const endpoints = new Map()
      if (Array.isArray(app.endpoints)) {
        for (const ep of app.endpoints) if (ep?.endpoint_key) endpoints.set(ep.endpoint_key, ep)
      }
      const tools = Array.isArray(app.draft_tools) ? app.draft_tools : app.tools
      if (!Array.isArray(tools)) continue
      for (const raw of tools) {
        if (!raw || typeof raw !== 'object') continue
        const ep = endpoints.get(raw.endpoint_key) || {}
        const params = ep.parameters || raw.parameters || []
        group.tools.push({
          pkg, raw, path: file.path,
          name: raw.name || raw.tool_name || 'unnamed_tool',
          description: raw.description || '',
          method: raw.method || ep.method || '',
          stack: raw.stack || ep.stack || '',
          endpoint: raw.endpoint_key || raw.endpoint || '',
          pages: ep.observed_pages || raw.observed_pages || [],
          params,
          count: raw.input_schema?.properties ? Object.keys(raw.input_schema.properties).length : params.length,
          output: raw.output_schema || raw.response_schema || ep.response_schema || null,
          errors: ep.error_variants || raw.error_variants || [],
        })
      }
    }
  }
  return Array.from(groups.values()).sort((a, b) => b.tools.length - a.tools.length || a.pkg.localeCompare(b.pkg))
}

export function logLevel(line) {
  return line.match(/(?:^|\s)([EWID])(?:\/|\s+)/)?.[1] || ''
}
