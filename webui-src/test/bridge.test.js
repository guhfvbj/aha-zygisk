import assert from 'node:assert/strict'
import { test } from 'node:test'
import { decodePayload, runBridge, detectBridge, nativePackages, enrich, nativeToast } from '../src/bridge.js'
import { encode } from '../src/model.js'

const payload = { ok: true, label: '应用' }
const raw = JSON.stringify(payload)
const base64 = encode(raw)

test('decodes final stdout line, raw JSON and both Base64 formats', () => {
  for (const line of [raw, base64, 'PROTOHUB_B64:' + base64]) {
    assert.deepEqual(decodePayload('other output\r\n' + line + '\n'), payload)
  }
  assert.throws(() => decodePayload({ stdout: '', stderr: 'empty' }), /empty/)
  assert.throws(() => decodePayload('{"ok":false,"error":"failed"}'), /failed/)
  assert.throws(() => decodePayload('invalid'), /响应解码失败/)
})

test('three-argument bridge quotes each argument and cleans up the callback', async () => {
  globalThis.window = {}
  const bridge = {
    exec(cmd, opts, callback) {
      assert.equal(cmd, "sh '/data/adb/modules/protohub_zygisk/webui.sh' 'tool-delete' 'adb' 'a'\"'\"'b.json'")
      assert.equal(opts, '{}')
      queueMicrotask(() => window[callback](0, base64, ''))
    },
  }
  assert.deepEqual(await runBridge(bridge, ['tool-delete', 'adb', "a'b.json"]), payload)
  assert.deepEqual(Object.keys(window), [])
})

test('Promise and synchronous single-argument bridges return stdout', async () => {
  globalThis.window = {}
  const strict = { async exec(cmd) {
    assert.equal(arguments.length, 1)
    assert.ok(cmd.endsWith("'status'"))
    return base64
  } }
  assert.deepEqual(await runBridge(strict, ['status']), payload)
  for (const value of [raw, Promise.resolve({ stdout: base64 })]) {
    const bridge = { exec(...args) {
      if (args.length !== 1) throw Error('wrong arity')
      assert.ok(args[0].endsWith("'scope-set' ''"))
      return value
    } }
    assert.deepEqual(await runBridge(bridge, ['scope-set', '']), payload)
  }
  assert.deepEqual(Object.keys(window), [])
})

test('finds either host, resolves package labels in batches and uses native toast', async () => {
  const names = Array.from({ length: 61 }, (_, i) => 'org.example.p' + i)
  let calls = 0
  let shown
  globalThis.window = {
    ksu: { toast(text) { shown = text } },
    kernelsu: {
      exec() {},
      pm: () => ({
        listPackages: () => JSON.stringify(names),
        getPackagesInfo(batch) {
          if (typeof batch === 'string') throw Error('expected array')
          assert.ok(batch.length <= 60)
          calls++
          return batch.map(packageName => ({ packageName, label: '应用' }))
        },
      }),
    },
  }
  assert.equal(detectBridge(), window.kernelsu)
  assert.deepEqual((await nativePackages('user')).map(row => row.package), names)
  const meta = new Map()
  await enrich(names, meta)
  assert.equal(meta.size, 61)
  assert.equal(calls, 2)
  assert.ok(nativeToast('已保存'))
  assert.equal(shown, '已保存')
})
