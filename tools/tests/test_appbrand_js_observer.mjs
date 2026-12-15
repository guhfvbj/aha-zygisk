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

test('NativeGlobal.RequestTask constructor options + callbacks returns raw native instance, preserves instanceof/operate, captures success/chunked/fail, and emits sanitized shape diag', () => {
  const nativeInternalSlots = new WeakMap();
  const constructedRawInstances = [];
  const receivedOptsList = [];

  class OrigRequestTask {
    constructor(options) {
      nativeInternalSlots.set(this, { options, started: false, aborted: false });
      constructedRawInstances.push(this);
      receivedOptsList.push(options);
    }

    operate(op) {
      // Simulates C++ V8 Unwrap(Holder) checking InternalFieldCount / exact native identity
      const slot = nativeInternalSlots.get(this);
      if (!slot) {
        throw new TypeError('Illegal invocation: C++ native RequestTask internal field missing');
      }
      if (op === 'abort') {
        slot.aborted = true;
        return 'aborted';
      }
      slot.started = true;
      const opts = slot.options;
      if (opts.url.includes('/fail')) {
        if (opts.onFailed) {
          opts.onFailed({ statusCode: 503, errno: 600003, errMsg: 'request:fail cronet timeout' });
        }
        return 'failed';
      }
      if (opts.onResponseStarted) {
        opts.onResponseStarted({
          statusCode: 200,
          header: { 'Content-Type': 'application/json', 'X-Cronet': 'h3' },
        });
      }
      if (opts.url.includes('/chunked')) {
        if (opts.onChunkedDataReceived) {
          opts.onChunkedDataReceived('{"part":1,');
          opts.onChunkedDataReceived({ data: '"part2":"ok"}' });
        }
        if (opts.onSucceeded) {
          opts.onSucceeded({ statusCode: 200, header: { 'X-Stream': '1' } });
        }
      } else if (opts.onSucceeded) {
        opts.onSucceeded({
          statusCode: 200,
          header: { 'X-Edge': 'cn-sh' },
          data: { bikeId: 'mt-88', battery: 92 },
        });
      }
      return 'started';
    }
  }

  // Main-context environment: wx is absent, NativeGlobal.RequestTask is present
  const NativeGlobal = { RequestTask: OrigRequestTask };
  const { sandbox, exchanges, diags, runObserver } = createV8Sandbox({ NativeGlobal });
  assert.equal(runObserver(), 'installed:native', 'Main context with NativeGlobal.RequestTask must install immediately');
  assert.equal(runObserver(), 'already', 'Re-running observer must be strictly idempotent');

  // 1. Frozen options + onResponseStarted + onSucceeded
  let startedInfo = null;
  let succeededRes = null;
  const frozenOpts = Object.freeze({
    url: 'https://api.meituan.test/bike/status?secret=1',
    method: 'post',
    header: { Authorization: 'Bearer super-secret-jwt', 'Content-Type': 'application/json' },
    data: { lat: 31.23, lng: 121.47 },
    responseType: 'text',
    onResponseStarted(info) {
      startedInfo = info;
    },
    onSucceeded(res) {
      succeededRes = res;
    },
  });

  const task1 = new sandbox.NativeGlobal.RequestTask(frozenOpts);
  assert.equal(task1, constructedRawInstances[0], 'Must return raw C++ native instance, NEVER wrapped in a Proxy');
  assert.equal(task1 instanceof OrigRequestTask, true);
  assert.equal(task1 instanceof sandbox.NativeGlobal.RequestTask, true);
  assert.notEqual(receivedOptsList[0], frozenOpts, 'Must shallow-clone options instead of mutating frozen caller options');
  assert.equal(task1.operate('start'), 'started');
  assert.equal(startedInfo.statusCode, 200);
  assert.deepEqual(succeededRes.data, { bikeId: 'mt-88', battery: 92 });

  assert.equal(exchanges.length, 1);
  assert.equal(exchanges[0].source, 'native.RequestTask');
  assert.equal(exchanges[0].url, 'https://api.meituan.test/bike/status?secret=1');
  assert.equal(exchanges[0].method, 'POST');
  assert.equal(exchanges[0].requestHeaders.Authorization, 'Bearer super-secret-jwt');
  assert.equal(exchanges[0].requestBody, '{"lat":31.23,"lng":121.47}');
  assert.equal(exchanges[0].statusCode, 200);
  assert.equal(exchanges[0].responseHeaders['X-Cronet'], 'h3');
  assert.equal(exchanges[0].responseHeaders['X-Edge'], 'cn-sh');
  assert.equal(exchanges[0].responseBody, '{"bikeId":"mt-88","battery":92}');
  assert.equal(exchanges[0].failed, false);

  // Verify one-time shape diag was emitted and NEVER leaks sensitive URL/token/body values
  const shapeDiags = diags.filter((d) => d.startsWith('native-rt-shape:'));
  assert.equal(shapeDiags.length, 1);
  assert.ok(shapeDiags[0].includes('argc=1'));
  assert.ok(shapeDiags[0].includes('proto=[operate]'));
  for (const d of diags) {
    assert.ok(!d.includes('super-secret-jwt'), `Diag leaked Authorization token: ${d}`);
    assert.ok(!d.includes('api.meituan.test'), `Diag leaked URL: ${d}`);
    assert.ok(!d.includes('31.23'), `Diag leaked request body: ${d}`);
  }

  // 2. Chunked body fallback when onSucceeded omits data
  const task2 = new sandbox.NativeGlobal.RequestTask({
    url: 'https://api.meituan.test/bike/chunked',
    method: 'GET',
    onResponseStarted() {},
    onChunkedDataReceived() {},
    onSucceeded() {},
  });
  assert.equal(task2.operate('start'), 'started');
  assert.equal(exchanges.length, 2);
  assert.equal(exchanges[1].source, 'native.RequestTask');
  assert.equal(exchanges[1].responseBody, '{"part":1,"part2":"ok"}');
  assert.equal(exchanges[1].responseHeaders['X-Stream'], '1');

  // 3. Failure path captures statusCode + errMsg
  let failedErr = null;
  const task3 = new sandbox.NativeGlobal.RequestTask({
    url: 'https://api.meituan.test/bike/fail',
    method: 'GET',
    onFailed(err) {
      failedErr = err;
    },
  });
  assert.equal(task3.operate('start'), 'failed');
  assert.equal(failedErr.errno, 600003);
  assert.equal(exchanges.length, 3);
  assert.equal(exchanges[2].source, 'native.RequestTask');
  assert.equal(exchanges[2].statusCode, 503);
  assert.equal(exchanges[2].failed, true);
  assert.equal(exchanges[2].error, 'request:fail cronet timeout');
});

test('NativeGlobal.RequestTask post-construction native prototype setters forward to C++ accessors without losing callbacks', () => {
  const nativeCallbacks = new WeakMap();
  const nativeSetterHits = { onResponseStarted: 0, onChunkedDataReceived: 0, onSucceeded: 0, onFailed: 0 };

  function getCbMap(inst) {
    let m = nativeCallbacks.get(inst);
    if (!m) {
      m = {};
      nativeCallbacks.set(inst, m);
    }
    return m;
  }

  class NativeAccessorRequestTask {
    constructor(options) {
      this._initOpts = options;
      getCbMap(this);
    }

    get onResponseStarted() {
      return getCbMap(this).onResponseStarted;
    }
    set onResponseStarted(fn) {
      nativeSetterHits.onResponseStarted++;
      getCbMap(this).onResponseStarted = fn;
    }

    get onChunkedDataReceived() {
      return getCbMap(this).onChunkedDataReceived;
    }
    set onChunkedDataReceived(fn) {
      nativeSetterHits.onChunkedDataReceived++;
      getCbMap(this).onChunkedDataReceived = fn;
    }

    get onSucceeded() {
      return getCbMap(this).onSucceeded;
    }
    set onSucceeded(fn) {
      nativeSetterHits.onSucceeded++;
      getCbMap(this).onSucceeded = fn;
    }

    get onFailed() {
      return getCbMap(this).onFailed;
    }
    set onFailed(fn) {
      nativeSetterHits.onFailed++;
      getCbMap(this).onFailed = fn;
    }

    operate(op, extraOpts) {
      const cbs = nativeCallbacks.get(this);
      assert.ok(cbs, 'C++ native backing state must be intact');
      if (op === 'start') {
        if (cbs.onResponseStarted) {
          cbs.onResponseStarted({ statusCode: 202, header: { 'Content-Type': 'application/octet-stream' } });
        }
        if (cbs.onChunkedDataReceived) {
          cbs.onChunkedDataReceived(new Uint8Array([0x08, 0x01]).buffer);
          cbs.onChunkedDataReceived(new Uint8Array([0x12, 0x02, 0x6f, 0x6b]).buffer);
        }
        if (cbs.onSucceeded) {
          cbs.onSucceeded({ statusCode: 202, header: { 'X-Proto': 'pb' } });
        }
      }
      return extraOpts ? 'started-with-opts' : 'started';
    }
  }

  const NativeGlobal = { RequestTask: NativeAccessorRequestTask };
  const { sandbox, exchanges, runObserver } = createV8Sandbox({ NativeGlobal });
  assert.equal(runObserver(), 'installed:native');

  // Construct with no options, supply options late via operate('start', opts), assign callbacks via setters
  const task = new sandbox.NativeGlobal.RequestTask();
  assert.equal(task instanceof NativeAccessorRequestTask, true);

  let userStarted = false;
  let userChunkCount = 0;
  let userSucceeded = false;

  task.onResponseStarted = () => {
    userStarted = true;
  };
  task.onChunkedDataReceived = () => {
    userChunkCount++;
  };
  task.onSucceeded = () => {
    userSucceeded = true;
  };
  task.onFailed = () => {};

  // Verify native C++ prototype setters were all forwarded and preserved
  assert.equal(nativeSetterHits.onResponseStarted, 1);
  assert.equal(nativeSetterHits.onChunkedDataReceived, 1);
  assert.equal(nativeSetterHits.onSucceeded, 1);
  assert.equal(nativeSetterHits.onFailed, 1);
  assert.equal(typeof task.onSucceeded, 'function');

  const opRet = task.operate('start', {
    url: 'https://api.native-setter.test/v2/sync',
    method: 'PUT',
    header: { 'X-Session': 'setter-tok' },
    data: '{"sync":true}',
  });
  assert.equal(opRet, 'started-with-opts');
  assert.equal(userStarted, true);
  assert.equal(userChunkCount, 2);
  assert.equal(userSucceeded, true);

  assert.equal(exchanges.length, 1);
  assert.equal(exchanges[0].source, 'native.RequestTask');
  assert.equal(exchanges[0].url, 'https://api.native-setter.test/v2/sync');
  assert.equal(exchanges[0].method, 'PUT');
  assert.equal(exchanges[0].requestHeaders['X-Session'], 'setter-tok');
  assert.equal(exchanges[0].requestBody, '{"sync":true}');
  assert.equal(exchanges[0].statusCode, 202);
  assert.equal(exchanges[0].responseHeaders['X-Proto'], 'pb');
  const expectedBinB64 = 'base64:' + Buffer.from([0x08, 0x01, 0x12, 0x02, 0x6f, 0x6b]).toString('base64');
  assert.equal(exchanges[0].responseBody, expectedBinB64);
});

test('deduplicates concurrent Layer A (wx.request) + Layer B (NativeGlobal.RequestTask) to exactly 1 capture while keeping direct NativeGlobal.RequestTask active', async () => {
  class DualLayerRequestTask {
    constructor(options) {
      this._opts = options;
    }

    operate(op) {
      if (op !== 'start') return;
      const res = {
        statusCode: 200,
        header: { 'Content-Type': 'application/json' },
        data: { from: this._opts.url.includes('/direct') ? 'direct-native' : 'wx-via-native' },
        errMsg: 'request:ok',
      };
      if (typeof this.onResponseStarted === 'function') {
        this.onResponseStarted({ statusCode: 200, header: res.header });
      }
      if (typeof this.onSucceeded === 'function') {
        this.onSucceeded(res);
      }
    }
  }

  const NativeGlobal = { RequestTask: DualLayerRequestTask };
  const wx = {
    request(opts) {
      if (opts.success || opts.fail || opts.complete) {
        const task = new sandboxRef.NativeGlobal.RequestTask({
          url: opts.url,
          method: opts.method || 'GET',
          header: opts.header,
          data: opts.data,
        });
        task.onSucceeded = (res) => {
          if (opts.success) opts.success(res);
        };
        task.onFailed = (err) => {
          if (opts.fail) opts.fail(err);
        };
        task.operate('start');
        return task;
      }
      // Async Promise mode calling NativeGlobal.RequestTask internally
      return new Promise((resolve, reject) => {
        const task = new sandboxRef.NativeGlobal.RequestTask({
          url: opts.url,
          method: opts.method || 'GET',
          header: opts.header,
          data: opts.data,
        });
        task.onSucceeded = (res) => setTimeout(() => resolve(res), 5);
        task.onFailed = (err) => setTimeout(() => reject(err), 5);
        task.operate('start');
      });
    },
  };

  const { sandbox, exchanges, runObserver } = createV8Sandbox({ wx, NativeGlobal });
  const sandboxRef = sandbox;
  assert.equal(runObserver(), 'installed:wx+native');

  // 1. Callback wx.request internally using NativeGlobal.RequestTask -> must emit ONLY ONCE
  let cbResp = null;
  const returnedTask = sandbox.wx.request({
    url: 'https://api.dual.test/v1/order',
    method: 'POST',
    data: { id: 1 },
    success(res) {
      cbResp = res;
    },
  });
  assert.equal(returnedTask instanceof DualLayerRequestTask, true);
  assert.deepEqual(cbResp.data, { from: 'wx-via-native' });
  assert.equal(exchanges.length, 1, 'Dual-layer callback wx.request + NativeGlobal.RequestTask must deduplicate to 1');
  assert.equal(exchanges[0].source, 'wx.request');

  // 2. Promise wx.request internally using NativeGlobal.RequestTask -> must emit ONLY ONCE
  const promResp = await sandbox.wx.request({
    url: 'https://api.dual.test/v1/order-async',
    method: 'GET',
  });
  assert.deepEqual(promResp.data, { from: 'wx-via-native' });
  await new Promise((r) => setTimeout(r, 20));
  assert.equal(exchanges.length, 2, 'Dual-layer Promise wx.request + NativeGlobal.RequestTask must deduplicate to 1');
  assert.equal(exchanges[1].source, 'wx.request');

  // 3. Direct NativeGlobal.RequestTask (bypassing wx.request) -> still captured by Layer B!
  const directTask = new sandbox.NativeGlobal.RequestTask({
    url: 'https://api.dual.test/v1/direct-cronet',
    method: 'POST',
    data: '{"direct":true}',
  });
  directTask.onSucceeded = () => {};
  directTask.operate('start');
  assert.equal(exchanges.length, 3);
  assert.equal(exchanges[2].source, 'native.RequestTask');
  assert.equal(exchanges[2].url, 'https://api.dual.test/v1/direct-cronet');
  assert.equal(exchanges[2].responseBody, '{"from":"direct-native"}');
});
