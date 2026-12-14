<script setup>
import { computed, ref } from 'vue'
import Segments from './Segments.vue'
import { useSession, onPage, resource } from './session.js'
import { parsed, pretty, size, time } from './model.js'
import Icon from './Icon.vue'
import AppIcon from './AppIcon.vue'
import HttpBadges from './HttpBadges.vue'
import Skeleton from './Skeleton.vue'
import Details from './Details.vue'

const { run, resolve, label, pending, action, confirm, notify } = useSession()
const modes = ['full', 'auth_only', 'errors_only']
const selected = ref('')
const limit = ref(20)
const captures = resource(async () => {
  const apps = (await run('captures')).apps || []
  resolve(apps.map(app => app.package))
  if (!apps.some(app => app.package === selected.value)) selected.value = ''
  return apps
})
const tail = resource(async () => {
  const pkg = selected.value
  const result = await run('capture-tail', pkg, String(limit.value))
  return {
    pkg,
    path: result.shard_path,
    records: (result.lines || []).slice().reverse().map(raw => ({ raw, data: parsed(raw) })),
  }
})
onPage('captures', () => Promise.all([captures.load(), selected.value && tail.load()]))
function inspect(pkg) {
  selected.value = selected.value === pkg ? '' : pkg
  if (selected.value) tail.load()
}
function setMode(pkg, index) {
  action(pkg, async () => {
    const { mode } = await run('capture-mode', pkg, modes[index])
    captures.data = captures.data.map(app => app.package === pkg ? { ...app, capture_mode: mode } : app)
  })
}
function exportData(pkg) {
  action(pkg, async () => {
    const result = await run('capture-export', pkg)
    notify(result.exported_files ? '已导出 ' + result.exported_files + ' 个分片至 ' + result.export_dir : '暂无数据')
  })
}
function clear(pkg) {
  confirm('清空捕获', '删除该应用的全部内外部分片并重置去重索引？此操作无法撤销。', '确认清空', () =>
    action(pkg, async () => {
      const result = await run('capture-clear', pkg)
      if (selected.value === pkg) selected.value = ''
      notify('已清空 ' + result.deleted_files + ' 个分片')
      await captures.load()
    }), { pkg })
}

const opened = ref(false)
const entry = ref(null)
const rawMode = ref(0)
const record = computed(() => entry.value?.data)
function inspectRecord(item) {
  rawMode.value = 0
  entry.value = item
  opened.value = true
}
const sections = computed(() => {
  const data = record.value
  if (!data || rawMode.value) return [['原始记录', entry.value?.raw]]
  const { request_headers, response_headers, request_body, response_body, query_params,
    response_body_truncated, request_body_truncated, ...metadata } = data
  const body = value => parsed(value) ?? value
  return [
    ['摘要', metadata], ['查询参数', query_params], ['请求头', request_headers],
    [request_body_truncated ? '请求正文 · 已截断' : '请求正文', body(request_body)],
    ['响应头', response_headers],
    [response_body_truncated ? '响应正文 · 已截断' : '响应正文', body(response_body)],
  ].filter(([, value]) => value !== undefined && value !== '')
})
</script>
<template>
  <p v-if="captures.error" class="error">{{ captures.error }}</p>
  <Skeleton v-if="captures.loading && !captures.data" kind="captures" />
  <div v-for="(app, i) in captures.data" :key="app.package" class="card padded reveal capture" :style="{ '--i': Math.min(i, 6) }">
    <button class="row app-head" :aria-expanded="selected === app.package" @click="inspect(app.package)">
      <AppIcon :pkg="app.package" />
      <span class="grow">
        <b>{{ label(app.package) }}</b>
        <span v-if="label(app.package) !== app.package" class="sub">{{ app.package }}</span>
      </span>
      <span v-if="pending.has(app.package)" role="progressbar" class="spinner"></span>
      <Icon name="down" :class="{ flipped: selected === app.package }" />
    </button>
    <div class="badges stats">
      <span>{{ app.shards }} 分片</span>
      <span>{{ size(app.total_bytes) }}</span>
      <span class="badge protocol">{{ app.captured_unique_endpoints || 0 }} 唯一接口</span>
    </div>
    <Segments class="modes" :class="app.capture_mode === 'errors_only' ? 'negative' : 'info'"
              :aria-label="label(app.package) + ' 捕获模式'"
              :disabled="pending.has(app.package)"
              :model-value="Math.max(0, modes.indexOf(app.capture_mode))" :tabs="['全量', '仅认证', '仅错误']"
              @update:model-value="setMode(app.package, $event)" />
    <div class="actions capture-actions">
      <button class="button" @click="inspect(app.package)"><Icon name="list" :size="16" />记录</button>
      <button class="button" :disabled="!app.shards || pending.has(app.package)" @click="exportData(app.package)"><Icon name="export" :size="16" />导出</button>
      <button class="button" :disabled="pending.has(app.package) || !(app.shards || app.captured_unique_endpoints || app.captured_partial_endpoints)"
              @click="clear(app.package)"><Icon name="trash" :size="16" />清空</button>
    </div>
    <div class="accordion" :class="{ open: selected === app.package }" :inert="selected !== app.package ? '' : null">
      <div>
        <Transition name="drawer">
          <div v-if="selected === app.package" class="records">
            <div class="row">
              <h3 class="grow">最近记录</h3>
              <select v-model="limit" aria-label="记录条数" @change="tail.load()">
                <option v-for="n in [20, 35, 50]" :key="n" :value="n">{{ n }} 条</option>
              </select>
              <button class="icon-button" aria-label="关闭记录" @click="selected = ''"><Icon name="close" /></button>
            </div>
            <div class="sub">{{ time(app.latest_mtime) }}</div>
            <Skeleton v-if="tail.loading && tail.data?.pkg !== app.package" kind="text" :count="2" />
            <p v-else-if="tail.error" class="error">{{ tail.error }}</p>
            <template v-else>
              <details class="file-path sub">
                <summary>{{ (tail.data?.path || app.path || '').split('/').pop() }}</summary>
                {{ tail.data?.path || app.path }}
              </details>
              <button v-for="(item, j) in tail.data?.records" :key="j" class="record reveal" @click="inspectRecord(item)">
                <template v-if="item.data">
                  <span class="badges">
                    <HttpBadges :method="item.data.method" :status="item.data.status_code ?? 0" />
                    <span>{{ item.data.stack }}</span><span>{{ item.data.duration_ms ?? '—' }} ms</span>
                  </span>
                  <b class="mono">{{ item.data.host }}{{ item.data.normalized_path || item.data.path || item.data.url }}</b>
                  <span class="badges">
                    <span class="badge neutral">重复 {{ item.data.duplicate_suppressed_count || 0 }}</span>
                    <span>{{ item.data.sample_reason }}</span>
                    <span>{{ item.data.page_activity?.split('.').pop() }}</span>
                  </span>
                </template>
                <template v-else>未完整尾行<span class="sub">{{ item.raw.slice(0, 140) }}</span></template>
              </button>
              <div v-if="!tail.data?.records.length" class="empty">暂无数据</div>
            </template>
          </div>
        </Transition>
      </div>
    </div>
  </div>
  <div v-if="!captures.loading && !captures.error && !captures.data?.length" class="empty">暂无数据</div>
  <Details v-model="opened" :pkg="selected" :title="record ? record.method + ' · ' + (record.status_code ?? 0) : '原始记录'"
           :subtitle="record && [record.endpoint_key || record.url, time(record.timestamp_ms)].join(' · ')"
           :sections="sections" :json="record && !rawMode ? pretty(record) : entry?.raw">
    <template v-if="record" #title><HttpBadges :method="record.method" :status="record.status_code ?? 0" /></template>
    <Segments v-if="record" v-model="rawMode" class="mt" :tabs="['格式化', '原始']" />
  </Details>
</template>
