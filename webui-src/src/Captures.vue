<script setup>
import { computed, ref } from 'vue'
import { MiuixButton, MiuixCard, MiuixIconButton, MiuixProgressIndicator, MiuixSmallTitle, MiuixTabRow } from 'miuix-vue'
import { useSession, onPage, resource } from './session.js'
import { parsed, pretty, size, time } from './model.js'
import Icon from './Icon.vue'
import AppIcon from './AppIcon.vue'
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
  confirm('清空捕获', '删除 ' + label(pkg) + ' 的全部内外部分片并重置去重索引？此操作无法撤销。', '确认清空', () =>
    action(pkg, async () => {
      const result = await run('capture-clear', pkg)
      if (selected.value === pkg) selected.value = ''
      notify('已清空 ' + result.deleted_files + ' 个分片')
      await captures.load()
    }))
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
  <MiuixSmallTitle text="捕获" />
  <p v-if="captures.error" class="error">{{ captures.error }}</p>
  <Skeleton v-if="captures.loading && !captures.data" kind="captures" />
  <MiuixCard v-for="(app, i) in captures.data" :key="app.package" class="padded reveal capture" :style="{ '--i': Math.min(i, 6) }">
    <button class="row app-head" :aria-expanded="selected === app.package" @click="inspect(app.package)">
      <AppIcon :pkg="app.package" />
      <span class="grow">
        <b>{{ label(app.package) }}</b>
        <span v-if="label(app.package) !== app.package" class="sub">{{ app.package }}</span>
      </span>
      <MiuixProgressIndicator v-if="pending.has(app.package)" type="circular" :size="18" :stroke-width="2" />
      <Icon name="down" :class="{ flipped: selected === app.package }" />
    </button>
    <div class="row stats">
      <span class="pill">{{ app.shards }} 分片</span>
      <span class="pill">{{ size(app.total_bytes) }}</span>
      <span class="pill">{{ app.captured_unique_endpoints || 0 }} 唯一接口</span>
    </div>
    <MiuixTabRow class="segments modes" contour role="tablist" :aria-label="label(app.package) + ' 捕获模式'"
                 :inert="pending.has(app.package) ? '' : null"
                 :model-value="Math.max(0, modes.indexOf(app.capture_mode))" :tabs="['全量', '仅认证', '仅错误']"
                 @update:model-value="setMode(app.package, $event)" />
    <div class="actions">
      <MiuixButton class="tonal" @click="inspect(app.package)"><Icon name="list" :size="16" />记录</MiuixButton>
      <MiuixButton :disabled="!app.shards || pending.has(app.package)" @click="exportData(app.package)"><Icon name="export" :size="16" />导出</MiuixButton>
      <MiuixButton class="danger" :disabled="pending.has(app.package) || !(app.shards || app.captured_unique_endpoints || app.captured_partial_endpoints)"
                   @click="clear(app.package)"><Icon name="trash" :size="16" />清空</MiuixButton>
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
              <MiuixIconButton aria-label="关闭记录" @click="selected = ''"><Icon name="close" /></MiuixIconButton>
            </div>
            <div class="sub">{{ time(app.latest_mtime) }}</div>
            <Skeleton v-if="tail.loading && tail.data?.pkg !== app.package" kind="text" :count="2" />
            <p v-else-if="tail.error" class="error">{{ tail.error }}</p>
            <template v-else>
              <div class="sub mono">{{ tail.data?.path || app.path }}</div>
              <button v-for="(item, j) in tail.data?.records" :key="j" class="record reveal" @click="inspectRecord(item)">
                <template v-if="item.data">
                  <span class="row badges">
                    <span class="pill accent">{{ item.data.method }}</span>
                    <span class="pill" :class="item.data.status_code >= 200 && item.data.status_code < 300 ? 'good' : 'bad'">{{ item.data.status_code || 0 }}</span>
                    <span>{{ item.data.stack }}</span><span>{{ item.data.duration_ms ?? '—' }} ms</span>
                  </span>
                  <b class="mono">{{ item.data.host }}{{ item.data.normalized_path || item.data.path || item.data.url }}</b>
                  <span class="sub">{{ item.data.sample_reason }} · 重复 {{ item.data.duplicate_suppressed_count || 0 }} · {{ item.data.page_activity?.split('.').pop() }}</span>
                </template>
                <template v-else>未完整尾行<span class="sub">{{ item.raw.slice(0, 140) }}</span></template>
              </button>
              <div v-if="!tail.data?.records.length" class="empty">暂无数据</div>
            </template>
          </div>
        </Transition>
      </div>
    </div>
  </MiuixCard>
  <div v-if="!captures.loading && !captures.error && !captures.data?.length" class="empty">暂无数据</div>
  <Details v-model="opened" :title="record ? record.method + ' · ' + record.status_code : '原始记录'"
           :subtitle="record && [record.endpoint_key || record.url, time(record.timestamp_ms)].join(' · ')"
           :sections="sections" :json="record && !rawMode ? pretty(record) : entry?.raw">
    <MiuixTabRow v-if="record" v-model="rawMode" role="tablist" class="segments mt" :tabs="['格式化', '原始']" contour />
  </Details>
</template>
