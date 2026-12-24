<script setup>
import { computed } from 'vue'
import { refractionMap } from './lens.js'

const props = defineProps({ id: String, width: Number, height: Number, strength: Number, dispersion: Number })
// Geometry changes only on resize. Changing intensity updates SVG uniforms instead.
const map = computed(() => refractionMap(props.width, props.height))
const channels = [
  '1 0 0 0 0  0 0 0 0 0  0 0 0 0 0  0 0 0 1 0',
  '0 0 0 0 0  0 1 0 0 0  0 0 0 0 0  0 0 0 1 0',
  '0 0 0 0 0  0 0 0 0 0  0 0 1 0 0  0 0 0 1 0',
]
</script>
<template>
  <filter v-if="map" :id="id" x="0%" y="0%" width="100%" height="100%" color-interpolation-filters="sRGB">
    <feImage :href="map" width="100%" height="100%" preserveAspectRatio="none" result="offsets" />
    <template v-if="dispersion">
      <template v-for="(matrix, i) in channels" :key="i">
        <feDisplacementMap in="SourceGraphic" in2="offsets" xChannelSelector="R" yChannelSelector="G"
                           :scale="strength * (1 + (i - 1) * dispersion / 400)" />
        <feColorMatrix type="matrix" :values="matrix" :result="'channel' + i" />
      </template>
      <feComposite in="channel0" in2="channel1" operator="arithmetic" k2="1" k3="1" />
      <feComposite in2="channel2" operator="arithmetic" k2="1" k3="1" />
    </template>
    <feDisplacementMap v-else in="SourceGraphic" in2="offsets" :scale="strength" xChannelSelector="R" yChannelSelector="G" />
  </filter>
</template>
