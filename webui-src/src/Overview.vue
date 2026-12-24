<script setup>
import { computed } from 'vue'
import { useSession, onPage } from './session.js'
import { size } from './model.js'
import Icon from './Icon.vue'
import Ribbon from './Ribbon.vue'
import AppIcon from './AppIcon.vue'
import Skeleton from './Skeleton.vue'

const { status, tools, run, action, pending, notify, label, connected } = useSession()
onPage('status', () => Promise.all([status.load(), tools.load()]))
const loading = computed(() => status.loading && !status.data)
const mod = computed(() => status.data?.module)
const zyg = computed(() => status.data?.zygisk)
const scope = computed(() => status.data?.scope)
const state = computed(() => {
  if (!connected) return { text: '未连接', tone: 'neutral' }
  if (status.error) return { text: '不可用', tone: 'negative' }
  if (mod.value?.state === 'pending_remove') return { text: '待移除', tone: 'warning' }
  if (!mod.value?.enabled) return { text: '已禁用', tone: 'neutral' }
  if (zyg.value?.active === false || !status.data.dex?.exists || !scope.value?.valid) {
    return { text: '运行异常', tone: 'negative' }
  }
  return { text: '运行中', tone: 'positive' }
})
const warnings = computed(() => {
  const data = status.data
  return [
    status.error,
    data && !scope.value?.valid && (scope.value?.error || 'scope.conf 无效'),
    scope.value?.staged_diff && '待更新的作用域与当前配置不一致',
    mod.value?.staged_update && '模块更新待重启',
    data && !data.dex?.exists && 'classes.dex 缺失',
    zyg.value?.active === false && 'Zygisk 未启用',
  ].filter(Boolean)
})
const metrics = computed(() => {
  const dex = status.data?.dex
  const [value, unit] = dex?.exists ? size(dex.bytes).split(' ') : [dex ? '缺失' : '—']
  const sc = scope.value
  return [
    { name: 'DEX', value, unit, detail: dex?.sha256_12, tone: dex && !dex.exists ? 'negative' : '' },
    { name: '白名单', value: sc ? sc.valid ? sc.count : '无效' : '—', unit: sc?.valid ? '条' : '',
      tone: sc && !sc.valid ? 'negative' : '' },
    { name: '托管进程', value: sc?.running_count ?? '—', unit: sc && '/ ' + sc.count, tone: 'info' },
    { name: '已沉淀工具', value: tools.data?.count ?? '—', unit: tools.data ? '个' : '',
      error: tools.error, tone: tools.error ? 'negative' : 'protocol' },
  ]
})
function showDetail(metric) {
  if (metric.error || metric.detail) notify(metric.error || 'SHA-256 · ' + metric.detail)
}
function restart(pkg) {
  action(pkg, async () => {
    await run('restart', pkg)
    notify('已强停 ' + label(pkg))
    await status.load()
  })
}
</script>
<template>
  <div class="card overview">
    <div class="runtime-cover">
      <Ribbon />
      <div class="row wordmark">
        <svg width="31" height="29" viewBox="0 0 34 31" aria-hidden="true">
          <path d="M1 27 13 4q4-7 8 0l12 23q1 2-2 2h-5q-2 0-3-2L17 15l-6 12q-1 2-3 2H3q-3 0-2-2Z" fill="currentColor"/>
          <path d="m13 4 4 11-6 12q-1 2-3 2H3q-3 0-2-2Z" fill="#69bcff"/>
          <circle cx="17" cy="26" r="3" fill="currentColor"/>
        </svg>
        AHA Runtime
      </div>
      <Skeleton v-if="loading" :count="1" kind="state" />
      <div v-else class="state reveal">
        <div class="row">
          <h2 class="badge" :class="state.tone"><i class="dot"></i>{{ state.text }}</h2>
          <span class="version">{{ mod?.version || 'v0.2.0' }}{{ mod?.version_code ? ' (' + mod.version_code + ')' : '' }}</span>
        </div>
        <div class="runtime">{{ zyg?.implementation || 'Zygisk' }} {{ zyg?.version }}</div>
      </div>
    </div>
    <div class="metrics">
      <div v-for="(metric, i) in metrics" :key="metric.name" class="tile" :class="metric.tone">
        <Skeleton v-if="loading || i === 3 && tools.loading && !tools.data" kind="tile" :count="1" />
        <component v-else :is="metric.error || metric.detail ? 'button' : 'div'" class="metric reveal"
                   :style="{ '--i': i }" :title="metric.detail" @click="showDetail(metric)">
          <div class="value">{{ metric.value }} <small v-if="metric.unit">{{ metric.unit }}</small></div>
          <span>{{ metric.name }}</span>
        </component>
      </div>
    </div>
  </div>
  <p v-for="warning in warnings" :key="warning" class="error" role="alert">{{ warning }}</p>
  <div class="row section-title">
    <h3 class="grow">进程列表</h3>
    <span v-if="scope">{{ scope.running_count }} 个运行中</span>
  </div>
  <div class="card list">
    <Skeleton v-if="loading" />
    <template v-else-if="status.data?.processes?.length">
      <div v-for="(p, i) in status.data.processes" :key="i + p.process" class="row item process reveal"
           :style="{ '--i': Math.min(i, 6) }">
        <AppIcon :pkg="p.package" />
        <div class="grow">
          <h3>{{ label(p.package, p.process) }}</h3>
          <div v-if="label(p.package) !== p.package" class="sub">{{ p.process }}</div>
          <div class="badges">
            <template v-if="p.running">
              <span class="badge positive"><i class="dot"></i>PID {{ p.pid }}</span>
              <span class="badge" :class="p.resident_so_maps > 0 ? 'warning' : 'neutral'">maps {{ p.resident_so_maps }}</span>
            </template>
            <span v-else class="badge neutral">未运行</span>
          </div>
        </div>
        <button class="icon-button restart" :disabled="pending.has(p.package)" :aria-label="'重启 ' + p.package"
                @click="restart(p.package)">
          <Icon name="restart" :size="19" :class="{ spinning: pending.has(p.package) }" />
        </button>
      </div>
    </template>
    <div v-else class="empty">
      <Icon name="layers" :size="28" />
      {{ connected ? '暂无进程' : '连接 WebUI 或加载演示数据以查看进程' }}
    </div>
  </div>
</template>
