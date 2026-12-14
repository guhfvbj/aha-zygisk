/* ProtoHub Zygisk WebUI Controller
 * Zero external dependencies. Supports SukiSU Ultra / KernelSU / APatch WebUI dual-mode bridges:
 *   1) 3-arg async callback: window.ksu.exec(cmd, '{}', callbackName) -> window[callbackName](errno, stdout, stderr)
 *   2) 1-arg Promise or synchronous string bridge: window.ksu.exec(cmd) / window.kernelsu.exec(cmd)
 * Also integrates SukiSU Nova / KernelSU native package info APIs (getPackagesInfo, listPackages)
 * and ksu://icon/<packageName> icon loading with deterministic letter-avatar fallback.
 */
(function () {
  'use strict';

  const BACKEND_SCRIPT = '/data/adb/modules/protohub_zygisk/webui.sh';
  const EXEC_TIMEOUT_MS = 15000;
  const MAX_SCOPE_BYTES = 64 * 1024;
  const MAX_SCOPE_ENTRIES = 256;
  const MAX_PROCESS_NAME_LEN = 255;
  const PKG_INFO_BATCH_SIZE = 60;
  const PKG_PAGE_SIZE = 120;
  const PROCESS_NAME_RE = /^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+(:[a-zA-Z0-9_][a-zA-Z0-9_.]*)?$/;

  const AVATAR_PALETTE = [
    '#2e6f56', '#33658a', '#7c4d96', '#b05d2f',
    '#2f6e82', '#6b6e2f', '#8e4162', '#3d5a80',
  ];

  let cbCounter = 0;
  let toastTimer = null;

  const state = {
    activeTab: 'status',
    hasBridge: false,
    demoMode: false,
    scopeMode: 'apps',
    pkgFilter: 'user',
    pkgSearch: '',
    pkgDisplayLimit: PKG_PAGE_SIZE,
    logLevel: 'ALL',
    logKeyword: '',
    logLines: 120,
    rawScopeText: '',
    scopeEntries: [],
    packagesCache: { user: null, all: null },
    pkgMetaMap: new Map(),
    pendingAppSelection: new Set(),
    capturesApps: [],
    selectedCapturePkg: '',
    selectedCaptureRecords: [],
    modalRecord: null,
    modalPretty: true,
    toolsStorageDirs: ['/data/adb/modules/protohub_zygisk/tools', '/data/adb/protohub/tools'],
    toolsAgentCommand: 'python3 tools/protohub_cli.py tools list --json\n# MCP stdio server: python3 tools/protohub_mcp.py',
    toolsFiles: [],
    toolsAppGroups: [],
    toolsExpandedApps: new Set(),
    toolsFilterApp: 'ALL',
    toolsSearch: '',
    modalTool: null,
    confirmCallback: null,
    lastLogcat: '',
    lastDiagnostics: '',
    demoStore: null,
  };

  // ---------------- Encoding / Decoding & Utility Helpers ----------------

  function utf8ToBase64(text) {
    const str = String(text);
    if (typeof TextEncoder !== 'undefined') {
      const bytes = new TextEncoder().encode(str);
      let bin = '';
      for (let i = 0; i < bytes.length; i++) {
        bin += String.fromCharCode(bytes[i]);
      }
      return btoa(bin);
    }
    return btoa(unescape(encodeURIComponent(str)));
  }

  function base64ToUtf8(b64) {
    const clean = String(b64).replace(/[\r\n\s]+/g, '');
    const bin = atob(clean);
    const bytes = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) {
      bytes[i] = bin.charCodeAt(i);
    }
    if (typeof TextDecoder !== 'undefined') {
      return new TextDecoder('utf-8').decode(bytes);
    }
    let escaped = '';
    for (let i = 0; i < bytes.length; i++) {
      escaped += '%' + bytes[i].toString(16).padStart(2, '0');
    }
    return decodeURIComponent(escaped);
  }

  function utf8ByteLength(text) {
    if (typeof TextEncoder !== 'undefined') {
      return new TextEncoder().encode(String(text)).length;
    }
    return unescape(encodeURIComponent(String(text))).length;
  }

  function shellQuote(arg) {
    return "'" + String(arg).replace(/'/g, "'\"'\"'") + "'";
  }

  function escapeHtml(text) {
    return String(text == null ? '' : text)
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;')
      .replace(/'/g, '&#39;');
  }

  function formatBytes(bytes) {
    const n = Number(bytes) || 0;
    if (n < 1024) return n + ' B';
    if (n < 1024 * 1024) return (n / 1024).toFixed(1) + ' KiB';
    return (n / (1024 * 1024)).toFixed(2) + ' MiB';
  }

  function formatEpoch(sec) {
    const n = Number(sec) || 0;
    if (!n) return '--';
    const d = new Date(n > 1e12 ? n : n * 1000);
    if (Number.isNaN(d.getTime())) return '--';
    const pad = (v) => String(v).padStart(2, '0');
    return (
      d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate()) +
      ' ' + pad(d.getHours()) + ':' + pad(d.getMinutes()) + ':' + pad(d.getSeconds())
    );
  }

  function hashString(str) {
    let h = 2166136261;
    for (let i = 0; i < str.length; i++) {
      h ^= str.charCodeAt(i);
      h = Math.imul(h, 16777619);
    }
    return h >>> 0;
  }

  function getAppMeta(pkg) {
    return state.pkgMetaMap.get(pkg) || null;
  }

  function getAppDisplayName(pkg, fallbackLabel) {
    const meta = getAppMeta(pkg);
    if (meta && meta.appLabel) return meta.appLabel;
    if (fallbackLabel) return fallbackLabel;
    return pkg || '';
  }

  function getAvatarInitial(pkg, label) {
    const name = (label && label !== pkg) ? label.trim() : '';
    if (name) {
      return name.charAt(0).toUpperCase();
    }
    const parts = String(pkg || '').split('.').filter(Boolean);
    const seg = parts.length > 0 ? parts[parts.length - 1] : '?';
    return seg.charAt(0).toUpperCase();
  }

  function renderAppIconHtml(pkg, label, small) {
    const color = AVATAR_PALETTE[hashString(String(pkg || '')) % AVATAR_PALETTE.length];
    const initial = getAvatarInitial(pkg, label);
    const sizeCls = small ? ' app-icon-sm' : '';
    const imgHtml = state.hasBridge && !state.demoMode && pkg
      ? '<img class="app-icon-img" src="ksu://icon/' + encodeURIComponent(pkg) + '" loading="lazy" decoding="async" alt="">'
      : '';
    return (
      '<div class="app-icon-wrap' + sizeCls + '">' +
        '<span class="app-icon-fallback" style="background:' + color + '">' + escapeHtml(initial) + '</span>' +
        imgHtml +
      '</div>'
    );
  }

  // ---------------- Toast & Clipboard ----------------

  function showToast(msg) {
    const text = String(msg || '');
    if (!text) return;
    let nativeShown = false;
    try {
      if (window.ksu && typeof window.ksu.toast === 'function') {
        window.ksu.toast(text);
        nativeShown = true;
      } else if (window.kernelsu && typeof window.kernelsu.toast === 'function') {
        window.kernelsu.toast(text);
        nativeShown = true;
      }
    } catch (_) {
      nativeShown = false;
    }
    if (!nativeShown) {
      const el = document.getElementById('toastEl');
      if (!el) return;
      el.textContent = text;
      el.classList.remove('hidden');
      if (toastTimer) clearTimeout(toastTimer);
      toastTimer = setTimeout(() => {
        el.classList.add('hidden');
      }, 2400);
    }
  }

  async function copyText(text, successMsg) {
    const content = String(text || '');
    if (!content) {
      showToast('没有可复制的内容');
      return;
    }
    try {
      if (navigator.clipboard && typeof navigator.clipboard.writeText === 'function') {
        await navigator.clipboard.writeText(content);
        showToast(successMsg || '已复制');
        return;
      }
    } catch (_) {
      // Fall through to legacy textarea copy for Android WebView compatibility
    }
    try {
      const ta = document.createElement('textarea');
      ta.value = content;
      ta.setAttribute('readonly', '');
      ta.style.position = 'fixed';
      ta.style.opacity = '0';
      document.body.appendChild(ta);
      ta.select();
      const ok = document.execCommand('copy');
      document.body.removeChild(ta);
      showToast(ok ? (successMsg || '已复制') : '复制失败，请手动长按选择');
    } catch (_) {
      showToast('复制失败，请手动长按选择');
    }
  }

  // ---------------- Dual-Mode KernelSU / SukiSU Ultra Bridge ----------------

  function detectBridge() {
    if (window.ksu && typeof window.ksu.exec === 'function') return window.ksu;
    if (window.kernelsu && typeof window.kernelsu.exec === 'function') return window.kernelsu;
    return null;
  }

  function decodeBackendPayload(rawStdout, stderr, errno) {
    const text = String(rawStdout || '').trim();
    if (!text) {
      const errDetail = String(stderr || '').trim();
      throw new Error(errDetail || ('命令返回为空 (errno=' + (errno != null ? errno : 'unknown') + ')'));
    }
    const lastLine = text.includes('\n') ? text.split(/\r?\n/).filter(Boolean).pop() : text;
    let jsonText;
    if (lastLine.startsWith('{')) {
      jsonText = lastLine;
    } else {
      try {
        jsonText = base64ToUtf8(lastLine);
      } catch (e) {
        throw new Error('后端响应解码失败: ' + (stderr || lastLine.slice(0, 120)));
      }
    }
    let parsed;
    try {
      parsed = JSON.parse(jsonText);
    } catch (e) {
      throw new Error('后端 JSON 解析失败: ' + jsonText.slice(0, 120));
    }
    if (!parsed || parsed.ok === false) {
      throw new Error((parsed && parsed.error) || stderr || '命令执行失败');
    }
    return parsed;
  }

  function runBridgeCommand(bridge, cmd) {
    return new Promise((resolve, reject) => {
      let settled = false;
      const finish = (err, payload) => {
        if (settled) return;
        settled = true;
        if (err) reject(err);
        else resolve(payload);
      };

      const normalizeResult = (res) => {
        if (res && typeof res === 'object') {
          const out = res.stdout != null ? res.stdout : '';
          const err = res.stderr != null ? res.stderr : '';
          const code = res.errno != null ? res.errno : 0;
          try {
            finish(null, decodeBackendPayload(out, err, code));
          } catch (e) {
            finish(e);
          }
          return;
        }
        try {
          finish(null, decodeBackendPayload(String(res == null ? '' : res), '', 0));
        } catch (e) {
          finish(e);
        }
      };

      const runOneArgFallback = () => {
        try {
          const ret = bridge.exec(cmd);
          if (ret && typeof ret.then === 'function') {
            ret.then(normalizeResult, (err) => finish(err instanceof Error ? err : new Error(String(err))));
          } else {
            normalizeResult(ret);
          }
        } catch (e) {
          finish(e instanceof Error ? e : new Error(String(e)));
        }
      };

      // Mode 1: Modern 3-arg async callback bridge
      const cbName = '__protohub_ksu_cb_' + (++cbCounter) + '_' + Math.random().toString(36).slice(2, 8);
      let timer = null;
      const cleanup = () => {
        if (timer) {
          clearTimeout(timer);
          timer = null;
        }
        try {
          delete window[cbName];
        } catch (_) {
          window[cbName] = undefined;
        }
      };

      window[cbName] = function (errno, stdout, stderr) {
        cleanup();
        try {
          finish(null, decodeBackendPayload(stdout, stderr, errno));
        } catch (e) {
          finish(e);
        }
      };

      try {
        const ret = bridge.exec(cmd, '{}', cbName);
        if (ret && typeof ret.then === 'function') {
          cleanup();
          ret.then(normalizeResult, (err) => finish(err instanceof Error ? err : new Error(String(err))));
          return;
        }
        if (typeof ret === 'string' && ret.length > 0) {
          cleanup();
          normalizeResult(ret);
          return;
        }
        timer = setTimeout(() => {
          cleanup();
          finish(new Error('Root 命令执行超时 (' + (EXEC_TIMEOUT_MS / 1000) + 's)'));
        }, EXEC_TIMEOUT_MS);
      } catch (_) {
        cleanup();
        runOneArgFallback();
      }
    });
  }

  async function execRoot(args) {
    if (state.demoMode) {
      return execDemo(args);
    }
    const bridge = detectBridge();
    if (!bridge) {
      throw new Error('未检测到 SukiSU Ultra / KernelSU WebUI 桥接环境');
    }
    const argList = Array.isArray(args) ? args : [String(args)];
    const cmd = 'sh ' + shellQuote(BACKEND_SCRIPT) + ' ' + argList.map(shellQuote).join(' ');
    return runBridgeCommand(bridge, cmd);
  }

  // ---------------- Native SukiSU Nova / KernelSU Package Info Resolution ----------------

  function getNativeListPackagesProvider() {
    const roots = [window.ksu, window.kernelsu].filter(Boolean);
    for (const root of roots) {
      try {
        if (typeof root.pm === 'function') {
          const pmObj = root.pm();
          if (pmObj && typeof pmObj.listPackages === 'function') {
            return (type) => pmObj.listPackages(type);
          }
        }
      } catch (_) {
      }
      if (typeof root.listPackages === 'function') {
        return (type) => root.listPackages(type);
      }
    }
    return null;
  }

  function getNativePackageInfoProvider() {
    const roots = [window.ksu, window.kernelsu].filter(Boolean);
    for (const root of roots) {
      try {
        if (typeof root.pm === 'function') {
          const pmObj = root.pm();
          if (pmObj && typeof pmObj.getPackagesInfo === 'function') {
            return (arg) => pmObj.getPackagesInfo(arg);
          }
        }
      } catch (_) {
      }
      if (typeof root.getPackagesInfo === 'function') {
        return (arg) => root.getPackagesInfo(arg);
      }
    }
    return null;
  }

  function parsePackagesInfoResponse(raw) {
    if (!raw) return [];
    if (Array.isArray(raw)) return raw;
    if (typeof raw === 'string') {
      try {
        const parsed = JSON.parse(raw);
        return Array.isArray(parsed) ? parsed : [];
      } catch (_) {
        return [];
      }
    }
    return [];
  }

  async function resolvePackagesMetadata(pkgNames) {
    const missing = [];
    for (const pkg of pkgNames) {
      if (pkg && !state.pkgMetaMap.has(pkg)) {
        missing.push(pkg);
      }
    }
    if (missing.length === 0) return false;

    if (state.demoMode && state.demoStore) {
      for (const pkg of missing) {
        if (state.demoStore.pkgMeta[pkg]) {
          state.pkgMetaMap.set(pkg, state.demoStore.pkgMeta[pkg]);
        }
      }
      return true;
    }

    const provider = getNativePackageInfoProvider();
    if (!provider) return false;

    let updated = false;
    for (let i = 0; i < missing.length; i += PKG_INFO_BATCH_SIZE) {
      const chunk = missing.slice(i, i + PKG_INFO_BATCH_SIZE);
      let raw = null;
      try {
        const ret = provider(JSON.stringify(chunk));
        raw = (ret && typeof ret.then === 'function') ? await ret : ret;
      } catch (_) {
        // Fallback: some builds accept an array directly
        try {
          const ret2 = provider(chunk);
          raw = (ret2 && typeof ret2.then === 'function') ? await ret2 : ret2;
        } catch (_) {
          raw = null;
        }
      }
      const list = parsePackagesInfoResponse(raw);
      for (const info of list) {
        if (!info || !info.packageName) continue;
        state.pkgMetaMap.set(info.packageName, {
          packageName: info.packageName,
          appLabel: info.appLabel || info.label || '',
          versionName: info.versionName || '',
          versionCode: info.versionCode != null ? String(info.versionCode) : '',
          isSystem: Boolean(info.isSystem),
          uid: info.uid != null ? Number(info.uid) : 0,
        });
        updated = true;
      }
    }
    return updated;
  }

  // ---------------- Scope Validation (Isomorphic to scope.hpp) ----------------

  function validateScopeText(rawText) {
    const text = String(rawText == null ? '' : rawText);
    const bytes = utf8ByteLength(text);
    if (bytes > MAX_SCOPE_BYTES) {
      return { valid: false, bytes, entries: [], error: '总大小超过 64 KiB 上限 (' + bytes + ' B)' };
    }
    if (text.indexOf('\0') !== -1) {
      return { valid: false, bytes, entries: [], error: '包含非法 NUL (\\0) 字节' };
    }
    const lines = text.split('\n');
    const entries = [];
    for (let i = 0; i < lines.length; i++) {
      let line = lines[i];
      const hashIdx = line.indexOf('#');
      if (hashIdx !== -1) line = line.slice(0, hashIdx);
      line = line.replace(/^[ \t\r\v\f]+|[ \t\r\v\f]+$/g, '');
      if (!line) continue;
      if (entries.length >= MAX_SCOPE_ENTRIES) {
        return { valid: false, bytes, entries: [], error: '有效进程条目超过 256 条上限' };
      }
      if (utf8ByteLength(line) > MAX_PROCESS_NAME_LEN) {
        return { valid: false, bytes, entries: [], error: '第 ' + (i + 1) + ' 行超过 255 字节上限' };
      }
      if (!PROCESS_NAME_RE.test(line)) {
        return { valid: false, bytes, entries: [], error: '第 ' + (i + 1) + ' 行进程名格式非法: ' + line };
      }
      entries.push(line);
    }
    return { valid: true, bytes, entries, error: '' };
  }

  function buildMergedScopeText(rawText, selectedMainPkgs) {
    const originalLines = String(rawText || '').split(/\r?\n/);
    const keptLines = [];
    const seenMain = new Set();

    for (let i = 0; i < originalLines.length; i++) {
      const orig = originalLines[i];
      let stripped = orig;
      const hashIdx = stripped.indexOf('#');
      if (hashIdx !== -1) stripped = stripped.slice(0, hashIdx);
      stripped = stripped.replace(/^[ \t\r\v\f]+|[ \t\r\v\f]+$/g, '');

      if (!stripped) {
        keptLines.push(orig);
        continue;
      }
      if (stripped.indexOf(':') !== -1) {
        keptLines.push(orig);
        continue;
      }
      if (selectedMainPkgs.has(stripped)) {
        if (!seenMain.has(stripped)) {
          keptLines.push(orig);
          seenMain.add(stripped);
        }
      }
    }

    const toAppend = Array.from(selectedMainPkgs)
      .filter((pkg) => !seenMain.has(pkg))
      .sort();

    if (toAppend.length > 0) {
      if (keptLines.length > 0 && keptLines[keptLines.length - 1].trim() !== '') {
        keptLines.push('');
      }
      for (const pkg of toAppend) {
        keptLines.push(pkg);
      }
    }

    while (keptLines.length > 0 && keptLines[keptLines.length - 1] === '') {
      keptLines.pop();
    }
    return keptLines.length > 0 ? keptLines.join('\n') + '\n' : '';
  }

  // ---------------- Protocol Tool Contract Parsing (Per-App Grouping) ----------------

  function parseToolFilesIntoAppGroups(files) {
    const byPkg = new Map();

    const ensureGroup = (pkg, appNameHint) => {
      const key = pkg || 'unknown.app';
      if (!byPkg.has(key)) {
        byPkg.set(key, {
          packageName: key,
          appNameHint: appNameHint || '',
          tools: [],
          sources: [],
        });
      }
      const g = byPkg.get(key);
      if (!g.appNameHint && appNameHint) g.appNameHint = appNameHint;
      return g;
    };

    const addSourceOnce = (group, fileMeta) => {
      if (!group.sources.some((s) => s.path === fileMeta.path)) {
        group.sources.push({
          source: fileMeta.source,
          name: fileMeta.name,
          path: fileMeta.path,
          bytes: fileMeta.bytes,
          mtime: fileMeta.mtime,
        });
      }
    };

    for (const file of files) {
      if (!file || !file.content_b64) continue;
      let doc;
      try {
        doc = JSON.parse(base64ToUtf8(file.content_b64));
      } catch (_) {
        continue;
      }
      if (!doc || typeof doc !== 'object') continue;

      // Format 1: protohub.contract.draft.v1 output from tools/distill_ndjson.py
      if (Array.isArray(doc.apps)) {
        for (const app of doc.apps) {
          if (!app || typeof app !== 'object') continue;
          const pkg = app.package_name || app.package || file.name.replace(/\.json$/i, '');
          const group = ensureGroup(pkg, app.app_name || '');
          addSourceOnce(group, file);

          const endpointByKey = new Map();
          if (Array.isArray(app.endpoints)) {
            for (const ep of app.endpoints) {
              if (ep && ep.endpoint_key) endpointByKey.set(ep.endpoint_key, ep);
            }
          }

          const rawTools = Array.isArray(app.draft_tools)
            ? app.draft_tools
            : (Array.isArray(app.tools) ? app.tools : []);
          for (const t of rawTools) {
            if (!t || typeof t !== 'object') continue;
            const ep = t.endpoint_key ? endpointByKey.get(t.endpoint_key) : null;
            group.tools.push({
              name: t.name || t.tool_name || 'unnamed_tool',
              description: t.description || '',
              packageName: pkg,
              method: t.method || (ep && ep.method) || '',
              stack: t.stack || (ep && ep.stack) || '',
              endpointKey: t.endpoint_key || (ep && ep.endpoint_key) || '',
              observedPages: (ep && ep.observed_pages) || t.observed_pages || [],
              parameters: (ep && ep.parameters) || t.parameters || [],
              inputSchema: t.input_schema || null,
              outputSchema: t.output_schema || (ep && ep.response_schema) || null,
              errorVariants: (ep && ep.error_variants) || t.error_variants || [],
              sourcePath: file.path,
              sourceName: file.name,
              rawContract: t,
            });
          }
        }
        continue;
      }

      // Format 2: Simplified per-app tool JSON { package/package_name, app_name?, tools/draft_tools: [...] }
      const pkg = doc.package_name || doc.package || file.name.replace(/\.json$/i, '');
      const rawTools = Array.isArray(doc.tools)
        ? doc.tools
        : (Array.isArray(doc.draft_tools) ? doc.draft_tools : []);
      if (rawTools.length > 0) {
        const group = ensureGroup(pkg, doc.app_name || doc.appLabel || '');
        addSourceOnce(group, file);
        for (const t of rawTools) {
          if (!t || typeof t !== 'object') continue;
          group.tools.push({
            name: t.name || t.tool_name || 'unnamed_tool',
            description: t.description || '',
            packageName: pkg,
            method: t.method || '',
            stack: t.stack || '',
            endpointKey: t.endpoint_key || t.endpoint || '',
            observedPages: t.observed_pages || [],
            parameters: t.parameters || [],
            inputSchema: t.input_schema || null,
            outputSchema: t.output_schema || t.response_schema || null,
            errorVariants: t.error_variants || [],
            sourcePath: file.path,
            sourceName: file.name,
            rawContract: t,
          });
        }
      }
    }

    return Array.from(byPkg.values()).sort((a, b) => {
      if (b.tools.length !== a.tools.length) return b.tools.length - a.tools.length;
      return a.packageName.localeCompare(b.packageName);
    });
  }

  // ---------------- Demo Mode (Standalone Browser Preview) ----------------

  function initDemoStore() {
    const nowSec = Math.floor(Date.now() / 1000);
    const sampleRecords = [
      {
        timestamp_ms: Date.now() - 48000,
        process_name: 'com.example.shop',
        package_name: 'com.example.shop',
        stack: 'okhttp',
        method: 'GET',
        url: 'https://api.shop.example.com/v1/items/10086?page=1&sort=hot',
        host: 'api.shop.example.com',
        path: '/v1/items/10086',
        normalized_path: '/v1/items/{id}',
        endpoint_key: 'GET api.shop.example.com/v1/items/{id}',
        query_params: { page: ['1'], sort: ['hot'] },
        request_headers: { 'User-Agent': 'ShopApp/9.2 Android', 'X-Device-Id': 'demo-9f2a' },
        request_content_type: '',
        request_body: '',
        request_body_truncated: false,
        status_code: 200,
        response_headers: { 'Content-Type': 'application/json; charset=utf-8', 'X-Trace': 'tr-001' },
        response_content_type: 'application/json; charset=utf-8',
        response_body: JSON.stringify({ code: 0, data: { id: 10086, title: 'Mechanical Keyboard', price: 299.0, stock: 18 } }),
        response_body_truncated: false,
        duration_ms: 41,
        error: '',
        page_activity: 'com.example.shop.ui.ItemDetailActivity',
        page_offset_ms: 320,
        schema_fingerprint: 'json:4f91a0e32d18c7b1',
        sample_reason: 'ACCEPT_INITIAL',
        duplicate_suppressed_count: 5,
      },
      {
        timestamp_ms: Date.now() - 19000,
        process_name: 'com.example.shop',
        package_name: 'com.example.shop',
        stack: 'mtop',
        method: 'MTOP',
        url: 'mtop://mtop.inner/mtop.shop.cart.query/2.0',
        host: 'mtop.inner',
        path: '/mtop.shop.cart.query/2.0',
        normalized_path: '/mtop.shop.cart.query/2.0',
        endpoint_key: 'MTOP mtop.inner/mtop.shop.cart.query/2.0',
        query_params: {},
        request_headers: { 'x-mtop-api': 'mtop.shop.cart.query', 'x-mtop-v': '2.0' },
        request_content_type: 'application/json',
        request_body: JSON.stringify({ cartFrom: 'home', pageSize: 20 }),
        request_body_truncated: false,
        status_code: 429,
        response_headers: { 'Content-Type': 'application/json' },
        response_content_type: 'application/json',
        response_body: JSON.stringify({ ret: ['FAIL_SYS_TRAFFIC_LIMIT'], retry_after: 10 }),
        response_body_truncated: false,
        duration_ms: 68,
        error: '',
        page_activity: 'com.example.shop.ui.CartActivity',
        page_offset_ms: 140,
        schema_fingerprint: 'json:9c03b71a44e2d801',
        sample_reason: 'ACCEPT_ERROR_RESERVE',
        duplicate_suppressed_count: 1,
      },
    ];

    const demoShopContract = {
      schema_version: 'protohub.contract.draft.v1',
      apps: [
        {
          package_name: 'com.example.shop',
          endpoints: [
            {
              endpoint_key: 'GET api.shop.example.com/v1/items/{id}',
              method: 'GET',
              stack: 'okhttp',
              observed_pages: ['com.example.shop.ui.ItemDetailActivity'],
              parameters: [
                { name: 'page', in: 'query', role: 'required', types: ['integer'], pagination_candidate: true },
                { name: 'sort', in: 'query', role: 'optional', types: ['string'], enum_candidates: ['hot', 'new'] },
              ],
              response_schema: {
                type: 'object',
                properties: {
                  code: { type: 'integer' },
                  data: { type: 'object', properties: { id: { type: 'integer' }, title: { type: 'string' }, price: { type: 'number' } } },
                },
              },
              error_variants: [],
            },
            {
              endpoint_key: 'MTOP mtop.inner/mtop.shop.cart.query/2.0',
              method: 'MTOP',
              stack: 'mtop',
              observed_pages: ['com.example.shop.ui.CartActivity'],
              parameters: [
                { name: 'cartFrom', in: 'body', role: 'required', types: ['string'] },
                { name: 'pageSize', in: 'body', role: 'optional', types: ['integer'], pagination_candidate: true },
              ],
              response_schema: { type: 'object', properties: { ret: { type: 'array' }, data: { type: 'object' } } },
              error_variants: [{ status_code: 429, response_schema: { type: 'object', properties: { retry_after: { type: 'integer' } } } }],
            },
          ],
          draft_tools: [
            {
              name: 'shop_get_v1_items_id',
              description: '查询商品详情与实时库存价格',
              method: 'GET',
              stack: 'okhttp',
              endpoint_key: 'GET api.shop.example.com/v1/items/{id}',
              input_schema: {
                type: 'object',
                properties: { page: { type: 'integer' }, sort: { type: 'string', enum: ['hot', 'new'] } },
                required: ['page'],
              },
            },
            {
              name: 'shop_mtop_cart_query',
              description: '拉取当前账号购物车条目列表',
              method: 'MTOP',
              stack: 'mtop',
              endpoint_key: 'MTOP mtop.inner/mtop.shop.cart.query/2.0',
              input_schema: {
                type: 'object',
                properties: { cartFrom: { type: 'string' }, pageSize: { type: 'integer' } },
                required: ['cartFrom'],
              },
            },
          ],
        },
      ],
    };

    const demoReaderTools = {
      package: 'com.demo.reader',
      app_name: '阅读器 Demo',
      tools: [
        {
          name: 'reader_search_books',
          description: '按关键词搜索书架与公开目录',
          method: 'GET',
          stack: 'okhttp',
          endpoint_key: 'GET api.reader.demo/v1/books/search',
          observed_pages: ['com.demo.reader.SearchActivity'],
          input_schema: {
            type: 'object',
            properties: { q: { type: 'string' }, limit: { type: 'integer' } },
            required: ['q'],
          },
          output_schema: {
            type: 'object',
            properties: { items: { type: 'array' }, total: { type: 'integer' } },
          },
        },
      ],
    };

    const shopJsonStr = JSON.stringify(demoShopContract);
    const readerJsonStr = JSON.stringify(demoReaderTools);

    state.demoStore = {
      scopeRaw: '# ProtoHub Zygisk Target Process Scope Whitelist\ncom.example.shop\ncom.example.shop:worker\ncom.demo.reader\n',
      userPackages: ['com.example.shop', 'com.demo.reader', 'com.demo.music', 'com.demo.weather'],
      systemPackages: ['com.android.settings', 'com.android.vending'],
      pkgMeta: {
        'com.example.shop': { packageName: 'com.example.shop', appLabel: '示例商城', versionName: '9.2.1', isSystem: false },
        'com.demo.reader': { packageName: 'com.demo.reader', appLabel: '阅读器 Demo', versionName: '4.1.0', isSystem: false },
        'com.demo.music': { packageName: 'com.demo.music', appLabel: '云音乐 Demo', versionName: '6.8.3', isSystem: false },
        'com.demo.weather': { packageName: 'com.demo.weather', appLabel: '天气助手', versionName: '2.4.0', isSystem: false },
        'com.android.settings': { packageName: 'com.android.settings', appLabel: '设置', versionName: '17', isSystem: true },
        'com.android.vending': { packageName: 'com.android.vending', appLabel: '应用商店', versionName: '44.2', isSystem: true },
      },
      runningPids: { 'com.example.shop': 14208, 'com.example.shop:worker': 14291, 'com.demo.music': 9821 },
      captures: {
        'com.example.shop': {
          shards: 2,
          total_bytes: 18432,
          latest_mtime: nowSec - 19,
          path: '/sdcard/Android/data/com.example.shop/files/protohub_captures',
          lines: sampleRecords.map((r) => JSON.stringify(r)),
        },
        'com.demo.reader': {
          shards: 0,
          total_bytes: 0,
          latest_mtime: 0,
          path: '/sdcard/Android/data/com.demo.reader/files/protohub_captures',
          lines: [],
        },
      },
      toolFiles: [
        {
          source: 'module',
          name: 'com.example.shop.json',
          path: '/data/adb/modules/protohub_zygisk/tools/com.example.shop.json',
          bytes: utf8ByteLength(shopJsonStr),
          mtime: nowSec - 120,
          content_b64: utf8ToBase64(shopJsonStr),
        },
        {
          source: 'adb',
          name: 'com.demo.reader.json',
          path: '/data/adb/protohub/tools/com.demo.reader.json',
          bytes: utf8ByteLength(readerJsonStr),
          mtime: nowSec - 300,
          content_b64: utf8ToBase64(readerJsonStr),
        },
      ],
    };
  }

  function execDemo(args) {
    if (!state.demoStore) initDemoStore();
    const store = state.demoStore;
    const cmd = args[0];
    const parsed = validateScopeText(store.scopeRaw);

    if (cmd === 'status') {
      const procs = parsed.entries.map((proc) => {
        const pid = store.runningPids[proc] || 0;
        return {
          process: proc,
          package: proc.split(':')[0],
          running: pid > 0,
          pid,
          resident_so_maps: 0,
        };
      });
      return Promise.resolve({
        ok: true,
        module: {
          id: 'protohub_zygisk',
          name: 'ProtoHub Zygisk Runtime',
          version: 'v0.2.0',
          version_code: '2',
          enabled: true,
          state: 'active',
          staged_update: false,
        },
        zygisk: { implementation: 'Zygisk Next', version: 'v1.5.2', active: true },
        dex: { exists: true, bytes: 156420, sha256_12: '9a4f31c8b20e' },
        scope: {
          valid: parsed.valid,
          count: parsed.entries.length,
          running_count: procs.filter((p) => p.running).length,
          error: parsed.error,
          staged_diff: false,
        },
        processes: procs,
      });
    }

    if (cmd === 'packages') {
      const filter = args[1] || 'user';
      const list = filter === 'all' ? store.userPackages.concat(store.systemPackages) : store.userPackages;
      const exactSet = new Set(parsed.entries.filter((e) => e.indexOf(':') === -1));
      const subSet = new Set(parsed.entries.filter((e) => e.indexOf(':') !== -1).map((e) => e.split(':')[0]));
      return Promise.resolve({
        ok: true,
        filter,
        packages: list.slice().sort().map((pkg) => ({
          package: pkg,
          in_scope: exactSet.has(pkg),
          has_subprocesses: subSet.has(pkg),
          running: Boolean(store.runningPids[pkg]),
          pid: store.runningPids[pkg] || 0,
        })),
      });
    }

    if (cmd === 'scope-get') {
      return Promise.resolve({
        ok: true,
        exists: true,
        bytes: parsed.bytes,
        valid: parsed.valid,
        error: parsed.error,
        count: parsed.entries.length,
        staged_diff: false,
        entries: parsed.entries,
        raw: store.scopeRaw,
      });
    }

    if (cmd === 'scope-set') {
      const decoded = args[1] ? base64ToUtf8(args[1]) : '';
      const check = validateScopeText(decoded);
      if (!check.valid) return Promise.reject(new Error(check.error));
      store.scopeRaw = decoded;
      return Promise.resolve({
        ok: true,
        saved: true,
        bytes: check.bytes,
        count: check.entries.length,
        entries: check.entries,
      });
    }

    if (cmd === 'restart') {
      const pkg = args[1];
      Object.keys(store.runningPids).forEach((k) => {
        if (k === pkg || k.startsWith(pkg + ':')) delete store.runningPids[k];
      });
      return Promise.resolve({ ok: true, package: pkg, stopped: true });
    }

    if (cmd === 'captures') {
      const uniquePkgs = Array.from(new Set(parsed.entries.map((e) => e.split(':')[0]))).sort();
      store.captureModes = store.captureModes || { 'com.example.shop': 'auth_only' };
      return Promise.resolve({
        ok: true,
        apps: uniquePkgs.map((pkg) => {
          const item = store.captures[pkg] || {
            shards: 0,
            total_bytes: 0,
            latest_mtime: 0,
            path: '/sdcard/Android/data/' + pkg + '/files/protohub_captures',
          };
          return {
            package: pkg,
            shards: item.shards,
            external_shards: item.shards,
            internal_shards: 0,
            total_bytes: item.total_bytes,
            latest_mtime: item.latest_mtime,
            capture_mode: store.captureModes[pkg] || 'full',
            path: item.path,
          };
        }),
      });
    }

    if (cmd === 'capture-mode') {
      const pkg = args[1];
      const next = args[2] || 'get';
      store.captureModes = store.captureModes || { 'com.example.shop': 'auth_only' };
      if (next !== 'get') {
        store.captureModes[pkg] = next === 'drop' ? 'full' : next;
      }
      const mode = store.captureModes[pkg] || 'full';
      return Promise.resolve({
        ok: true,
        package: pkg,
        mode,
        raw_mode: mode === 'full' ? 'drop' : mode,
        rules: 2,
        path: '/sdcard/Android/data/' + pkg + '/files/protohub_captures/settled_endpoints.txt',
      });
    }

    if (cmd === 'capture-tail') {
      const pkg = args[1];
      const limit = Number(args[2]) || 20;
      const item = store.captures[pkg];
      const lines = item ? item.lines.slice(-limit) : [];
      return Promise.resolve({
        ok: true,
        package: pkg,
        shard_path: item && item.shards > 0 ? item.path + '/capture-1735689601200-0001.jsonl' : '',
        shard_name: item && item.shards > 0 ? 'capture-1735689601200-0001.jsonl' : '',
        limit,
        lines,
      });
    }

    if (cmd === 'capture-export') {
      const pkg = args[1];
      const item = store.captures[pkg];
      return Promise.resolve({
        ok: true,
        package: pkg,
        export_dir: '/sdcard/Download/ProtoHubCaptures/' + pkg,
        exported_files: item ? item.shards : 0,
        total_bytes: item ? item.total_bytes : 0,
      });
    }

    if (cmd === 'capture-clear') {
      const pkg = args[1];
      const item = store.captures[pkg];
      const deleted = item ? item.shards : 0;
      if (item) {
        item.shards = 0;
        item.total_bytes = 0;
        item.latest_mtime = 0;
        item.lines = [];
      }
      return Promise.resolve({ ok: true, package: pkg, deleted_files: deleted });
    }

    if (cmd === 'tools') {
      return Promise.resolve({
        ok: true,
        storage_dirs: ['/data/adb/modules/protohub_zygisk/tools', '/data/adb/protohub/tools'],
        agent_command: 'PROTOHUB_RAW_JSON=1 sh /data/adb/modules/protohub_zygisk/webui.sh tools',
        files: store.toolFiles.slice(),
      });
    }

    if (cmd === 'tool-delete') {
      const src = args[1];
      const fname = args[2];
      store.toolFiles = store.toolFiles.filter((f) => !(f.source === src && f.name === fname));
      return Promise.resolve({ ok: true, source: src, name: fname, deleted: true });
    }

    if (cmd === 'sync-settled') {
      const groups = parseToolFilesIntoAppGroups(store.toolFiles);
      const synced = groups.map((g) => ({
        package: g.packageName,
        rules: g.tools.filter((t) => Boolean(t.endpointKey)).length,
        path: '/sdcard/Android/data/' + g.packageName + '/files/protohub_captures/settled_endpoints.txt',
      }));
      return Promise.resolve({ ok: true, synced });
    }

    if (cmd === 'logs') {
      return Promise.resolve({
        ok: true,
        lines_requested: Number(args[1]) || 120,
        diagnostics: [
          'ProtoHub Zygisk Runtime',
          'Active version  v0.2.0',
          'Active DEX  156420 bytes',
          'Configured process entries  ' + parsed.entries.length,
          '  com.example.shop  pid=14208  resident_so_maps=0',
        ].join('\n'),
        logcat: [
          '12-14 02:10:01.102 I/ProtoHubZygisk(14208): preAppSpecialize matched com.example.shop (dex=156420 bytes, transport=sealed-memfd)',
          '12-14 02:10:01.148 I/ProtoHubZygisk(14208): Java runtime handed off for com.example.shop (memfd unmapped, dlclose scheduled)',
          '12-14 02:10:01.415 I/ProtoHubZygisk(14208): TrafficProbePlugin attached (process=com.example.shop, initialProbesAttached=2, liveClients=2)',
          '12-14 02:10:01.418 D/ProtoHubZygisk(14208): OkHttpNetworkProbe attached to okhttp3.OkHttpClient (field=interceptors, totalInterceptors=3)',
          '12-14 02:11:12.804 W/ProtoHubZygisk(14208): RotatingNdjsonWriter rotated active shard capture-1735689601200-0001.jsonl',
        ].join('\n'),
      });
    }

    return Promise.reject(new Error('Demo mode unsupported command: ' + cmd));
  }

  // ---------------- Tab 1: Status ----------------

  async function loadStatus() {
    const badge = document.getElementById('statusStateBadge');
    const alertEl = document.getElementById('statusAlert');
    const listEl = document.getElementById('processList');
    const dot = document.getElementById('headerStatusDot');
    alertEl.classList.add('hidden');

    try {
      const data = await execRoot(['status']);
      const mod = data.module || {};
      const zyg = data.zygisk || {};
      const dex = data.dex || {};
      const sc = data.scope || {};

      document.getElementById('headerVersion').textContent = mod.version || 'v0.2.0';
      document.getElementById('mVersion').textContent = (mod.version || '--') + ' (' + (mod.version_code || '-') + ')';
      document.getElementById('mZygisk').textContent = (zyg.implementation || 'Unknown') + (zyg.version ? ' ' + zyg.version : '');
      document.getElementById('mDexSize').textContent = dex.exists ? formatBytes(dex.bytes) : '缺失';
      document.getElementById('mDexHash').textContent = dex.sha256_12 || '--';
      document.getElementById('mScopeCount').textContent = sc.valid ? (sc.count + ' 条') : '语法异常';
      document.getElementById('mRunningCount').textContent = (sc.running_count || 0) + ' / ' + (sc.count || 0);

      if (mod.enabled) {
        badge.textContent = state.demoMode ? '演示运行中' : '已启用';
        badge.className = 'badge badge-ok';
        dot.className = 'brand-dot ok';
      } else {
        badge.textContent = mod.state === 'pending_remove' ? '待移除' : '已禁用';
        badge.className = 'badge badge-err';
        dot.className = 'brand-dot err';
      }

      const warnings = [];
      if (!sc.valid) warnings.push('scope.conf 校验失败（已触发 Fail-Closed，未准入任何进程）：' + (sc.error || '未知错误'));
      if (sc.staged_diff) warnings.push('检测到待重启的 modules_update/scope.conf 与活跃配置不一致，建议核对。');
      if (mod.staged_update) warnings.push('存在待重启生效的模块更新。');
      if (!dex.exists) warnings.push('未找到活跃 dex/classes.dex。');
      if (warnings.length > 0) {
        alertEl.textContent = warnings.join(' ');
        alertEl.className = 'inline-alert' + (!sc.valid || !dex.exists ? ' err' : '');
      }

      const procs = Array.isArray(data.processes) ? data.processes : [];
      if (procs.length === 0) {
        listEl.innerHTML = '<div class="empty-state">尚未配置白名单进程。请切换到「作用域」页勾选目标应用。</div>';
        return;
      }

      await resolvePackagesMetadata(procs.map((p) => p.package));

      listEl.innerHTML = procs.map((p) => {
        const displayName = getAppDisplayName(p.package);
        const hasDistinctName = displayName && displayName !== p.package;
        const runningBadge = p.running
          ? '<span class="chip chip-ok">PID ' + escapeHtml(p.pid) + '</span>'
          : '<span class="chip chip-muted">未运行</span>';
        const mapsBadge = p.running
          ? (p.resident_so_maps === 0
              ? '<span class="chip chip-ok mono">resident_so_maps=0</span>'
              : '<span class="chip chip-err mono">resident_so_maps=' + escapeHtml(p.resident_so_maps) + '</span>')
          : '';
        return (
          '<div class="row-card">' +
            renderAppIconHtml(p.package, displayName, true) +
            '<div class="row-main">' +
              '<div class="row-title' + (hasDistinctName ? '' : ' mono') + '">' + escapeHtml(hasDistinctName ? displayName : p.process) + '</div>' +
              (hasDistinctName ? '<div class="row-sub mono">' + escapeHtml(p.process) + '</div>' : '') +
              '<div class="row-meta">' + runningBadge + mapsBadge + '</div>' +
            '</div>' +
            '<div class="row-actions">' +
              '<button type="button" class="btn btn-outline btn-sm" data-restart-pkg="' + escapeHtml(p.package) + '">重启</button>' +
            '</div>' +
          '</div>'
        );
      }).join('');
    } catch (e) {
      badge.textContent = '不可用';
      badge.className = 'badge badge-err';
      dot.className = 'brand-dot err';
      alertEl.textContent = e.message;
      alertEl.className = 'inline-alert err';
      listEl.innerHTML = '<div class="empty-state">无法读取运行状态</div>';
    }
  }

  async function restartPackage(pkg) {
    if (!pkg) return;
    try {
      await execRoot(['restart', pkg]);
      showToast('已强停 ' + getAppDisplayName(pkg) + '，下次打开应用即刻生效');
      loadStatus();
    } catch (e) {
      showToast('强停失败: ' + e.message);
    }
  }

  // ---------------- Tab 2: Scope ----------------

  async function loadScopeData(forcePackages) {
    try {
      const scopeResp = await execRoot(['scope-get']);
      state.rawScopeText = scopeResp.raw || '';
      state.scopeEntries = Array.isArray(scopeResp.entries) ? scopeResp.entries : [];

      const editor = document.getElementById('rawScopeEditor');
      editor.value = state.rawScopeText;
      updateRawScopeValidation();

      state.pendingAppSelection = new Set(
        state.scopeEntries.filter((e) => e.indexOf(':') === -1)
      );

      if (state.scopeMode === 'apps') {
        await loadPackagesList(forcePackages);
      }
    } catch (e) {
      const alertEl = document.getElementById('scopeAppsAlert');
      alertEl.textContent = '读取 scope.conf 失败: ' + e.message;
      alertEl.className = 'inline-alert err';
    }
  }

  async function loadPackagesList(forceReload) {
    const queryFilter = state.pkgFilter === 'all' ? 'all' : 'user';
    const listEl = document.getElementById('packageList');
    if (forceReload || !state.packagesCache[queryFilter]) {
      listEl.innerHTML = '<div class="empty-state">正在读取已安装应用列表...</div>';
      try {
        const resp = await execRoot(['packages', queryFilter]);
        let pkgs = Array.isArray(resp.packages) ? resp.packages : [];
        // Fallback to native SukiSU/KernelSU listPackages if pm returned empty
        if (pkgs.length === 0 && !state.demoMode) {
          const nativeList = getNativeListPackagesProvider();
          if (nativeList) {
            try {
              const raw = await nativeList(queryFilter);
              const names = parsePackagesInfoResponse(raw).filter((x) => typeof x === 'string');
              const exactSet = new Set(state.scopeEntries.filter((e) => e.indexOf(':') === -1));
              const subSet = new Set(state.scopeEntries.filter((e) => e.indexOf(':') !== -1).map((e) => e.split(':')[0]));
              pkgs = names.sort().map((pkg) => ({
                package: pkg,
                in_scope: exactSet.has(pkg),
                has_subprocesses: subSet.has(pkg),
                running: false,
                pid: 0,
              }));
            } catch (_) {
            }
          }
        }
        state.packagesCache[queryFilter] = pkgs;
        state.pkgDisplayLimit = PKG_PAGE_SIZE;
        // Render immediately, then enrich with native app labels asynchronously
        renderPackagesList();
        const pkgNames = pkgs.map((p) => p.package);
        const enriched = await resolvePackagesMetadata(pkgNames);
        if (enriched && state.activeTab === 'scope' && state.scopeMode === 'apps') {
          renderPackagesList();
        }
        return;
      } catch (e) {
        listEl.innerHTML = '<div class="empty-state">读取应用列表失败: ' + escapeHtml(e.message) + '</div>';
        return;
      }
    }
    renderPackagesList();
  }

  function renderPackagesList() {
    const queryFilter = state.pkgFilter === 'all' ? 'all' : 'user';
    const allItems = state.packagesCache[queryFilter] || [];
    const kw = state.pkgSearch.trim().toLowerCase();

    const byPkg = new Map();
    for (const item of allItems) {
      byPkg.set(item.package, item);
    }
    if (state.pkgFilter === 'enabled') {
      for (const pkg of state.pendingAppSelection) {
        if (!byPkg.has(pkg)) {
          byPkg.set(pkg, { package: pkg, in_scope: true, has_subprocesses: false, running: false, pid: 0 });
        }
      }
      for (const entry of state.scopeEntries) {
        if (entry.indexOf(':') !== -1) {
          const pkg = entry.split(':')[0];
          if (!byPkg.has(pkg)) {
            byPkg.set(pkg, { package: pkg, in_scope: false, has_subprocesses: true, running: false, pid: 0 });
          } else {
            byPkg.get(pkg).has_subprocesses = true;
          }
        }
      }
    }

    const filtered = Array.from(byPkg.values())
      .filter((item) => {
        if (state.pkgFilter === 'enabled' && !state.pendingAppSelection.has(item.package) && !item.has_subprocesses) {
          return false;
        }
        if (kw) {
          const label = getAppDisplayName(item.package).toLowerCase();
          const pkgLower = item.package.toLowerCase();
          if (pkgLower.indexOf(kw) === -1 && label.indexOf(kw) === -1) {
            return false;
          }
        }
        return true;
      })
      .sort((a, b) => {
        const aSel = state.pendingAppSelection.has(a.package) ? 1 : 0;
        const bSel = state.pendingAppSelection.has(b.package) ? 1 : 0;
        if (aSel !== bSel) return bSel - aSel;
        const aName = getAppDisplayName(a.package);
        const bName = getAppDisplayName(b.package);
        return aName.localeCompare(bName, 'zh-CN');
      });

    const subCount = state.scopeEntries.filter((e) => e.indexOf(':') !== -1).length;
    document.getElementById('scopeAppsSummary').textContent =
      '已选 ' + state.pendingAppSelection.size + ' 个主进程' + (subCount > 0 ? ' + ' + subCount + ' 个子进程' : '') + ' · 共 ' + filtered.length + ' 项';

    const listEl = document.getElementById('packageList');
    const loadMoreWrap = document.getElementById('pkgLoadMoreWrap');
    const loadMoreBtn = document.getElementById('btnPkgLoadMore');

    if (filtered.length === 0) {
      listEl.innerHTML = '<div class="empty-state">没有匹配的应用</div>';
      loadMoreWrap.classList.add('hidden');
      return;
    }

    const visible = filtered.slice(0, state.pkgDisplayLimit);
    listEl.innerHTML = visible.map((item) => {
      const checked = state.pendingAppSelection.has(item.package);
      const meta = getAppMeta(item.package);
      const label = (meta && meta.appLabel) ? meta.appLabel : '';
      const chips = [];
      if (item.running) chips.push('<span class="chip chip-ok">运行中 PID ' + escapeHtml(item.pid) + '</span>');
      if (item.has_subprocesses) chips.push('<span class="chip chip-primary">含 :suffix</span>');
      if (meta && meta.versionName) chips.push('<span class="chip chip-muted mono">v' + escapeHtml(meta.versionName) + '</span>');

      const titleHtml = label
        ? '<div class="row-title">' + escapeHtml(label) + '</div><div class="row-sub mono">' + escapeHtml(item.package) + '</div>'
        : '<div class="row-title mono">' + escapeHtml(item.package) + '</div>';

      return (
        '<div class="row-card">' +
          renderAppIconHtml(item.package, label, false) +
          '<div class="row-main">' +
            titleHtml +
            (chips.length ? '<div class="row-meta">' + chips.join('') + '</div>' : '') +
          '</div>' +
          '<label class="switch" aria-label="启用 ' + escapeHtml(label || item.package) + '">' +
            '<input type="checkbox" data-toggle-pkg="' + escapeHtml(item.package) + '"' + (checked ? ' checked' : '') + '>' +
            '<span class="switch-track"></span>' +
          '</label>' +
        '</div>'
      );
    }).join('');

    const remaining = filtered.length - visible.length;
    if (remaining > 0) {
      loadMoreWrap.classList.remove('hidden');
      loadMoreBtn.textContent = '加载更多（剩余 ' + remaining + ' 项）';
    } else {
      loadMoreWrap.classList.add('hidden');
    }
  }

  function updateRawScopeValidation() {
    const editor = document.getElementById('rawScopeEditor');
    const bar = document.getElementById('rawScopeValidation');
    const stats = document.getElementById('rawScopeStats');
    const saveBtn = document.getElementById('btnSaveRawScope');
    const res = validateScopeText(editor.value);

    stats.textContent = res.bytes + ' B / ' + res.entries.length + ' 条';
    if (res.valid) {
      bar.textContent = '语法校验通过（' + res.entries.length + ' 条有效进程，' + res.bytes + ' / 65536 B）';
      bar.className = 'validation-bar ok';
      saveBtn.disabled = false;
    } else {
      bar.textContent = '校验失败：' + res.error;
      bar.className = 'validation-bar err';
      saveBtn.disabled = true;
    }
    return res;
  }

  async function saveScopeText(newText, alertElId) {
    const alertEl = alertElId ? document.getElementById(alertElId) : null;
    const check = validateScopeText(newText);
    if (!check.valid) {
      if (alertEl) {
        alertEl.textContent = '校验未通过，未写入：' + check.error;
        alertEl.className = 'inline-alert err';
      }
      showToast('校验失败: ' + check.error);
      return;
    }

    try {
      const b64 = utf8ToBase64(newText);
      const resp = await execRoot(['scope-set', b64]);
      state.rawScopeText = newText;
      state.scopeEntries = Array.isArray(resp.entries) ? resp.entries : check.entries;
      state.pendingAppSelection = new Set(state.scopeEntries.filter((e) => e.indexOf(':') === -1));
      document.getElementById('rawScopeEditor').value = newText;
      updateRawScopeValidation();
      state.packagesCache.user = null;
      state.packagesCache.all = null;
      if (alertEl) {
        alertEl.textContent = '已原子写入 scope.conf（' + resp.count + ' 条进程，' + resp.bytes + ' B），下次冷启动生效。';
        alertEl.className = 'inline-alert ok';
      }
      showToast('配置已保存（' + resp.count + ' 条），免重启生效');
      if (state.scopeMode === 'apps') {
        await loadPackagesList(true);
      }
    } catch (e) {
      if (alertEl) {
        alertEl.textContent = '保存失败: ' + e.message;
        alertEl.className = 'inline-alert err';
      }
      showToast('保存失败: ' + e.message);
    }
  }

  // ---------------- Tab 3: Captures ----------------

  async function loadCaptures() {
    const listEl = document.getElementById('capturesAppList');
    listEl.innerHTML = '<div class="empty-state">正在扫描捕获分片...</div>';
    try {
      const resp = await execRoot(['captures']);
      const apps = Array.isArray(resp.apps) ? resp.apps : [];
      state.capturesApps = apps;

      if (apps.length === 0) {
        listEl.innerHTML = '<div class="empty-state">白名单中暂无应用。请先在「作用域」页添加目标应用。</div>';
        document.getElementById('captureRecordsCard').classList.add('hidden');
        return;
      }

      await resolvePackagesMetadata(apps.map((a) => a.package));

      listEl.innerHTML = apps.map((app) => {
        const displayName = getAppDisplayName(app.package);
        const hasLabel = displayName && displayName !== app.package;
        const hasShards = app.shards > 0;
        const uniqueCount = Number(app.captured_unique_endpoints) || 0;
        const capMode = app.capture_mode || 'full';
        const isAuthOnly = capMode === 'auth_only';
        const modeChip = isAuthOnly
          ? '<span class="chip chip-primary">仅保鲜认证·省电</span>'
          : (capMode === 'errors_only'
            ? '<span class="chip chip-warn">仅错误</span>'
            : '<span class="chip chip-muted">全量抓包</span>');
        const nextMode = isAuthOnly ? 'full' : 'auth_only';
        const toggleLabel = isAuthOnly ? '恢复全量抓包' : '切换省电模式';
        const badge = hasShards
          ? '<span class="chip chip-ok">' + app.shards + ' 个分片 · ' + formatBytes(app.total_bytes) + '</span>'
          : '<span class="chip chip-muted">暂无分片</span>';
        const dedupChip = uniqueCount > 0
          ? '<span class="chip chip-muted">已去重保留 ' + uniqueCount + ' 个完整接口</span>'
          : '';
        return (
          '<div class="capture-app-card">' +
            '<div class="capture-app-top" data-inspect-pkg="' + escapeHtml(app.package) + '">' +
              renderAppIconHtml(app.package, displayName, true) +
              '<div class="row-main">' +
                '<div class="row-title' + (hasLabel ? '' : ' mono') + '">' + escapeHtml(displayName) + '</div>' +
                (hasLabel ? '<div class="row-sub mono">' + escapeHtml(app.package) + '</div>' : '') +
                '<div class="row-meta">' +
                  modeChip +
                  badge +
                  dedupChip +
                  (app.latest_mtime ? '<span>更新: ' + escapeHtml(formatEpoch(app.latest_mtime)) + '</span>' : '') +
                '</div>' +
                '<div class="card-sub mono" style="margin-top:4px">' + escapeHtml(app.path) + '</div>' +
              '</div>' +
            '</div>' +
            '<div class="capture-app-actions">' +
              '<button type="button" class="btn ' + (isAuthOnly ? 'btn-outline' : 'btn-tonal') + ' btn-sm" data-toggle-mode-pkg="' + escapeHtml(app.package) + '" data-next-mode="' + escapeHtml(nextMode) + '">' + toggleLabel + '</button>' +
              '<button type="button" class="btn btn-tonal btn-sm" data-inspect-pkg="' + escapeHtml(app.package) + '"' + (hasShards ? '' : ' disabled') + '>查看最近记录</button>' +
              '<button type="button" class="btn btn-outline btn-sm" data-export-pkg="' + escapeHtml(app.package) + '"' + (hasShards ? '' : ' disabled') + '>导出到 Download</button>' +
              '<button type="button" class="btn btn-danger-tonal btn-sm" data-clear-pkg="' + escapeHtml(app.package) + '"' + (hasShards || uniqueCount > 0 ? '' : ' disabled') + '>清空分片</button>' +
            '</div>' +
          '</div>'
        );
      }).join('');
    } catch (e) {
      listEl.innerHTML = '<div class="empty-state">扫描失败: ' + escapeHtml(e.message) + '</div>';
    }
  }

  async function loadCaptureTail(pkg, limit) {
    const card = document.getElementById('captureRecordsCard');
    const listEl = document.getElementById('captureRecordsList');
    state.selectedCapturePkg = pkg;
    card.classList.remove('hidden');
    document.getElementById('captureRecordsPkg').textContent = getAppDisplayName(pkg) + ' (' + pkg + ')';
    document.getElementById('captureRecordsShard').textContent = '正在读取最新分片...';
    listEl.innerHTML = '<div class="empty-state">加载中...</div>';

    try {
      const resp = await execRoot(['capture-tail', pkg, String(limit || 20)]);
      document.getElementById('captureRecordsShard').textContent = resp.shard_path || '暂无分片';
      const lines = Array.isArray(resp.lines) ? resp.lines : [];
      if (lines.length === 0) {
        state.selectedCaptureRecords = [];
        listEl.innerHTML = '<div class="empty-state">最新分片中暂无记录</div>';
        return;
      }

      const parsedRecords = lines.slice().reverse().map((rawLine) => {
        try {
          return { ok: true, raw: rawLine, data: JSON.parse(rawLine) };
        } catch (_) {
          return { ok: false, raw: rawLine, data: null };
        }
      });
      state.selectedCaptureRecords = parsedRecords;

      listEl.innerHTML = parsedRecords.map((entry, idx) => {
        if (!entry.ok) {
          return (
            '<div class="record-item" data-record-idx="' + idx + '">' +
              '<div class="record-top"><span class="chip chip-warn">未完整尾行</span></div>' +
              '<div class="record-path mono">' + escapeHtml(entry.raw.slice(0, 140)) + '</div>' +
            '</div>'
          );
        }
        const r = entry.data;
        const sc = Number(r.status_code) || 0;
        const scClass = sc >= 200 && sc < 300 ? 'chip-ok' : (sc >= 400 || sc === 0 ? 'chip-err' : 'chip-warn');
        const dup = Number(r.duplicate_suppressed_count) || 0;
        const dur = r.duration_ms != null ? r.duration_ms + 'ms' : '--';
        const activity = r.page_activity ? r.page_activity.split('.').pop() : '';
        return (
          '<div class="record-item" data-record-idx="' + idx + '">' +
            '<div class="record-top">' +
              '<span class="chip chip-primary mono">' + escapeHtml(r.method || '?') + '</span>' +
              '<span class="chip ' + scClass + ' mono">' + escapeHtml(sc) + '</span>' +
              '<span class="chip chip-muted mono">' + escapeHtml(r.stack || 'unknown') + '</span>' +
              (r.sample_reason ? '<span class="chip chip-muted mono">' + escapeHtml(r.sample_reason) + '</span>' : '') +
            '</div>' +
            '<div class="record-path mono">' + escapeHtml((r.host ? r.host : '') + (r.normalized_path || r.path || r.url || '')) + '</div>' +
            '<div class="record-meta">' +
              '<span>耗时 ' + escapeHtml(dur) + '</span>' +
              '<span>抑制重复 ' + escapeHtml(dup) + '</span>' +
              (activity ? '<span class="mono" title="' + escapeHtml(r.page_activity) + '">' + escapeHtml(activity) + '</span>' : '') +
            '</div>' +
          '</div>'
        );
      }).join('');
    } catch (e) {
      listEl.innerHTML = '<div class="empty-state">读取失败: ' + escapeHtml(e.message) + '</div>';
    }
  }

  function formatBodyText(body, pretty) {
    const raw = String(body == null ? '' : body);
    if (!raw) return '(empty)';
    if (!pretty) return raw;
    try {
      return JSON.stringify(JSON.parse(raw), null, 2);
    } catch (_) {
      return raw;
    }
  }

  function openRecordModal(entry) {
    state.modalRecord = entry;
    state.modalPretty = true;
    renderRecordModal();
    document.getElementById('recordModal').classList.remove('hidden');
  }

  function renderRecordModal() {
    const entry = state.modalRecord;
    if (!entry) return;
    const titleEl = document.getElementById('recordModalTitle');
    const subEl = document.getElementById('recordModalSub');
    const bodyEl = document.getElementById('recordModalBody');
    const toggleBtn = document.getElementById('btnTogglePrettyBody');
    toggleBtn.textContent = state.modalPretty ? '查看原始文本' : '格式化 JSON';

    if (!entry.ok) {
      titleEl.textContent = '原始未解析行';
      subEl.textContent = '可能是宿主正在写入的末尾半行';
      bodyEl.innerHTML = '<div><div class="detail-section-title">原始内容</div><pre class="detail-pre">' + escapeHtml(entry.raw) + '</pre></div>';
      return;
    }

    const r = entry.data;
    titleEl.textContent = (r.method || '?') + ' [' + (r.status_code != null ? r.status_code : '-') + '] ' + (r.normalized_path || r.path || '');
    subEl.textContent = (r.endpoint_key || r.url || '') + ' · ' + formatEpoch(r.timestamp_ms);

    const sections = [];
    const metaLines = [
      'URL: ' + (r.url || ''),
      'Process: ' + (r.process_name || r.package_name || ''),
      'Stack: ' + (r.stack || '') + ' | Duration: ' + (r.duration_ms != null ? r.duration_ms + 'ms' : '--'),
      'Sample Reason: ' + (r.sample_reason || '') + ' | Suppressed Duplicates: ' + (r.duplicate_suppressed_count || 0),
      'Page Activity: ' + (r.page_activity || '(none)') + (r.page_offset_ms != null ? ' (+' + r.page_offset_ms + 'ms)' : ''),
      'Schema Fingerprint: ' + (r.schema_fingerprint || '(none)'),
    ];
    if (r.error) metaLines.push('Error: ' + r.error);
    sections.push({ title: '摘要元数据', content: metaLines.join('\n') });

    if (r.query_params && Object.keys(r.query_params).length > 0) {
      sections.push({ title: 'Query 参数', content: JSON.stringify(r.query_params, null, 2) });
    }
    sections.push({
      title: '请求头 (request_headers)',
      content: r.request_headers && Object.keys(r.request_headers).length > 0 ? JSON.stringify(r.request_headers, null, 2) : '(empty)',
    });
    sections.push({
      title: '请求正文 (request_body)' + (r.request_body_truncated ? ' [已截断]' : ''),
      content: formatBodyText(r.request_body, state.modalPretty),
    });
    sections.push({
      title: '响应头 (response_headers)',
      content: r.response_headers && Object.keys(r.response_headers).length > 0 ? JSON.stringify(r.response_headers, null, 2) : '(empty)',
    });
    sections.push({
      title: '响应正文 (response_body)' + (r.response_body_truncated ? ' [已截断]' : ''),
      content: formatBodyText(r.response_body, state.modalPretty),
    });

    bodyEl.innerHTML = sections.map((sec) => (
      '<div>' +
        '<div class="detail-section-title">' + escapeHtml(sec.title) + '</div>' +
        '<pre class="detail-pre">' + escapeHtml(sec.content) + '</pre>' +
      '</div>'
    )).join('');
  }

  async function toggleAppCaptureMode(pkg, nextMode) {
    try {
      const resp = await execRoot(['capture-mode', pkg, nextMode]);
      const label = resp.mode === 'auth_only' ? '仅保鲜认证·省电' : (resp.mode === 'errors_only' ? '仅错误' : '全量抓包');
      showToast(getAppDisplayName(pkg) + ' 已切换为「' + label + '」');
      await loadCaptures();
    } catch (e) {
      showToast('切换模式失败: ' + e.message);
    }
  }

  async function exportCaptures(pkg) {
    try {
      const resp = await execRoot(['capture-export', pkg]);
      if (resp.exported_files > 0) {
        showToast('已导出 ' + resp.exported_files + ' 个分片到 ' + resp.export_dir);
      } else {
        showToast('未发现可导出的分片');
      }
    } catch (e) {
      showToast('导出失败: ' + e.message);
    }
  }

  function promptClearCaptures(pkg) {
    openConfirmDialog(
      '清空捕获分片',
      '确认删除 ' + getAppDisplayName(pkg) + ' (' + pkg + ') 在外部与内部私有目录下的全部 capture-*.jsonl 分片文件并重置跨重启去重索引（captured_endpoints.idx）？此操作不可恢复。',
      '确认清空',
      async () => {
        try {
          const resp = await execRoot(['capture-clear', pkg]);
          showToast('已清空 ' + resp.deleted_files + ' 个分片');
          if (state.selectedCapturePkg === pkg) {
            document.getElementById('captureRecordsCard').classList.add('hidden');
            state.selectedCapturePkg = '';
          }
          loadCaptures();
        } catch (e) {
          showToast('清空失败: ' + e.message);
        }
      }
    );
  }

  // ---------------- Tab 4: Tools (Per-App Protocol Tool Registry) ----------------

  async function loadTools() {
    const listEl = document.getElementById('toolsGroupList');
    listEl.innerHTML = '<div class="empty-state">正在扫描协议工具契约...</div>';
    try {
      const resp = await execRoot(['tools']);
      state.toolsStorageDirs = Array.isArray(resp.storage_dirs) ? resp.storage_dirs : state.toolsStorageDirs;
      const baseCmd = resp.agent_command || 'PROTOHUB_RAW_JSON=1 sh /data/adb/modules/protohub_zygisk/webui.sh tools';
      state.toolsAgentCommand = baseCmd + '\n# CLI: python3 tools/protohub_cli.py tools list --json\n# MCP: python3 tools/protohub_mcp.py';
      state.toolsFiles = Array.isArray(resp.files) ? resp.files : [];
      state.toolsAppGroups = parseToolFilesIntoAppGroups(state.toolsFiles);

      document.getElementById('toolsStorageDirs').textContent = state.toolsStorageDirs.join('\n');

      const pkgs = state.toolsAppGroups.map((g) => g.packageName);
      await resolvePackagesMetadata(pkgs);

      renderToolsView();
    } catch (e) {
      listEl.innerHTML = '<div class="empty-state">扫描工具契约失败: ' + escapeHtml(e.message) + '</div>';
    }
  }

  async function syncSettledFromUi() {
    const btn = document.getElementById('btnSyncSettled');
    if (btn) btn.disabled = true;
    try {
      const resp = await execRoot(['sync-settled']);
      const list = Array.isArray(resp.synced) ? resp.synced : [];
      const totalRules = list.reduce((acc, item) => acc + (Number(item.rules) || 0), 0);
      showToast('已同步 ' + list.length + ' 个应用、' + totalRules + ' 条已沉淀端点去重规则');
    } catch (e) {
      showToast('同步去重失败: ' + e.message);
    } finally {
      if (btn) btn.disabled = false;
    }
  }

  function renderToolsView() {
    const groups = state.toolsAppGroups;
    const totalTools = groups.reduce((acc, g) => acc + g.tools.length, 0);
    document.getElementById('tAppCount').textContent = String(groups.length);
    document.getElementById('tToolCount').textContent = String(totalTools);
    document.getElementById('tFileCount').textContent = String(state.toolsFiles.length);

    // Ensure selected filter still exists
    if (state.toolsFilterApp !== 'ALL' && !groups.some((g) => g.packageName === state.toolsFilterApp)) {
      state.toolsFilterApp = 'ALL';
    }

    const chipsEl = document.getElementById('toolsAppFilterChips');
    chipsEl.innerHTML =
      '<button type="button" class="filter-chip' + (state.toolsFilterApp === 'ALL' ? ' active' : '') + '" data-tool-app="ALL">全部应用 (' + groups.length + ')</button>' +
      groups.map((g) => {
        const name = getAppDisplayName(g.packageName, g.appNameHint);
        const active = state.toolsFilterApp === g.packageName ? ' active' : '';
        return '<button type="button" class="filter-chip' + active + '" data-tool-app="' + escapeHtml(g.packageName) + '">' + escapeHtml(name) + ' (' + g.tools.length + ')</button>';
      }).join('');

    const listEl = document.getElementById('toolsGroupList');
    if (groups.length === 0) {
      listEl.innerHTML =
        '<div class="empty-guide">' +
          '<strong>尚未发现已沉淀的协议工具契约</strong>' +
          '<div>1. 在「捕获」页将目标应用的 <code>capture-*.jsonl</code> 导出至 Download；</div>' +
          '<div>2. 运行离线蒸馏脚本：<code>python3 tools/distill_ndjson.py ./captures -o ./&lt;pkg&gt;.json</code>；</div>' +
          '<div>3. 将生成的契约 JSON 放入 <code>' + escapeHtml(state.toolsStorageDirs[1] || '/data/adb/protohub/tools') + '</code> 或 <code>' + escapeHtml(state.toolsStorageDirs[0] || '/data/adb/modules/protohub_zygisk/tools') + '</code>，刷新即可按应用展示并供外部 Agent 读取。</div>' +
        '</div>';
      return;
    }

    const kw = state.toolsSearch.trim().toLowerCase();
    const renderedCards = [];

    for (let gi = 0; gi < groups.length; gi++) {
      const g = groups[gi];
      if (state.toolsFilterApp !== 'ALL' && g.packageName !== state.toolsFilterApp) continue;

      const displayName = getAppDisplayName(g.packageName, g.appNameHint);
      const hasLabel = displayName && displayName !== g.packageName;

      const matchedTools = [];
      for (let ti = 0; ti < g.tools.length; ti++) {
        const t = g.tools[ti];
        if (kw) {
          const hay = (
            t.name + ' ' + t.description + ' ' + t.endpointKey + ' ' +
            t.method + ' ' + t.stack + ' ' + g.packageName + ' ' + displayName
          ).toLowerCase();
          if (hay.indexOf(kw) === -1) continue;
        }
        matchedTools.push({ tool: t, ti });
      }
      if (matchedTools.length === 0) continue;

      const isExpanded = Boolean(kw) || state.toolsExpandedApps.has(g.packageName);

      const toolsHtml = matchedTools.map(({ tool, ti }) => {
        const paramCount = tool.inputSchema && tool.inputSchema.properties
          ? Object.keys(tool.inputSchema.properties).length
          : (Array.isArray(tool.parameters) ? tool.parameters.length : 0);
        return (
          '<div class="tool-item tool-item-compact" data-tool-gi="' + gi + '" data-tool-ti="' + ti + '">' +
            '<div class="tool-item-top">' +
              '<div class="tool-item-title-group">' +
                (tool.method ? '<span class="chip chip-primary mono">' + escapeHtml(tool.method) + '</span>' : '') +
                '<span class="tool-item-name mono">' + escapeHtml(tool.name) + '</span>' +
              '</div>' +
              '<div class="tool-item-meta">' +
                '<span class="chip chip-ok">' + paramCount + ' 参</span>' +
                '<span>详情 ›</span>' +
              '</div>' +
            '</div>' +
            (tool.description || tool.endpointKey
              ? '<div class="tool-item-desc">' + escapeHtml(tool.description || tool.endpointKey) + '</div>'
              : '') +
          '</div>'
        );
      }).join('');

      const sourcesHtml = g.sources.map((src) => (
        '<div class="tool-source-row">' +
          '<span class="mono" style="word-break:break-all">' + escapeHtml(src.path) + ' (' + formatBytes(src.bytes) + ')</span>' +
          '<button type="button" class="btn btn-danger-tonal btn-sm" data-del-tool-src="' + escapeHtml(src.source) + '" data-del-tool-name="' + escapeHtml(src.name) + '">移除文件</button>' +
        '</div>'
      )).join('');

      renderedCards.push(
        '<div class="tool-app-card ' + (isExpanded ? 'expanded' : 'collapsed') + '" data-tool-card-pkg="' + escapeHtml(g.packageName) + '">' +
          '<div class="tool-app-head" role="button" tabindex="0" aria-expanded="' + (isExpanded ? 'true' : 'false') + '" data-toggle-tool-app="' + escapeHtml(g.packageName) + '">' +
            renderAppIconHtml(g.packageName, displayName, true) +
            '<div class="row-main">' +
              '<div class="row-title' + (hasLabel ? '' : ' mono') + '">' + escapeHtml(displayName) + '</div>' +
              (hasLabel ? '<div class="row-sub mono">' + escapeHtml(g.packageName) + '</div>' : '') +
            '</div>' +
            '<div class="tool-app-head-right">' +
              '<span class="badge badge-primary">' + matchedTools.length + ' 工具</span>' +
              '<span class="tool-chevron" aria-hidden="true">▸</span>' +
            '</div>' +
          '</div>' +
          '<div class="tool-app-body">' +
            '<div class="list-stack">' + toolsHtml + '</div>' +
            sourcesHtml +
          '</div>' +
        '</div>'
      );
    }

    listEl.innerHTML = renderedCards.length > 0
      ? renderedCards.join('')
      : '<div class="empty-state">当前筛选条件下无匹配的协议工具</div>';
  }

  function openToolModal(tool) {
    state.modalTool = tool;
    const displayName = getAppDisplayName(tool.packageName);
    document.getElementById('toolModalTitle').textContent = tool.name;
    document.getElementById('toolModalSub').textContent =
      displayName + ' (' + tool.packageName + ')' + (tool.endpointKey ? ' · ' + tool.endpointKey : '');

    const sections = [];
    const summary = [
      'Tool Name: ' + tool.name,
      'App: ' + displayName + ' (' + tool.packageName + ')',
      'Method / Stack: ' + (tool.method || '--') + ' / ' + (tool.stack || '--'),
      'Endpoint Key: ' + (tool.endpointKey || '--'),
      'Source File: ' + (tool.sourcePath || '--'),
    ];
    if (tool.description) summary.push('Description: ' + tool.description);
    if (Array.isArray(tool.observedPages) && tool.observedPages.length > 0) {
      summary.push('Observed Pages: ' + tool.observedPages.join(', '));
    }
    sections.push({ title: '工具元信息', content: summary.join('\n') });

    if (Array.isArray(tool.parameters) && tool.parameters.length > 0) {
      const paramLines = tool.parameters.map((p) => {
        const flags = [];
        if (p.in) flags.push('in=' + p.in);
        if (p.role) flags.push(p.role);
        if (Array.isArray(p.types) && p.types.length) flags.push(p.types.join('|'));
        if (p.pagination_candidate) flags.push('pagination');
        if (Array.isArray(p.enum_candidates) && p.enum_candidates.length) {
          flags.push('enum=[' + p.enum_candidates.join(',') + ']');
        }
        return '- ' + p.name + ' (' + flags.join(', ') + ')';
      });
      sections.push({ title: '参数明细', content: paramLines.join('\n') });
    }

    if (tool.inputSchema) {
      sections.push({ title: '输入 Schema (input_schema)', content: JSON.stringify(tool.inputSchema, null, 2) });
    }
    if (tool.outputSchema) {
      sections.push({ title: '响应 Schema (output_schema)', content: JSON.stringify(tool.outputSchema, null, 2) });
    }
    if (tool.rawContract && Array.isArray(tool.rawContract.response_projection) && tool.rawContract.response_projection.length > 0) {
      sections.push({ title: '响应裁剪路径 (response_projection)', content: JSON.stringify(tool.rawContract.response_projection, null, 2) });
    }
    if (tool.rawContract && tool.rawContract.response_format && typeof tool.rawContract.response_format === 'object') {
      sections.push({ title: '声明式响应格式化 (response_format)', content: JSON.stringify(tool.rawContract.response_format, null, 2) });
    }
    if (Array.isArray(tool.errorVariants) && tool.errorVariants.length > 0) {
      sections.push({ title: '错误响应变体 (error_variants)', content: JSON.stringify(tool.errorVariants, null, 2) });
    }

    document.getElementById('toolModalBody').innerHTML = sections.map((sec) => (
      '<div>' +
        '<div class="detail-section-title">' + escapeHtml(sec.title) + '</div>' +
        '<pre class="detail-pre">' + escapeHtml(sec.content) + '</pre>' +
      '</div>'
    )).join('');

    document.getElementById('toolModal').classList.remove('hidden');
  }

  function promptDeleteToolFile(source, name) {
    openConfirmDialog(
      '移除协议工具文件',
      '确认删除 ' + name + '？删除后外部 Agent 将不再读取该契约文件。',
      '确认删除',
      async () => {
        try {
          await execRoot(['tool-delete', source, name]);
          showToast('已移除 ' + name);
          loadTools();
        } catch (e) {
          showToast('移除失败: ' + e.message);
        }
      }
    );
  }

  // ---------------- Tab 5: Logs ----------------

  async function loadLogs() {
    const diagEl = document.getElementById('diagOutput');
    const logEl = document.getElementById('logcatOutput');
    diagEl.textContent = '读取中...';
    logEl.textContent = '读取中...';
    try {
      const resp = await execRoot(['logs', String(state.logLines)]);
      state.lastDiagnostics = resp.diagnostics || '(无诊断输出)';
      state.lastLogcat = resp.logcat || '';
      diagEl.textContent = state.lastDiagnostics;
      renderFilteredLogs();
    } catch (e) {
      diagEl.textContent = '读取失败: ' + e.message;
      logEl.textContent = '读取失败: ' + e.message;
    }
  }

  function matchesLogLevel(line, level) {
    if (level === 'ALL') return true;
    const re = new RegExp('(?:^|\\s)' + level + '(?:/|\\s+)ProtoHubZygisk|\\s' + level + '\\s');
    return re.test(line);
  }

  function renderFilteredLogs() {
    const logEl = document.getElementById('logcatOutput');
    const raw = state.lastLogcat || '';
    if (!raw.trim()) {
      logEl.textContent = '(暂无 ProtoHubZygisk 日志)';
      return;
    }
    const kw = state.logKeyword.trim().toLowerCase();
    const lines = raw.split(/\r?\n/).filter((line) => {
      if (!line) return false;
      if (!matchesLogLevel(line, state.logLevel)) return false;
      if (kw && line.toLowerCase().indexOf(kw) === -1) return false;
      return true;
    });
    logEl.textContent = lines.length > 0 ? lines.join('\n') : '(当前筛选条件下无匹配日志)';
  }

  // ---------------- Dialog & Navigation Wiring ----------------

  function openConfirmDialog(title, desc, okText, onConfirm) {
    document.getElementById('confirmModalTitle').textContent = title;
    document.getElementById('confirmModalDesc').textContent = desc;
    document.getElementById('btnConfirmOk').textContent = okText || '确认';
    state.confirmCallback = onConfirm;
    document.getElementById('confirmModal').classList.remove('hidden');
  }

  function switchTab(tabName) {
    state.activeTab = tabName;
    document.querySelectorAll('.tab-panel').forEach((panel) => {
      panel.classList.toggle('active', panel.dataset.tab === tabName);
    });
    document.querySelectorAll('.nav-item').forEach((btn) => {
      btn.classList.toggle('active', btn.dataset.tabTarget === tabName);
    });
    const main = document.getElementById('mainContent');
    if (main) main.scrollTop = 0;
    refreshActiveTab(false);
  }

  function refreshActiveTab(force) {
    if (!state.hasBridge && !state.demoMode) return;
    if (state.activeTab === 'status') loadStatus();
    else if (state.activeTab === 'scope') loadScopeData(Boolean(force));
    else if (state.activeTab === 'captures') loadCaptures();
    else if (state.activeTab === 'tools') loadTools();
    else if (state.activeTab === 'logs') loadLogs();
  }

  function updateEnvBanner() {
    const banner = document.getElementById('envBanner');
    const title = document.getElementById('envBannerTitle');
    const desc = document.getElementById('envBannerDesc');
    const btn = document.getElementById('btnToggleDemo');

    if (state.hasBridge) {
      banner.classList.add('hidden');
      return;
    }
    banner.classList.remove('hidden');
    if (state.demoMode) {
      title.textContent = '演示数据预览模式（仅本地模拟）';
      desc.innerHTML = '当前未连接 Root WebUI 桥接，所有读写操作仅在浏览器内存中模拟。真实管理请在 SukiSU Ultra / KernelSU / APatch WebUI 中打开。';
      btn.textContent = '退出演示预览';
    } else {
      title.textContent = '请在 SukiSU Ultra / KernelSU / APatch WebUI 中打开';
      desc.innerHTML = '当前浏览器未检测到 Root WebUI 桥接接口（<code>window.ksu.exec</code>）。你可以打开演示预览体验界面交互。';
      btn.textContent = '加载演示数据预览';
    }
  }

  function bindEvents() {
    // Capture-phase listeners for lazy ksu://icon/<pkg> loading (zero inline handlers)
    document.addEventListener('load', (ev) => {
      const target = ev.target;
      if (target && target.classList && target.classList.contains('app-icon-img')) {
        target.classList.add('loaded');
      }
    }, true);
    document.addEventListener('error', (ev) => {
      const target = ev.target;
      if (target && target.classList && target.classList.contains('app-icon-img')) {
        target.remove();
      }
    }, true);

    // Bottom nav tabs
    document.querySelectorAll('.nav-item').forEach((btn) => {
      btn.addEventListener('click', () => switchTab(btn.dataset.tabTarget));
    });

    // Global & Status refresh
    document.getElementById('btnGlobalRefresh').addEventListener('click', () => refreshActiveTab(true));
    document.getElementById('btnStatusRefresh').addEventListener('click', () => loadStatus());

    // Demo mode toggle
    document.getElementById('btnToggleDemo').addEventListener('click', () => {
      state.demoMode = !state.demoMode;
      state.packagesCache.user = null;
      state.packagesCache.all = null;
      state.pkgMetaMap.clear();
      updateEnvBanner();
      if (state.demoMode) {
        initDemoStore();
        refreshActiveTab(true);
        showToast('已进入演示数据预览模式');
      } else {
        document.getElementById('processList').innerHTML = '<div class="empty-state">请在 SukiSU Ultra / KernelSU WebUI 中打开</div>';
        document.getElementById('statusStateBadge').textContent = '未连接';
        document.getElementById('statusStateBadge').className = 'badge badge-warn';
      }
    });

    // Status tab delegated restart buttons
    document.getElementById('processList').addEventListener('click', (ev) => {
      const btn = ev.target.closest('[data-restart-pkg]');
      if (btn) restartPackage(btn.dataset.restartPkg);
    });

    // Scope mode segmented switcher
    document.querySelectorAll('[data-scope-mode]').forEach((btn) => {
      btn.addEventListener('click', () => {
        const mode = btn.dataset.scopeMode;
        state.scopeMode = mode;
        document.querySelectorAll('[data-scope-mode]').forEach((b) => {
          const isActive = b.dataset.scopeMode === mode;
          b.classList.toggle('active', isActive);
          b.setAttribute('aria-selected', isActive ? 'true' : 'false');
        });
        document.getElementById('scopeAppsPane').classList.toggle('hidden', mode !== 'apps');
        document.getElementById('scopeRawPane').classList.toggle('hidden', mode !== 'raw');
        if (mode === 'apps') {
          loadPackagesList(false);
        } else {
          const merged = buildMergedScopeText(state.rawScopeText, state.pendingAppSelection);
          document.getElementById('rawScopeEditor').value = merged;
          updateRawScopeValidation();
        }
      });
    });

    // Package search, filter chips & incremental load-more
    document.getElementById('pkgSearchInput').addEventListener('input', (ev) => {
      state.pkgSearch = ev.target.value;
      state.pkgDisplayLimit = PKG_PAGE_SIZE;
      renderPackagesList();
    });

    document.getElementById('pkgFilterChips').addEventListener('click', (ev) => {
      const chip = ev.target.closest('[data-pkg-filter]');
      if (!chip) return;
      state.pkgFilter = chip.dataset.pkgFilter;
      state.pkgDisplayLimit = PKG_PAGE_SIZE;
      document.querySelectorAll('#pkgFilterChips .filter-chip').forEach((c) => {
        c.classList.toggle('active', c === chip);
      });
      loadPackagesList(false);
    });

    document.getElementById('btnPkgLoadMore').addEventListener('click', () => {
      state.pkgDisplayLimit += PKG_PAGE_SIZE;
      renderPackagesList();
    });

    document.getElementById('packageList').addEventListener('change', (ev) => {
      const input = ev.target.closest('[data-toggle-pkg]');
      if (!input) return;
      const pkg = input.dataset.togglePkg;
      if (input.checked) state.pendingAppSelection.add(pkg);
      else state.pendingAppSelection.delete(pkg);
      renderPackagesList();
    });

    document.getElementById('btnReloadPackages').addEventListener('click', () => loadScopeData(true));
    document.getElementById('btnSaveAppsScope').addEventListener('click', () => {
      const merged = buildMergedScopeText(state.rawScopeText, state.pendingAppSelection);
      saveScopeText(merged, 'scopeAppsAlert');
    });

    // Raw scope editor
    document.getElementById('rawScopeEditor').addEventListener('input', updateRawScopeValidation);
    document.getElementById('btnReloadRawScope').addEventListener('click', () => loadScopeData(false));
    document.getElementById('btnSaveRawScope').addEventListener('click', () => {
      saveScopeText(document.getElementById('rawScopeEditor').value, null);
    });

    // Captures tab
    document.getElementById('btnRefreshCaptures').addEventListener('click', () => loadCaptures());
    document.getElementById('capturesAppList').addEventListener('click', (ev) => {
      const toggleModeBtn = ev.target.closest('[data-toggle-mode-pkg]');
      if (toggleModeBtn) {
        toggleAppCaptureMode(toggleModeBtn.dataset.toggleModePkg, toggleModeBtn.dataset.nextMode);
        return;
      }
      const exportBtn = ev.target.closest('[data-export-pkg]');
      if (exportBtn) {
        exportCaptures(exportBtn.dataset.exportPkg);
        return;
      }
      const clearBtn = ev.target.closest('[data-clear-pkg]');
      if (clearBtn) {
        promptClearCaptures(clearBtn.dataset.clearPkg);
        return;
      }
      const inspectEl = ev.target.closest('[data-inspect-pkg]');
      if (inspectEl) {
        const limit = Number(document.getElementById('captureTailLimit').value) || 20;
        loadCaptureTail(inspectEl.dataset.inspectPkg, limit);
      }
    });

    document.getElementById('captureTailLimit').addEventListener('change', (ev) => {
      if (state.selectedCapturePkg) {
        loadCaptureTail(state.selectedCapturePkg, Number(ev.target.value) || 20);
      }
    });
    document.getElementById('btnCloseRecords').addEventListener('click', () => {
      document.getElementById('captureRecordsCard').classList.add('hidden');
    });
    document.getElementById('captureRecordsList').addEventListener('click', (ev) => {
      const card = ev.target.closest('[data-record-idx]');
      if (!card) return;
      const idx = Number(card.dataset.recordIdx);
      const entry = state.selectedCaptureRecords[idx];
      if (entry) openRecordModal(entry);
    });

    // Tools tab
    document.getElementById('btnRefreshTools').addEventListener('click', () => loadTools());
    document.getElementById('btnSyncSettled').addEventListener('click', () => syncSettledFromUi());
    document.getElementById('btnCopyAgentCmd').addEventListener('click', () => {
      copyText(state.toolsAgentCommand, '已复制外部 Agent / MCP 命令');
    });
    document.getElementById('btnExpandAllTools').addEventListener('click', () => {
      for (const g of state.toolsAppGroups) {
        state.toolsExpandedApps.add(g.packageName);
      }
      renderToolsView();
    });
    document.getElementById('btnCollapseAllTools').addEventListener('click', () => {
      state.toolsExpandedApps.clear();
      renderToolsView();
    });
    document.getElementById('toolsSearchInput').addEventListener('input', (ev) => {
      state.toolsSearch = ev.target.value;
      renderToolsView();
    });
    document.getElementById('toolsAppFilterChips').addEventListener('click', (ev) => {
      const chip = ev.target.closest('[data-tool-app]');
      if (!chip) return;
      state.toolsFilterApp = chip.dataset.toolApp;
      if (state.toolsFilterApp !== 'ALL') {
        state.toolsExpandedApps.add(state.toolsFilterApp);
      }
      renderToolsView();
    });
    document.getElementById('toolsGroupList').addEventListener('click', (ev) => {
      const delBtn = ev.target.closest('[data-del-tool-src]');
      if (delBtn) {
        promptDeleteToolFile(delBtn.dataset.delToolSrc, delBtn.dataset.delToolName);
        return;
      }
      const toggleHead = ev.target.closest('[data-toggle-tool-app]');
      if (toggleHead) {
        const pkg = toggleHead.dataset.toggleToolApp;
        if (state.toolsExpandedApps.has(pkg)) {
          state.toolsExpandedApps.delete(pkg);
        } else {
          state.toolsExpandedApps.add(pkg);
        }
        renderToolsView();
        return;
      }
      const item = ev.target.closest('[data-tool-gi]');
      if (item) {
        const gi = Number(item.dataset.toolGi);
        const ti = Number(item.dataset.toolTi);
        const grp = state.toolsAppGroups[gi];
        if (grp && grp.tools[ti]) {
          openToolModal(grp.tools[ti]);
        }
      }
    });

    // Record detail modal
    document.getElementById('btnCloseRecordModal').addEventListener('click', () => {
      document.getElementById('recordModal').classList.add('hidden');
    });
    document.getElementById('recordModal').addEventListener('click', (ev) => {
      if (ev.target.id === 'recordModal') {
        document.getElementById('recordModal').classList.add('hidden');
      }
    });
    document.getElementById('btnTogglePrettyBody').addEventListener('click', () => {
      state.modalPretty = !state.modalPretty;
      renderRecordModal();
    });
    document.getElementById('btnCopyRecordJson').addEventListener('click', () => {
      if (!state.modalRecord) return;
      const text = state.modalRecord.ok
        ? JSON.stringify(state.modalRecord.data, null, 2)
        : state.modalRecord.raw;
      copyText(text, '已复制完整记录 JSON');
    });

    // Tool detail modal
    document.getElementById('btnCloseToolModal').addEventListener('click', () => {
      document.getElementById('toolModal').classList.add('hidden');
    });
    document.getElementById('toolModal').addEventListener('click', (ev) => {
      if (ev.target.id === 'toolModal') {
        document.getElementById('toolModal').classList.add('hidden');
      }
    });
    document.getElementById('btnCopyToolContract').addEventListener('click', () => {
      if (!state.modalTool) return;
      const payload = {
        package_name: state.modalTool.packageName,
        source_path: state.modalTool.sourcePath,
        tool: state.modalTool.rawContract,
        output_schema: state.modalTool.outputSchema,
      };
      copyText(JSON.stringify(payload, null, 2), '已复制协议工具契约 JSON');
    });

    // Confirm modal
    const closeConfirm = () => {
      document.getElementById('confirmModal').classList.add('hidden');
      state.confirmCallback = null;
    };
    document.getElementById('btnConfirmCancel').addEventListener('click', closeConfirm);
    document.getElementById('confirmModal').addEventListener('click', (ev) => {
      if (ev.target.id === 'confirmModal') closeConfirm();
    });
    document.getElementById('btnConfirmOk').addEventListener('click', async () => {
      const fn = state.confirmCallback;
      closeConfirm();
      if (fn) await fn();
    });

    // Logs tab
    document.getElementById('logLinesSelect').addEventListener('change', (ev) => {
      state.logLines = Number(ev.target.value) || 120;
      loadLogs();
    });
    document.getElementById('logLevelChips').addEventListener('click', (ev) => {
      const chip = ev.target.closest('[data-log-level]');
      if (!chip) return;
      state.logLevel = chip.dataset.logLevel;
      document.querySelectorAll('#logLevelChips .filter-chip').forEach((c) => {
        c.classList.toggle('active', c === chip);
      });
      renderFilteredLogs();
    });
    document.getElementById('logKeywordInput').addEventListener('input', (ev) => {
      state.logKeyword = ev.target.value;
      renderFilteredLogs();
    });
    document.getElementById('btnCopyLogs').addEventListener('click', () => {
      copyText(document.getElementById('logcatOutput').textContent, '已复制 Logcat 日志');
    });
    document.getElementById('btnCopyDiag').addEventListener('click', () => {
      copyText(state.lastDiagnostics, '已复制只读诊断摘要');
    });
  }

  function init() {
    bindEvents();
    state.hasBridge = Boolean(detectBridge());
    updateEnvBanner();
    if (state.hasBridge) {
      loadStatus();
    } else {
      document.getElementById('statusStateBadge').textContent = '未连接';
      document.getElementById('statusStateBadge').className = 'badge badge-warn';
      document.getElementById('processList').innerHTML =
        '<div class="empty-state">请在 SukiSU Ultra / KernelSU / APatch WebUI 中打开，或点击上方「加载演示数据预览」。</div>';
    }
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', init);
  } else {
    init();
  }
})();
