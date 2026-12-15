import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import vm from 'node:vm';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const JAVA_SOURCE_PATH = path.resolve(
  __dirname,
  '../../app/src/main/java/com/aha/zygisk/probe/jsbridge/AppBrandJsRuntimeObserver.java',
);

/**
 * Strictly extracts and unescapes the Java String literal constant between
 * BEGIN_AHA_V8_OBSERVER_JS and END_AHA_V8_OBSERVER_JS so tests run the exact
 * script embedded in AppBrandJsRuntimeObserver.java with zero drift.
 */
function extractEmbeddedObserverScript() {
  const src = fs.readFileSync(JAVA_SOURCE_PATH, 'utf8');
  const startMarker = '// BEGIN_AHA_V8_OBSERVER_JS';
  const endMarker = '// END_AHA_V8_OBSERVER_JS';
  const startIdx = src.indexOf(startMarker);
  const endIdx = src.indexOf(endMarker);
  assert.ok(startIdx >= 0 && endIdx > startIdx, 'Observer JS markers not found in Java source');

  const block = src.slice(startIdx + startMarker.length, endIdx);
  const literals = [];
  let i = 0;
  while (i < block.length) {
    if (block[i] !== '"') {
      i++;
      continue;
    }
    i++; // opening quote
    let out = '';
    let closed = false;
    while (i < block.length) {
      const ch = block[i++];
      if (ch === '"') {
        closed = true;
        break;
      }
      if (ch === '\\') {
        assert.ok(i < block.length, 'Dangling backslash inside Java string literal');
        const esc = block[i++];
        if (esc === 'n') out += '\n';
        else if (esc === 'r') out += '\r';
        else if (esc === 't') out += '\t';
        else if (esc === '"') out += '"';
        else if (esc === "'") out += "'";
        else if (esc === '\\') out += '\\';
        else if (esc === 'u') {
          const hex = block.slice(i, i + 4);
          assert.match(hex, /^[0-9a-fA-F]{4}$/, `Invalid unicode escape: \\u${hex}`);
          out += String.fromCharCode(parseInt(hex, 16));
          i += 4;
        } else {
          assert.fail(`Unsupported Java string escape: \\${esc}`);
        }
      } else {
        out += ch;
      }
    }
    assert.ok(closed, 'Unterminated Java string literal in OBSERVER_SCRIPT');
    literals.push(out);
  }
  assert.ok(literals.length > 10, 'Expected multi-line OBSERVER_SCRIPT literal');
  return literals.join('');
}

const OBSERVER_SCRIPT = extractEmbeddedObserverScript();

function createV8Sandbox(extraGlobals = {}) {
  const exchanges = [];
  const diags = [];
  const bridge = extraGlobals.__ahaNetBridge || {
    onExchange(json) {
      exchanges.push(JSON.parse(json));
    },
    onDiag(msg) {
      diags.push(String(msg));
    },
  };
  const sandbox = {
    setTimeout,
    clearTimeout,
    Date,
    Object,
    Array,
    String,
    Number,
    Boolean,
    JSON,
    Math,
    RegExp,
    Error,
    Promise,
    ArrayBuffer,
    Uint8Array,
    DataView,
    __ahaNetBridge: bridge,
    ...extraGlobals,
  };
  const context = vm.createContext(sandbox);
  const runObserver = () => new vm.Script(OBSERVER_SCRIPT).runInContext(context);
  return { sandbox, context, exchanges, diags, runObserver };
}

test('embedded observer script parses cleanly in V8', () => {
  const compiled = new vm.Script(OBSERVER_SCRIPT);
  assert.ok(compiled);
  assert.ok(OBSERVER_SCRIPT.includes('__ahaNetBridge'));
  assert.ok(OBSERVER_SCRIPT.includes('__ahaNetHooked'));
});

test('callback-style wx.request captures plaintext exchange, preserves frozen options, and returns original RequestTask', () => {
  let abortCalled = false;
  const origTask = {
    abort() {
      abortCalled = true;
      return 'aborted-ok';
    },
    onHeadersReceived() {},
  };

  let receivedOptions = null;
  const wx = {
    request(opts) {
      receivedOptions = opts;
      opts.success({
        statusCode: 201,
        errMsg: 'request:ok',
        header: {
          'Content-Type': 'application/json',
          'Set-Cookie': ['s1=a', 's2=b'],
        },
        data: { created: true, id: 99 },
      });
      return origTask;
    },
  };

  const { sandbox, exchanges, runObserver } = createV8Sandbox({ wx });
  assert.equal(runObserver(), 'installed:wx');

  let userSuccessRes = null;
  const callerOpts = Object.freeze({
    url: 'https://api.shop.test/v1/cart',
    method: 'post',
    header: { Authorization: 'Bearer cb-token', 'Content-Type': 'application/json' },
    data: { sku: 'A1', qty: 2 },
    dataType: 'json',
    responseType: 'text',
    success(res) {
      userSuccessRes = res;
    },
  });

  const retTask = sandbox.wx.request(callerOpts);
  assert.equal(retTask, origTask, 'Must return original RequestTask untouched');
  assert.equal(retTask.abort(), 'aborted-ok');
  assert.equal(abortCalled, true);
  assert.notEqual(receivedOptions, callerOpts, 'Must shallow-clone options instead of mutating caller object');
  assert.deepEqual(userSuccessRes.data, { created: true, id: 99 });

  assert.equal(exchanges.length, 1);
  const ev = exchanges[0];
  assert.equal(ev.source, 'wx.request');
  assert.equal(ev.url, 'https://api.shop.test/v1/cart');
  assert.equal(ev.method, 'POST');
  assert.equal(ev.requestHeaders.Authorization, 'Bearer cb-token');
  assert.equal(ev.requestBody, '{"sku":"A1","qty":2}');
  assert.equal(ev.statusCode, 201);
  assert.equal(ev.responseHeaders['Content-Type'], 'application/json');
  assert.equal(ev.responseHeaders['Set-Cookie'], 's1=a, s2=b');
  assert.equal(ev.responseBody, '{"created":true,"id":99}');
  assert.equal(ev.responseTruncated, false);
  assert.equal(ev.failed, false);
  assert.equal(ev.error, '');
  assert.ok(ev.durationMs >= 0);

  // Callback fail path + complete-only path (no duplicate emit)
  let failForwarded = null;
  let completeForwarded = null;
  sandbox.wx.request = undefined;
  const wx2 = {
    request(opts) {
      if (opts.url.includes('/fail')) {
        opts.fail({ errMsg: 'request:fail timeout' });
        if (opts.complete) opts.complete({ errMsg: 'request:fail timeout' });
      } else {
        opts.complete({ statusCode: 200, errMsg: 'request:ok', data: 'done' });
      }
      return origTask;
    },
  };
  const s2 = createV8Sandbox({ wx: wx2 });
  assert.equal(s2.runObserver(), 'installed:wx');

  s2.sandbox.wx.request({
    url: 'https://api.shop.test/fail',
    fail(err) {
      failForwarded = err;
    },
    complete(res) {
      completeForwarded = res;
    },
  });
  assert.equal(failForwarded.errMsg, 'request:fail timeout');
  assert.equal(completeForwarded.errMsg, 'request:fail timeout');
  assert.equal(s2.exchanges.length, 1, 'fail + complete must emit only once');
  assert.equal(s2.exchanges[0].failed, true);
  assert.equal(s2.exchanges[0].error, 'request:fail timeout');

  let onlyCompleteRes = null;
  s2.sandbox.wx.request({
    url: 'https://api.shop.test/complete-only',
    complete(res) {
      onlyCompleteRes = res;
    },
  });
  assert.equal(onlyCompleteRes.data, 'done');
  assert.equal(s2.exchanges.length, 2);
  assert.equal(s2.exchanges[1].failed, false);
  assert.equal(s2.exchanges[1].responseBody, 'done');
});

test('Promise-style wx.request returns exact original Promise, does not inject callbacks, and handles resolve & reject with zero unhandledRejection', async () => {
  const unhandled = [];
  const onUnhandled = (reason) => unhandled.push(reason);
  process.on('unhandledRejection', onUnhandled);

  try {
    const seenOptsList = [];
    let nextPromise = null;
    const wx = {
      request(opts) {
        seenOptsList.push(opts);
        // Base library check: if success/fail/complete existed, real wx.request would NOT return Promise
        if (opts && (opts.success || opts.fail || opts.complete)) {
          throw new Error('Callback property injected into Promise-mode options!');
        }
        return nextPromise;
      },
    };

    const { sandbox, exchanges, runObserver } = createV8Sandbox({ wx });
    assert.equal(runObserver(), 'installed:wx');

    // 1. Resolve path
    const resolveOpts = Object.freeze({
      url: 'https://api.promise.test/v1/profile',
      method: 'GET',
      header: { 'X-Token': 'prom-1' },
    });
    const origResolvePromise = new Promise((resolve) => {
      setTimeout(() => {
        resolve({
          statusCode: 200,
          header: { 'Content-Type': 'application/json' },
          data: { user: 'alice' },
          errMsg: 'request:ok',
        });
      }, 10);
    });
    nextPromise = origResolvePromise;

    const returnedResolve = sandbox.wx.request(resolveOpts);
    assert.equal(returnedResolve, origResolvePromise, 'Must return exact original Promise reference');
    assert.equal(seenOptsList[0], resolveOpts, 'Must pass original options untouched in Promise mode');
    const resolvedVal = await returnedResolve;
    assert.deepEqual(resolvedVal.data, { user: 'alice' });

    // Allow side-branch microtask to settle
    await new Promise((r) => setTimeout(r, 15));
    assert.equal(exchanges.length, 1);
    assert.equal(exchanges[0].url, 'https://api.promise.test/v1/profile');
    assert.equal(exchanges[0].requestHeaders['X-Token'], 'prom-1');
    assert.equal(exchanges[0].responseBody, '{"user":"alice"}');
    assert.equal(exchanges[0].failed, false);

    // 2. Reject path
    const rejectOpts = Object.freeze({
      url: 'https://api.promise.test/v1/denied',
      method: 'POST',
      data: 'raw-body',
    });
    const expectedErr = { errno: 600001, errMsg: 'request:fail -105:ERR_NAME_NOT_RESOLVED' };
    const origRejectPromise = new Promise((_, reject) => {
      setTimeout(() => reject(expectedErr), 10);
    });
    nextPromise = origRejectPromise;

    const returnedReject = sandbox.wx.request(rejectOpts);
    assert.equal(returnedReject, origRejectPromise, 'Must return exact original rejected Promise');
    let caughtErr = null;
    try {
      await returnedReject;
    } catch (e) {
      caughtErr = e;
    }
    assert.equal(caughtErr, expectedErr);

    await new Promise((r) => setTimeout(r, 20));
    assert.equal(exchanges.length, 2);
    assert.equal(exchanges[1].url, 'https://api.promise.test/v1/denied');
    assert.equal(exchanges[1].method, 'POST');
    assert.equal(exchanges[1].requestBody, 'raw-body');
    assert.equal(exchanges[1].failed, true);
    assert.equal(exchanges[1].error, 'request:fail -105:ERR_NAME_NOT_RESOLVED');
    assert.equal(unhandled.length, 0, 'Must never emit unhandledRejection');
  } finally {
    process.removeListener('unhandledRejection', onUnhandled);
  }
});

test('handles non-writable configurable wx.request via defineProperty and skips non-configurable safely', () => {
  const wx = {};
  Object.defineProperty(wx, 'request', {
    value(opts) {
      opts.success({ statusCode: 200, data: 'ro-ok', header: {} });
      return { abort() {} };
    },
    writable: false,
    enumerable: true,
    configurable: true,
  });

  const { sandbox, exchanges, runObserver } = createV8Sandbox({ wx });
  assert.equal(runObserver(), 'installed:wx');

  const descAfter = Object.getOwnPropertyDescriptor(sandbox.wx, 'request');
  assert.equal(descAfter.writable, false);
  assert.equal(descAfter.enumerable, true);
  assert.equal(descAfter.configurable, true);

  let got = null;
  sandbox.wx.request({
    url: 'https://api.readonly.test/ping',
    success(res) {
      got = res.data;
    },
  });
  assert.equal(got, 'ro-ok');
  assert.equal(exchanges.length, 1);
  assert.equal(exchanges[0].responseBody, 'ro-ok');

  // Non-configurable non-writable property must silently skip without throwing
  const frozenWx = {};
  Object.defineProperty(frozenWx, 'request', {
    value(opts) {
      opts.success({ statusCode: 200, data: 'sealed' });
    },
    writable: false,
    enumerable: true,
    configurable: false,
  });
  const sFrozen = createV8Sandbox({ wx: frozenWx, setTimeout: undefined });
  assert.equal(sFrozen.runObserver(), 'no-wx');
  let sealedData = null;
  sFrozen.sandbox.wx.request({
    url: 'https://api.sealed.test/ping',
    success(res) {
      sealedData = res.data;
    },
  });
  assert.equal(sealedData, 'sealed');
  assert.equal(sFrozen.exchanges.length, 0);
});

test('delayed wx mounting self-installs via finite retry and stays strictly idempotent', async () => {
  const { sandbox, exchanges, diags, runObserver } = createV8Sandbox();

  // wx is initially undefined -> schedules deferred retry
  assert.equal(runObserver(), 'deferred');
  assert.equal(Boolean(sandbox.__ahaNetHooked), false);

  // Mount wx 40ms later; 200ms retry should pick it up automatically
  setTimeout(() => {
    sandbox.wx = {
      request(opts) {
        opts.success({ statusCode: 200, header: {}, data: { delayed: true } });
        return { abort() {} };
      },
    };
  }, 40);

  await new Promise((r) => setTimeout(r, 320));
  assert.equal(sandbox.__ahaNetHooked, true);
  assert.ok(diags.some((d) => d.startsWith('installed:wx:retry-')));

  // Re-evaluating script must be strictly idempotent
  assert.equal(runObserver(), 'already');

  sandbox.wx.request({
    url: 'https://api.delayed.test/v1/boot',
    success() {},
  });
  assert.equal(exchanges.length, 1, 'Must never double-wrap or double-emit');
  assert.equal(exchanges[0].responseBody, '{"delayed":true}');
});

test('rendering-layer DOM WebView without wx immediately returns no-wx without scheduling timers', () => {
  let scheduledTimers = 0;
  const { sandbox, runObserver } = createV8Sandbox({
    document: { nodeType: 9 },
    setTimeout(fn, ms) {
      scheduledTimers++;
      return setTimeout(fn, ms);
    },
  });
  assert.equal(runObserver(), 'no-wx');
  assert.equal(scheduledTimers, 0);
  assert.equal(Boolean(sandbox.__ahaNetHooked), false);
});

test('truncates string responses at 128 KiB and encodes ArrayBuffer/TypedArray as bounded base64:', () => {
  const bigText = 'A'.repeat(200 * 1024);
  const smallBytes = new Uint8Array([0x08, 0x2a, 0x12, 0x05, 0x68, 0x65, 0x6c, 0x6c, 0x6f]);
  const bigBytes = new Uint8Array(160 * 1024);
  for (let i = 0; i < bigBytes.length; i++) {
    bigBytes[i] = i & 0xff;
  }

  const wx = {
    request(opts) {
      if (opts.url.includes('/big-text')) {
        opts.success({ statusCode: 200, header: { 'Content-Type': 'text/plain' }, data: bigText });
      } else if (opts.url.includes('/small-bin')) {
        opts.success({
          statusCode: 200,
          header: { 'Content-Type': 'application/x-protobuf' },
          data: smallBytes.buffer,
        });
      } else {
        opts.success({
          statusCode: 200,
          header: { 'Content-Type': 'application/octet-stream' },
          data: bigBytes.buffer,
        });
      }
      return { abort() {} };
    },
  };

  const { sandbox, exchanges, runObserver } = createV8Sandbox({ wx });
  assert.equal(runObserver(), 'installed:wx');

  sandbox.wx.request({ url: 'https://api.bin.test/big-text', success() {} });
  sandbox.wx.request({
    url: 'https://api.bin.test/small-bin',
    method: 'POST',
    data: smallBytes,
    success() {},
  });
  sandbox.wx.request({ url: 'https://api.bin.test/big-bin', success() {} });

  assert.equal(exchanges.length, 3);

  // 1. 200 KiB text truncated to exact 128 KiB (131072 chars)
  assert.equal(exchanges[0].responseBody.length, 128 * 1024);
  assert.equal(exchanges[0].responseTruncated, true);

  // 2. Small ArrayBuffer/TypedArray encoded accurately with base64: prefix
  const expectedB64 = 'base64:' + Buffer.from(smallBytes).toString('base64');
  assert.equal(exchanges[1].requestBody, expectedB64);
  assert.equal(exchanges[1].requestTruncated, false);
  assert.equal(exchanges[1].responseBody, expectedB64);
  assert.equal(exchanges[1].responseTruncated, false);

  // 3. Large ArrayBuffer truncated within 128 KiB and valid base64
  assert.ok(exchanges[2].responseBody.startsWith('base64:'));
  assert.ok(exchanges[2].responseBody.length <= 128 * 1024);
  assert.equal(exchanges[2].responseTruncated, true);
  const decoded = Buffer.from(exchanges[2].responseBody.slice('base64:'.length), 'base64');
  assert.equal(decoded[0], 0);
  assert.equal(decoded[1], 1);
  assert.equal(decoded[255], 255);
});

test('inspects NativeGlobal read-only without breaking prototypes and deduplicates Layer A + Layer B', () => {
  class NativeRequestTask {
    abort() {}
    onHeadersReceived() {}
  }
  const NativeGlobal = {
    RequestTask: NativeRequestTask,
    CronetHttpBinding: { version: 1 },
    unrelatedSymbol: 42,
    request(opts) {
      opts.success({ statusCode: 200, header: {}, data: 'from-native' });
      return new NativeRequestTask();
    },
  };
  const wx = {
    request(opts) {
      return NativeGlobal.request(opts);
    },
  };

  const { sandbox, exchanges, diags, runObserver } = createV8Sandbox({ wx, NativeGlobal });
  assert.equal(runObserver(), 'installed:wx+native');

  // NativeGlobal diagnostic reported once and RequestTask prototype untouched
  assert.ok(
    diags.some((d) => d.includes('RequestTask:function[abort,onHeadersReceived]') && d.includes('CronetHttpBinding:object')),
    `Unexpected diagnostics: ${JSON.stringify(diags)}`,
  );
  const taskFromWx = sandbox.wx.request({
    url: 'https://api.native.test/v1/shared',
    success() {},
  });
  assert.ok(taskFromWx instanceof NativeRequestTask, 'Native constructor instanceof must stay intact');
  assert.equal(exchanges.length, 1, 'wx.request -> NativeGlobal.request must be deduplicated to 1 capture');
  assert.equal(exchanges[0].source, 'wx.request');

  // Direct call to NativeGlobal.request (bypassing wx.request) is captured by Layer B
  sandbox.NativeGlobal.request({
    url: 'https://api.native.test/v1/direct-only',
    success() {},
  });
  assert.equal(exchanges.length, 2);
  assert.equal(exchanges[1].source, 'native');
  assert.equal(exchanges[1].responseBody, 'from-native');
});

test('100% Fail-Open when __ahaNetBridge.onExchange and onDiag throw in both callback and Promise modes', async () => {
  const throwingBridge = {
    onExchange() {
      throw new Error('simulated-jni-bridge-failure');
    },
    onDiag() {
      throw new Error('simulated-diag-failure');
    },
  };

  const wx = {
    request(opts) {
      if (opts.success) {
        opts.success({ statusCode: 200, data: 'cb-survived' });
        return { id: 'task-1' };
      }
      if (opts.url.includes('/reject')) {
        return Promise.reject(new Error('biz-reject'));
      }
      return Promise.resolve({ statusCode: 200, data: 'promise-survived' });
    },
  };

  const { sandbox, runObserver } = createV8Sandbox({ wx, __ahaNetBridge: throwingBridge });
  assert.equal(runObserver(), 'installed:wx');

  // 1. Callback mode succeeds completely despite throwing bridge
  let cbData = null;
  const task = sandbox.wx.request({
    url: 'https://api.failopen.test/cb',
    success(res) {
      cbData = res.data;
    },
  });
  assert.equal(task.id, 'task-1');
  assert.equal(cbData, 'cb-survived');

  // 2. Promise resolve mode succeeds completely despite throwing bridge
  const resolved = await sandbox.wx.request({ url: 'https://api.failopen.test/prom-ok' });
  assert.equal(resolved.data, 'promise-survived');

  // 3. Promise reject mode delivers original business error without bridge error leaking
  let caught = null;
  try {
    await sandbox.wx.request({ url: 'https://api.failopen.test/reject' });
  } catch (e) {
    caught = e;
  }
  assert.equal(caught.message, 'biz-reject');
});
