<script setup>
import { computed } from 'vue'
import { MiuixButton, MiuixCard, MiuixDivider, MiuixSmallTitle } from 'miuix-vue'
import { useSession, onPage } from './session.js'
import { size } from './model.js'
import Icon from './Icon.vue'
import HeroArt from './HeroArt.vue'
import Skeleton from './Skeleton.vue'
import AppIcon from './AppIcon.vue'

const { status, tools, run, action, pending, notify, label, connected } = useSession()
onPage('status', () => Promise.all([status.load(), tools.load()]))
const loading = computed(() => status.loading && !status.data)
const mod = computed(() => status.data?.module)
const zyg = computed(() => status.data?.zygisk)
const scope = computed(() => status.data?.scope)
const state = computed(() => {
  if (!connected) return '未连接'
  if (status.error) return '不可用'
  if (!mod.value?.enabled) return mod.value?.state === 'pending_remove' ? '待移除' : '已禁用'
  return zyg.value?.active === false || !status.data.dex?.exists || !scope.value?.valid ? '运行异常' : '运行中'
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
    { icon: 'chip', name: 'DEX', value, unit, detail: dex?.sha256_12 },
    { icon: 'shield', name: '白名单', value: sc ? sc.valid ? sc.count : '无效' : '—', unit: sc?.valid ? '条' : '' },
    { icon: 'pulse', name: '托管进程', value: sc?.running_count ?? '—', unit: sc && '/ ' + sc.count },
    { icon: 'box', name: '已沉淀工具', value: tools.data?.count ?? '—', unit: tools.data ? '个' : '', error: tools.error },
  ]
})
function restart(pkg) {
  action(pkg, async () => {
    await run('restart', pkg)
    notify('已强停 ' + label(pkg))
    await status.load()
  })
}
</script>
<template>
  <MiuixCard class="hero">
    <HeroArt />
    <Skeleton v-if="loading" :count="1" kind="hero" />
    <div v-else class="hero-copy reveal">
      <div class="row">
        <i class="dot" :class="{ live: state === '运行中', off: connected && state !== '运行中' }"></i>
        <h2>{{ state }}</h2>
      </div>
      <div class="row hero-meta">
        <span class="pill">{{ mod?.version || 'v0.2.0' }}{{ mod?.version_code ? ' (' + mod.version_code + ')' : '' }}</span>
        <span class="pill">{{ zyg?.implementation || 'Zygisk' }} {{ zyg?.version }}</span>
      </div>
    </div>
  </MiuixCard>
  <p v-for="warning in warnings" :key="warning" class="error" role="alert">{{ warning }}</p>
  <div class="metrics">
    <MiuixCard v-for="(metric, i) in metrics" :key="metric.name">
      <Skeleton v-if="loading || i === 3 && tools.loading && !tools.data" kind="tile" :count="1" />
      <div v-else class="metric reveal" :style="{ '--i': i }">
        <div class="row">
          <span class="symbol" :class="metric.icon"><Icon :name="metric.icon" :size="18" /></span>
          {{ metric.name }}
        </div>
        <button v-if="metric.error || metric.detail" class="value" :aria-label="metric.error || 'DEX SHA-256 ' + metric.detail"
                @click="notify(metric.error || 'SHA-256 · ' + metric.detail)">
          {{ metric.value }} <small>{{ metric.unit }}</small>
        </button>
        <div v-else class="value">{{ metric.value }} <small>{{ metric.unit }}</small></div>
      </div>
    </MiuixCard>
  </div>
  <div class="row section-title">
    <MiuixSmallTitle text="进程列表" />
    <span v-if="scope" class="grow right">{{ scope.running_count }} 运行中</span>
  </div>
  <MiuixCard class="list">
    <Skeleton v-if="loading" />
    <template v-else-if="status.data?.processes?.length">
      <template v-for="(p, i) in status.data.processes" :key="i + p.process">
        <MiuixDivider v-if="i" />
        <div class="row item reveal" :style="{ '--i': Math.min(i, 6) }">
          <AppIcon :pkg="p.package" />
          <div class="grow">
            <h3>{{ label(p.package, p.process) }}</h3>
            <div v-if="label(p.package) !== p.package" class="sub">{{ p.process }}</div>
            <div v-if="p.running" class="row badges">
              <span class="pill good">PID {{ p.pid }}</span>
              <span class="pill mono" :class="{ bad: p.resident_so_maps > 0 }">maps {{ p.resident_so_maps }}</span>
            </div>
            <span v-else class="sub">未运行</span>
          </div>
          <MiuixButton class="restart" :disabled="pending.has(p.package)" @click="restart(p.package)">
            <Icon name="refresh" :size="14" :class="{ spinning: pending.has(p.package) }" />重启
          </MiuixButton>
        </div>
      </template>
    </template>
    <div v-else class="empty"><Icon name="pulse" :size="28" />暂无数据</div>
  </MiuixCard>
</template>
