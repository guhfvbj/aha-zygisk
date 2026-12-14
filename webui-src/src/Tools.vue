<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { MiuixButton, MiuixCard, MiuixIconButton, MiuixProgressIndicator, MiuixSearchBar, MiuixSmallTitle } from 'miuix-vue'
import { onPage, useSession } from './session.js'
import { pretty, size } from './model.js'
import { toolCommand, toolDirs } from './bridge.js'
import AppIcon from './AppIcon.vue'
import Skeleton from './Skeleton.vue'
import Icon from './Icon.vue'
import Details from './Details.vue'

const { tools, run, action, pending, connected, notify, copy, confirm, label } = useSession()
const search = ref('')
const app = ref('')
const expanded = reactive(new Set())
const showDirs = ref(false)
const groups = computed(() => tools.data?.groups || [])
const summary = computed(() => ({ 应用: groups.value.length, 工具: tools.data?.count, 契约: tools.data?.files?.length }))
const dirs = computed(() => tools.data?.storage_dirs || toolDirs)
const visible = computed(() => {
  const keyword = search.value.trim().toLowerCase()
  const result = groups.value.filter(g => !app.value || app.value === g.pkg)
  if (!keyword) return result
  return result.map(g => ({
    ...g,
    tools: g.tools.filter(t => [t.name, t.description, t.endpoint, t.method, t.stack, g.pkg, label(g.pkg, g.label)]
      .join(' ').toLowerCase().includes(keyword)),
  })).filter(g => g.tools.length)
})
function showAll() {
  for (const group of visible.value) expanded.add(group.pkg)
}
watch([search, app], () => { if (search.value || app.value) showAll() })
watch(groups, list => {
  if (!list.some(g => g.pkg === app.value)) app.value = ''
  if (search.value) showAll()
})
onPage('tools', () => tools.load())

function sync() {
  action('sync', async () => {
    const { synced = [] } = await run('sync-settled')
    const count = synced.reduce((sum, item) => sum + Number(item.rules || 0), 0)
    notify('已同步 ' + synced.length + ' 个应用 · ' + count + ' 条规则')
  })
}
function copyCommand() {
  copy((tools.data?.agent_command || toolCommand) +
    '\n# CLI: python3 tools/protohub_cli.py tools list --json\n# MCP: python3 tools/protohub_mcp.py')
}
function remove(file) {
  confirm('删除契约', '删除 ' + file.path + ' 及其中的全部工具？此操作无法撤销。', '确认删除', () =>
    action(file.path, async () => {
      await run('tool-delete', file.source, file.name)
      notify('已删除 ' + file.name)
      await tools.load()
    }))
}

const opened = ref(false)
const tool = ref(null)
const sections = computed(() => {
  const t = tool.value
  if (!t) return []
  return [
    ['工具信息', [t.description, [t.method, t.stack].filter(Boolean).join(' · '), t.endpoint, t.path].filter(Boolean).join('\n')],
    ['页面', t.pages], ['参数', t.params], ['输入 Schema', t.raw.input_schema], ['响应 Schema', t.output],
    ['响应裁剪路径', t.raw.response_projection], ['响应格式', t.raw.response_format], ['错误变体', t.errors],
  ].filter(([, content]) => content && (!Array.isArray(content) || content.length))
})
const json = computed(() => tool.value && pretty({
  package_name: tool.value.pkg, source_path: tool.value.path, tool: tool.value.raw, output_schema: tool.value.output,
}))
</script>
<template>
  <MiuixSmallTitle text="协议工具" />
  <div class="metrics summary">
    <MiuixCard v-for="(value, name) in summary" :key="name">
      <Skeleton v-if="tools.loading && !tools.data" kind="tile" :count="1" />
      <div v-else class="metric reveal">{{ name }}<div class="value">{{ value || 0 }}</div></div>
    </MiuixCard>
  </div>
  <div class="row storage">
    <button class="row path grow" :aria-expanded="showDirs" @click="showDirs = !showDirs">
      <Icon name="folder" :size="16" /><span>…/tools</span><Icon name="down" :size="14" :class="{ flipped: showDirs }" />
    </button>
    <MiuixButton class="tonal" :disabled="pending.has('sync') || !connected" @click="sync">
      <MiuixProgressIndicator v-if="pending.has('sync')" type="circular" :size="15" :stroke-width="2" />同步去重
    </MiuixButton>
    <MiuixButton @click="copyCommand">复制命令</MiuixButton>
  </div>
  <div class="accordion" :class="{ open: showDirs }"><div><pre>{{ dirs.join('\n') }}</pre></div></div>
  <MiuixSearchBar v-model="search" label="搜索应用、工具或接口" />
  <div class="row filter-line">
    <div class="row pills grow">
      <button :aria-pressed="!app" @click="app = ''">全部</button>
      <button v-for="g in groups" :key="g.pkg" :aria-pressed="app === g.pkg" @click="app = g.pkg">{{ label(g.pkg, g.label) }}</button>
    </div>
    <MiuixIconButton aria-label="全部展开" @click="showAll"><Icon name="expand" /></MiuixIconButton>
    <MiuixIconButton aria-label="全部折叠" @click="expanded.clear()"><Icon name="collapse" /></MiuixIconButton>
  </div>
  <p v-if="tools.error" class="error">{{ tools.error }}</p>
  <Skeleton v-if="tools.loading && !tools.data" kind="tools" />
  <MiuixCard v-for="(g, i) in visible" :key="g.pkg" class="padded reveal group" :style="{ '--i': Math.min(i, 6) }">
    <button class="row app-head" :aria-expanded="expanded.has(g.pkg)" :data-toggle-tool-app="g.pkg"
            @click="expanded.has(g.pkg) ? expanded.delete(g.pkg) : expanded.add(g.pkg)">
      <AppIcon :pkg="g.pkg" :hint="g.label" />
      <span class="grow">
        <b>{{ label(g.pkg, g.label) }}</b>
        <span v-if="label(g.pkg, g.label) !== g.pkg" class="sub">{{ g.pkg }}</span>
      </span>
      <span class="pill accent">{{ g.tools.length }} 工具</span>
      <Icon name="down" :class="{ flipped: expanded.has(g.pkg) }" />
    </button>
    <div class="accordion" :class="{ open: expanded.has(g.pkg) }" :inert="expanded.has(g.pkg) ? null : ''">
      <div>
        <button v-for="(t, j) in g.tools" :key="j" class="row tool-item" @click="tool = t; opened = true">
          <span class="grow">
            <span v-if="t.method" class="pill good">{{ t.method }}</span>
            <b class="mono">{{ t.name }}</b>
            <span class="sub">{{ t.description || t.endpoint }}</span>
          </span>
          <span class="sub">{{ t.count }} 参</span><Icon name="next" :size="16" />
        </button>
        <div v-for="source in g.sources" :key="source.path" class="row source">
          <span class="sub grow mono">{{ source.path }} · {{ size(source.bytes) }}</span>
          <MiuixIconButton class="bad" :aria-label="'删除 ' + source.name" :disabled="pending.has(source.path)" @click="remove(source)">
            <Icon name="trash" :size="18" />
          </MiuixIconButton>
        </div>
      </div>
    </div>
  </MiuixCard>
  <div v-if="!tools.loading && !tools.error && !visible.length" class="empty">暂无数据</div>
  <Details v-model="opened" :title="tool?.name" :subtitle="tool && label(tool.pkg) + ' · ' + tool.pkg" :sections="sections" :json="json" />
</template>
