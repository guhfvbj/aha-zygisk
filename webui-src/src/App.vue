<script setup>
import { ref } from 'vue'
import { detectBridge } from './bridge.js'
import Console from './Console.vue'
import { provideAppearance } from './useAppearance.js'

provideAppearance()
const bridge = detectBridge()
const demo = ref(false)
</script>
<template>
  <Console :key="String(demo)" :bridge="bridge" :demo="demo" @toggle="demo = !demo" />
</template>
