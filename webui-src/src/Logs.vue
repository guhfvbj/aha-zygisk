<script setup>
import { computed, ref } from 'vue'
import { MiuixCard, MiuixIconButton, MiuixSearchBar } from 'miuix-vue'
import { onPage, resource, useSession } from './session.js'
import { logLevel } from './model.js'
import Icon from './Icon.vue'
import Skeleton from './Skeleton.vue'

const { run, copy, connected } = useSession()
const limit = ref(120)
const query = ref('')
const level = ref('全部')
const expanded = ref(false)
const logs = resource(() => run('logs', String(limit.value)))
onPage('logs', () => logs.load())
const lines = computed(() => {
  const term = query.value.trim().toLowerCase()
  return (logs.data?.logcat || '').split(/\r?\n/).filter(line => line &&
    (level.value === '全部' || logLevel(line) === level.value) && line.toLowerCase().includes(term))
})
</script>
<template>
  <MiuixCard class="padded diag">
    <div class="row">
      <button class="row grow" :aria-expanded="expanded" @click="expanded = !expanded">
        <Icon name="down" :class="{ flipped: expanded }" />
        <h3>运行诊断</h3><span class="sub mono">action.sh</span>
      </button>
      <MiuixIconButton aria-label="复制运行诊断" :disabled="!logs.data?.diagnostics" @click="copy(logs.data.diagnostics)"><Icon name="copy" :size="18" /></MiuixIconButton>
    </div>
    <div class="accordion" :class="{ open: expanded }"><div>
      <pre>{{ logs.data?.diagnostics || '暂无数据' }}</pre>
    </div></div>
  </MiuixCard>
  <MiuixCard class="padded">
    <div class="row">
      <h3 class="grow">Logcat</h3>
      <select v-model="limit" aria-label="日志行数" :disabled="!connected" @change="logs.load()">
        <option v-for="n in [120, 250, 500]" :key="n" :value="n">{{ n }} 行</option>
      </select>
      <MiuixIconButton aria-label="复制日志" :disabled="!lines.length" @click="copy(lines.join('\n'))"><Icon name="copy" :size="18" /></MiuixIconButton>
    </div>
    <MiuixSearchBar v-model="query" label="搜索日志" class="mt" />
    <div class="row pills levels">
      <button v-for="l in ['全部', 'E', 'W', 'I', 'D']" :key="l" :aria-pressed="level === l" @click="level = l">{{ l }}</button>
    </div>
    <p v-if="logs.error" class="error">{{ logs.error }}</p>
    <Skeleton v-else-if="logs.loading && !logs.data" kind="text" />
    <div v-else-if="lines.length" class="logcat mono reveal">
      <div v-for="(line, i) in lines" :key="i" :class="logLevel(line)">{{ line }}</div>
    </div>
    <div v-else class="empty">暂无数据</div>
  </MiuixCard>
</template>
