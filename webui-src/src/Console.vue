<script setup>
import { computed, ref, watch } from 'vue'
import { provideSession } from './session.js'
import Icon from './Icon.vue'
import AppIcon from './AppIcon.vue'
import FilePath from './FilePath.vue'
import Segments from './Segments.vue'
import Overlay from './Overlay.vue'
import FloatingBar from './FloatingBar.vue'
import Overview from './Overview.vue'
import Logs from './Logs.vue'
import Scope from './Scope.vue'
import Captures from './Captures.vue'
import Tools from './Tools.vue'
import Appearance from './Appearance.vue'

const props = defineProps({ bridge: Object, demo: Boolean })
defineEmits(['toggle'])
const tabs = [
  { id: 'status', label: '概览' },
  { id: 'scope', label: '作用域' },
  { id: 'captures', label: '捕获' },
  { id: 'tools', label: '工具' },
]
const pages = { status: Overview, logs: Logs, scope: Scope, captures: Captures, tools: Tools }
const { status, tools, tab, overview, active, refreshId, refreshing, connected, toast, dialog, confirming, label } =
  provideSession(props.bridge, props.demo)
const index = computed(() => tabs.findIndex(t => t.id === tab.value))
const settings = ref(false)
const savedCount = ref(null)
watch(() => status.data, () => { savedCount.value = null })
const badges = computed(() => ({
  scope: savedCount.value ?? status.data?.scope?.count,
  tools: tools.data?.count,
}))
const scopePane = ref(0)
const visited = ref(new Set(['status']))
const direction = ref('forward')
watch(active, (next, old) => {
  const order = Object.keys(pages)
  direction.value = order.indexOf(next) > order.indexOf(old) ? 'forward' : 'back'
  visited.value.add(next)
})
function navigate(i) {
  if (i === 0) overview.value = 0
  tab.value = tabs[i].id
}
function openLogs() {
  overview.value = 1
  tab.value = 'status'
}
</script>
<template>
  <div class="shell" :class="{ offline: !connected, demo }" :inert="settings ? '' : null">
    <header>
      <div class="page-start row">
        <Segments v-if="tab === 'status'" v-model="overview" :tabs="['运行', '日志']" heading aria-label="概览" />
        <Segments v-else-if="tab === 'scope'" v-model="scopePane" :tabs="['应用', '配置文件']" heading aria-label="作用域" />
        <h1 v-else>{{ tab === 'tools' ? '协议工具' : '捕获' }}</h1>
        <div class="grow"></div>
        <button v-if="demo" class="row exit-demo" aria-label="退出演示" @click="$emit('toggle')">演示 <Icon name="close" :size="12" /></button>
        <button v-if="tab !== 'status'" class="icon-button" aria-label="日志" @click="openLogs">
          <Icon name="terminal" :size="21" />
        </button>
        <button class="icon-button" :aria-label="tab === 'scope' ? '重载' : '刷新'"
                :disabled="refreshing || !connected" @click="refreshId++">
          <Icon :class="{ spinning: refreshing }" name="refresh" :size="20" />
        </button>
        <button class="icon-button" aria-label="外观与导航" aria-haspopup="dialog" @click="settings = true">
          <Icon name="adjust" :size="21" />
        </button>
      </div>
      <div v-if="!connected" class="preview row">
        <span class="grow">浏览器预览 · 未连接 WebUI</span>
        <button class="button text-action" @click="$emit('toggle')">加载演示数据</button>
      </div>
    </header>
    <main>
      <Transition v-for="(page, key) in pages" :key="key" :name="direction">
        <section v-if="visited.has(key)" v-show="active === key" :id="'tab-' + key" class="page"
                 :inert="active !== key ? '' : null">
          <component :is="page" v-bind="key === 'scope' ? { pane: scopePane, onScopeCount: count => savedCount = count } : {}" />
        </section>
      </Transition>
    </main>
    <FloatingBar :tabs="tabs" :index="index" :badges="badges" @select="navigate" />
  </div>
  <Appearance v-model="settings" :tabs="tabs" :index="index" :badges="badges" />
  <Overlay v-model="confirming" :title="dialog?.title">
    <h2>{{ dialog?.title }}</h2>
    <div v-if="dialog?.pkg" class="row app-context">
      <AppIcon :pkg="dialog.pkg" :fallback="dialog.fallback" />
      <b>{{ label(dialog.pkg, dialog.fallback) }}</b>
    </div>
    <div v-if="dialog?.path" class="confirm-path mono">
      <FilePath :path="dialog.path" />
    </div>
    <p>{{ dialog?.summary }}</p>
    <div class="actions">
      <button class="button" @click="confirming = false">取消</button>
      <button class="button destructive" @click="confirming = false; dialog.accept()">{{ dialog?.button }}</button>
    </div>
  </Overlay>
  <Transition name="toast"><div v-if="toast" role="status" class="toast">{{ toast }}</div></Transition>
</template>
