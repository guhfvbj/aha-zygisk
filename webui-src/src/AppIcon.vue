<script setup>
import { computed, ref } from 'vue'
import { useSession } from './session.js'

const props = defineProps({ pkg: String })
const { bridge, label } = useSession()
const loaded = ref(false)
const initial = computed(() => {
  const name = label(props.pkg)
  const shortName = name === props.pkg ? props.pkg.split('.').pop() : name
  return Array.from(shortName)[0]?.toUpperCase() || '?'
})
</script>
<template>
  <span class="app-icon" :class="{ loaded }" aria-hidden="true">
    <span v-if="!loaded">{{ initial }}</span>
    <img v-if="bridge" :src="'ksu://icon/' + encodeURIComponent(pkg)" alt="" loading="lazy"
         decoding="async" @load="loaded = true" @error="loaded = false">
  </span>
</template>
