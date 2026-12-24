<script setup>
import { computed, ref } from 'vue'
import Icon from './Icon.vue'
import { useSession } from './session.js'

const props = defineProps({ pkg: { type: String, required: true }, fallback: String })
const { bridge, label } = useSession()
const samples = new Map([
  ['com.example.shop', 'bag'], ['com.demo.reader', 'book'], ['com.demo.music', 'note'],
  ['com.demo.weather', 'cloud'], ['com.demo.travel', 'map'], ['com.demo.notes', 'pen'],
])
const loaded = ref('')
const initial = computed(() => {
  const name = label(props.pkg, props.fallback)
  const shortName = name === props.pkg ? props.pkg.split('.').pop() : name
  return Array.from(shortName)[0]?.toUpperCase() || '?'
})
</script>
<template>
  <span class="app-icon" :class="{ loaded: loaded === pkg }" aria-hidden="true">
    <Icon v-if="!bridge && samples.has(pkg)" :name="samples.get(pkg)" />
    <span v-else-if="loaded !== pkg">{{ initial }}</span>
    <img v-if="bridge" :key="pkg" :src="'ksu://icon/' + encodeURIComponent(pkg)" alt="" loading="lazy"
         decoding="async" @load="loaded = pkg" @error="loaded = ''">
  </span>
</template>
