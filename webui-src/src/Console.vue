<script setup>
import { computed, ref, watch } from 'vue'
import { MiuixButton, MiuixIconButton, MiuixDialog, MiuixTabRow } from 'miuix-vue'
import { provideSession } from './session.js'
import Icon from './Icon.vue'
import FloatingBar from './FloatingBar.vue'
import Overview from './Overview.vue'
import Logs from './Logs.vue'
import Scope from './Scope.vue'
import Captures from './Captures.vue'
import Tools from './Tools.vue'

const props = defineProps({ bridge: Object, demo: Boolean })
defineEmits(['toggle'])
const tabs = [
  { id: 'status', label: '概览' },
  { id: 'scope', label: '作用域' },
  { id: 'captures', label: '捕获' },
  { id: 'tools', label: '工具' },
]
const pages = { status: Overview, logs: Logs, scope: Scope, captures: Captures, tools: Tools }
const { tab, overview, active, refreshId, refreshing, connected, status, toast, dialog, confirming } =
  provideSession(props.bridge, props.demo)
const index = computed(() => tabs.findIndex(t => t.id === tab.value))
const mod = computed(() => status.data?.module)
const visited = ref(new Set(['status']))
const direction = ref('forward')
watch(active, (next, old) => {
  const order = Object.keys(pages)
  direction.value = order.indexOf(next) > order.indexOf(old) ? 'forward' : 'back'
  visited.value.add(next)
})
function navigate(i) {
  if (i === 0 && tab.value === 'status') overview.value = 0
  tab.value = tabs[i].id
}
function openLogs() {
  overview.value = 1
  tab.value = 'status'
}
</script>
<template>
  <div class="shell" :inert="confirming ? '' : null">
    <header class="row topbar">
      <svg class="logo" viewBox="0 0 32 32" aria-hidden="true">
        <path fill="currentColor" d="M14 2q2-1 4 0l12 6q2 1 0 2L18 16q-2 1-4 0L2 10Q0 9 2 8Z"/>
        <path fill="currentColor" d="M2 15l3-1.5 9 4.5q2 1 4 0l9-4.5 3 1.5q2 1 0 2l-12 6q-2 1-4 0L2 17q-2-1 0-2Z" opacity=".78"/>
        <path fill="currentColor" d="M2 22l3-1.5 9 4.5q2 1 4 0l9-4.5 3 1.5q2 1 0 2l-12 6q-2 1-4 0L2 24q-2-1 0-2Z" opacity=".5"/>
      </svg>
      <h1>ProtoHub</h1>
      <span class="pill version">{{ mod?.version || 'v0.2.0' }}</span>
      <i class="dot" :class="{ live: mod?.enabled, off: status.error || mod && !mod.enabled }"></i>
      <div class="grow"></div>
      <MiuixIconButton aria-label="日志" :class="{ accent: active === 'logs' }" @click="openLogs"><Icon name="terminal" :size="22" /></MiuixIconButton>
      <MiuixIconButton aria-label="刷新" :disabled="refreshing || !connected" @click="refreshId++">
        <Icon :class="{ spinning: refreshing }" name="refresh" :size="23" />
      </MiuixIconButton>
    </header>
    <div v-if="!bridge" class="row banner">
      <Icon name="monitor" :size="17" />
      <span class="grow">{{ demo ? '本地演示' : '浏览器预览 · 未连接 WebUI' }}</span>
      <MiuixButton @click="$emit('toggle')">{{ demo ? '退出演示' : '加载演示数据' }}<Icon name="next" :size="13" /></MiuixButton>
    </div>
    <main>
      <Transition :name="direction">
        <MiuixTabRow v-show="tab === 'status'" v-model="overview" role="tablist" class="segments" :tabs="['运行', '日志']" contour />
      </Transition>
      <!-- Each visited pane owns its scroll container, including the two overview views. -->
      <Transition v-for="(page, key) in pages" :key="key" :name="direction">
        <section v-if="visited.has(key)" v-show="active === key" :id="'tab-' + key" class="page"
                 :inert="active !== key ? '' : null">
          <component :is="page" />
        </section>
      </Transition>
    </main>
    <FloatingBar :tabs="tabs" :index="index" @select="navigate" />
  </div>
  <MiuixDialog v-model="confirming" :title="dialog?.title" :summary="dialog?.summary">
    <div class="actions">
      <MiuixButton @click="confirming = false">取消</MiuixButton>
      <MiuixButton class="destructive" @click="confirming = false; dialog.accept()">{{ dialog?.button }}</MiuixButton>
    </div>
  </MiuixDialog>
  <Transition name="toast"><div v-if="toast" role="status" class="toast">{{ toast }}</div></Transition>
</template>
