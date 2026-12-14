<script setup>
import { computed, ref } from 'vue'
import { useSession } from './session.js'
import Icon from './Icon.vue'

const props = defineProps({ pkg: String, hint: String })
const { bridge, metadata, label } = useSession()
const loaded = ref('')
const palette = ['#1776e9', '#008e82', '#7260da', '#d05b36', '#d34674', '#408430']
const color = computed(() => {
  let hash = 0
  for (const char of props.pkg) hash = (hash * 31 + char.charCodeAt(0)) >>> 0
  return palette[hash % palette.length]
})
const initial = computed(() => {
  const name = label(props.pkg, props.hint)
  return ((name === props.pkg ? name.split('.').pop() : name)?.[0] || '?').toUpperCase()
})
</script>
<template>
  <span class="app-icon" :class="metadata.get(pkg)?.icon" :style="{ backgroundColor: color }" aria-hidden="true">
    <Icon v-if="metadata.get(pkg)?.icon" :name="metadata.get(pkg).icon" :size="23" />
    <template v-else>{{ initial }}</template>
    <img v-if="bridge" :key="pkg" :src="'ksu://icon/' + encodeURIComponent(pkg)" alt=""
         :class="{ loaded: loaded === pkg }" loading="lazy" decoding="async" @load="loaded = pkg" @error="loaded = ''">
  </span>
</template>
