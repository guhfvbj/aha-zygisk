<script setup>
import { computed, ref, watch } from 'vue'
import { MiuixCard, MiuixButton, MiuixDivider, MiuixIconButton, MiuixInput, MiuixSearchBar, MiuixSwitch, MiuixTabRow } from 'miuix-vue'
import { nativePackages } from './bridge.js'
import { encode, togglePackage, validateScope } from './model.js'
import { useSession, resource, onPage } from './session.js'
import AppIcon from './AppIcon.vue'
import Icon from './Icon.vue'
import Skeleton from './Skeleton.vue'

const { run, connected, bridge, metadata, label, resolve, action, pending, notify, status } = useSession()
const pane = ref(0)
const filter = ref('user')
const kind = computed(() => filter.value === 'all' ? 'all' : 'user')
const search = ref('')
const limit = ref(120)
const text = ref('')
const saved = ref(null)
const validation = computed(() => validateScope(text.value))
const dirty = computed(() => saved.value !== null && text.value !== saved.value)
const selected = computed(() => new Set(validation.value.entries.filter(name => !name.includes(':'))))
const children = computed(() => new Set(validation.value.entries.filter(name => name.includes(':')).map(name => name.split(':')[0])))
const scope = resource(() => run('scope-get'))
const problem = computed(() => scope.error || validation.value.error ||
  (scope.data?.valid === false && !text.value && scope.data.bytes > 0 ? scope.data.error : ''))
const busy = computed(() => scope.loading || pending.has('save'))
const disabled = computed(() => !connected || busy.value || !!problem.value || saved.value === null)

function packageList(kind) {
  return resource(async () => {
    let rows = bridge ? await nativePackages(kind) : []
    if (!rows.length) rows = (await run('packages', kind)).packages || []
    for (const item of rows) {
      if (item.appLabel || item.label) metadata.set(item.package, item)
    }
    resolve(rows.map(p => p.package))
    return rows
  })
}
const lists = { user: packageList('user'), all: packageList('all') }
const apps = computed(() => lists[kind.value])
async function reloadScope() {
  await scope.load()
  if (!scope.error && scope.data) {
    text.value = saved.value = scope.data.raw || ''
    resolve([...selected.value, ...children.value])
  }
}
async function reload(force = true) {
  if (!connected || pending.has('save')) return
  if (force) lists[kind.value === 'all' ? 'user' : 'all'].data = null
  await Promise.all([
    (force || !dirty.value) && reloadScope(),
    !pane.value && (force || !apps.value.data) && apps.value.load(),
  ])
}
onPage('scope', reload)
watch([kind, pane], () => {
  if (connected && !pane.value && !apps.value.data && !apps.value.loading) apps.value.load()
})
watch([filter, search], () => { limit.value = 120 })
const filtered = computed(() => {
  const query = search.value.trim().toLowerCase()
  const rows = new Map((apps.value.data || []).map(row => [row.package, row]))
  if (filter.value === 'enabled') {
    for (const pkg of [...selected.value, ...children.value]) {
      if (!rows.has(pkg)) rows.set(pkg, { package: pkg })
    }
  }
  return [...rows.values()].filter(({ package: pkg }) => {
    if (filter.value === 'enabled' && !selected.value.has(pkg) && !children.value.has(pkg)) return false
    return !query || (pkg + ' ' + label(pkg)).toLowerCase().includes(query)
  }).sort((a, b) => Number(selected.value.has(b.package)) - Number(selected.value.has(a.package)) ||
    label(a.package).localeCompare(label(b.package), 'zh-CN'))
})
function toggle(pkg, value) {
  const next = togglePackage(text.value, pkg, value)
  const { error } = validateScope(next)
  if (error) return notify(error)
  text.value = next
}
function save() {
  if (disabled.value) return
  action('save', async () => {
    await run('scope-set', encode(text.value))
    saved.value = text.value
    scope.data = { raw: text.value, valid: true }
    notify('已保存')
  })
}
function process(pkg) {
  return status.data?.processes?.find(p => p.process === pkg)
}
</script>
<template>
  <MiuixTabRow v-model="pane" class="segments" role="tablist" :tabs="['应用', '配置文件']" contour />
  <div class="scope-deck">
    <Transition :name="pane === 1 ? 'forward' : 'back'">
      <div v-show="!pane" class="scope-scroll">
        <MiuixSearchBar v-model="search" label="搜索应用或包名" />
        <div class="row pills">
          <button v-for="(name, key) in { user: '第三方', enabled: '已启用', all: '全部' }" :key="key"
                  :aria-pressed="filter === key" @click="filter = key">{{ name }}</button>
        </div>
        <MiuixCard class="list">
          <div class="row toolbar">
            <b class="grow">已选 {{ selected.size }} <span v-if="dirty" class="accent">· 未保存</span></b>
            <MiuixIconButton aria-label="重载" :disabled="busy || !connected" @click="reload()">
              <Icon name="refresh" :class="{ spinning: scope.loading }" />
            </MiuixIconButton>
            <MiuixButton type="primary" :disabled="disabled" @click="save">保存</MiuixButton>
          </div>
          <p v-if="problem || apps.error" class="error">{{ problem || apps.error }}</p>
          <Skeleton v-if="(scope.loading && !scope.data) || (apps.loading && !apps.data)" :count="6" kind="apps" />
          <template v-else-if="filtered.length">
            <template v-for="(item, i) in filtered.slice(0, limit)" :key="item.package">
              <MiuixDivider />
              <div class="row item reveal" :style="{ '--i': Math.min(i, 6) }">
                <AppIcon :pkg="item.package" />
                <div class="grow">
                  <h3>{{ label(item.package) }}</h3>
                  <div v-if="label(item.package) !== item.package" class="sub">{{ item.package }}</div>
                  <div class="row badges">
                    <span v-if="item.running || process(item.package)?.running" class="pill good">PID {{ item.pid || process(item.package)?.pid || '—' }}</span>
                    <span v-if="children.has(item.package)" class="pill accent">子进程</span>
                    <span v-if="metadata.get(item.package)?.versionName" class="sub">v{{ metadata.get(item.package).versionName }}</span>
                  </div>
                </div>
                <MiuixSwitch :aria-label="label(item.package)" :model-value="selected.has(item.package)" :disabled="disabled"
                             @update:model-value="toggle(item.package, $event)" />
              </div>
            </template>
            <MiuixButton v-if="filtered.length > limit" @click="limit += 120">加载更多 · {{ filtered.length - limit }}</MiuixButton>
          </template>
          <div v-else-if="!apps.error" class="empty">暂无数据</div>
        </MiuixCard>
      </div>
    </Transition>
    <Transition :name="pane === 1 ? 'forward' : 'back'">
      <div v-show="pane === 1" class="scope-scroll">
        <MiuixCard class="padded">
          <div class="row">
            <h3 class="grow mono">scope.conf</h3>
            <span class="pill">{{ validation.bytes }} B · {{ validation.entries.length }} 条</span>
          </div>
          <MiuixInput v-model="text" class="editor" :single-line="false" placeholder="com.example.app"
                      :readonly="!connected || busy || saved === null" spellcheck="false" autocapitalize="off" />
          <div aria-live="polite" class="validation row" :class="{ bad: problem }">
            <template v-if="problem">{{ problem }}</template>
            <template v-else-if="connected && saved !== null"><Icon name="check" :size="16" />{{ dirty ? '有效 · 未保存' : '有效' }}</template>
          </div>
          <div class="actions">
            <MiuixButton :disabled="busy || !connected" @click="reload()">重载</MiuixButton>
            <MiuixButton type="primary" :disabled="disabled" @click="save">保存</MiuixButton>
          </div>
        </MiuixCard>
      </div>
    </Transition>
  </div>
</template>
