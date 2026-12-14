<script setup>
import { LazyMotion, domAnimation } from 'motion-v'
import { ref } from 'vue'
import { detectBridge } from './bridge.js'
import Console from './Console.vue'
const bridge = detectBridge()
const demo = ref(false)
</script>
<template>
  <LazyMotion :features="domAnimation">
    <Console :key="String(demo)" :bridge="bridge" :demo="demo" @toggle="demo = !demo" />
  </LazyMotion>
</template>
