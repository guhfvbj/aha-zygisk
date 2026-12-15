import assert from 'node:assert/strict'
import { test } from 'node:test'
import { validateScope, togglePackage, encode, decode, parseToolFilesIntoAppGroups, logLevel } from '../src/model.js'

test('scope limits match the byte and entry boundaries in scope.hpp', () => {
  for (const text of ['', 'a.' + 'b'.repeat(253), 'a.b\n'.repeat(256), '#' + '界'.repeat(21845),
    ' # 备注\r\n\torg.test_App\v\r\na.b:0.test\f',
    'com.tencent.mm:*\ncom.tencent.mm:appbrand*\ncom.tencent.mm:tools.v2*']) {
    assert.equal(validateScope(text).error, '')
  }
  for (const text of ['a.' + 'b'.repeat(254), 'a.b\n'.repeat(257), '#' + '界'.repeat(21846),
    '# comment\0', 'a.b:', 'a.b:.x', 'a.b:.*', 'a.b::x', 'a.b:/x', 'a.b:主', 'a..b', '.a.b',
    'a.b*', 'com.example.*', 'a.b:**', 'a.b:app*brand', 'a.b:app**', 'a:*', ':*', '*',
    'a.b c.d', 'single', 'a.0', 'a.b\u00a0']) {
    const result = validateScope('a.b\n' + text)
    assert.ok(result.error, text.slice(0, 30))
    assert.deepEqual(result.entries, [])
  }
})

test('checklist edits retain inline comments, other main processes and suffixes', () => {
  const raw = '# 备注\r\ncom.demo  # inline\r\ncom.demo:worker\r\ncom.demo\r\ncom.other\r\n'
  const unchecked = togglePackage(raw, 'com.demo', false)
  assert.equal(unchecked, '# 备注\r\n# inline\r\ncom.demo:worker\r\ncom.other\r\n')
  assert.equal(togglePackage(unchecked, 'com.demo', true), unchecked + 'com.demo\r\n')
  assert.equal(togglePackage('a.b', 'a.b', false), '')
  assert.equal(togglePackage('a.b', 'a.c', true), 'a.b\na.c\n')
  assert.equal(decode(encode(raw)), raw)
})

test('tool groups join draft endpoints and standalone contracts across files', () => {
  const endpoint = { endpoint_key: 'GET /items', method: 'GET', parameters: [{ name: 'q' }],
    response_schema: { type: 'object' }, observed_pages: ['Items'], error_variants: [{ code: 400 }] }
  const file = (path, data) => ({ path, content_b64: encode(JSON.stringify(data)) })
  const groups = parseToolFilesIntoAppGroups([
    { content_b64: '???' },
    file('/1', { apps: [{ package_name: 'a.b', draft_tools: [{ name: '查询', endpoint_key: 'GET /items' }], endpoints: [endpoint] }] }),
    file('/2', { package: 'a.b', app_name: '示例', tools: [{ name: 'tool', input_schema: { properties: { id: {} } } }] }),
  ])
  assert.equal(groups.length, 1)
  const [group] = groups
  assert.equal(group.label, '示例')
  assert.equal(group.sources.length, 2)
  assert.equal(group.tools.length, 2)
  const [draft, simple] = group.tools
  assert.equal(draft.method, 'GET')
  assert.deepEqual(draft.output, endpoint.response_schema)
  assert.deepEqual(draft.pages, endpoint.observed_pages)
  assert.deepEqual(draft.errors, endpoint.error_variants)
  assert.equal(draft.count, 1)
  assert.equal(simple.count, 1)
})

test('log levels support brief and threadtime output', () => {
  assert.equal(logLevel('12-14 02:10:01.102 I/AhaRuntime(1001): test'), 'I')
  assert.equal(logLevel('12-14 02:10:01.102  1001  1002 W AhaRuntime: test'), 'W')
  assert.equal(logLevel('--------- beginning of main'), '')
})
