<script setup>
import { computed, ref } from 'vue'
import { useSession } from './session.js'

const props = defineProps({ pkg: { type: String, required: true }, fallback: String })
const { bridge, label } = useSession()
const loaded = ref('')
const initial = computed(() => {
  const name = label(props.pkg, props.fallback)
  const shortName = name === props.pkg ? props.pkg.split('.').pop() : name
  return Array.from(shortName)[0]?.toUpperCase() || '?'
})
</script>
<template>
  <span class="app-icon" :class="{ loaded: loaded === pkg }" aria-hidden="true">
    <span v-if="loaded !== pkg">{{ initial }}</span>
    <img v-if="bridge" :key="pkg" :src="'ksu://icon/' + encodeURIComponent(pkg)" alt="" loading="lazy"
         decoding="async" @load="loaded = pkg" @error="loaded = ''">
  </span>
</template>
