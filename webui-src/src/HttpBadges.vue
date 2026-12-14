<script setup>
import { computed } from 'vue'

const props = defineProps({ method: String, status: [Number, String] })
const verbTone = computed(() => {
  const verb = String(props.method).toUpperCase()
  if (verb === 'DELETE') return 'negative'
  if (['POST', 'PUT', 'PATCH'].includes(verb)) return 'warning'
  return 'info'
})
const statusTone = computed(() => {
  const code = Number(props.status)
  if (code >= 200 && code < 300) return 'positive'
  if (code >= 300 && code < 400) return 'warning'
  return code >= 100 && code < 200 ? 'info' : 'negative'
})
</script>
<template>
  <span v-if="method" class="badge method" :class="verbTone">{{ method }}</span>
  <span v-if="status != null" class="badge status-code" :class="statusTone">{{ status }}</span>
</template>
