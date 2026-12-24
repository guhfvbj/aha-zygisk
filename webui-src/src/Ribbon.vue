<script setup>
import { useId } from 'vue'

const id = 'wave' + useId()
</script>
<template>
  <svg class="ribbon" viewBox="0 0 250 166" aria-hidden="true" preserveAspectRatio="none">
    <defs>
      <linearGradient :id="id + 'back'" x1=".15" y1=".8" x2="1" y2=".38">
        <stop stop-color="#74ccff" stop-opacity="0" />
        <stop offset=".4" stop-color="#b1e2ff" />
        <stop offset=".66" stop-color="#488eff" />
        <stop offset="1" stop-color="#0050d8" />
      </linearGradient>
      <linearGradient :id="id + 'face'" x1=".2" y1="1" x2=".85" y2=".12">
        <stop stop-color="#dcf7ff" stop-opacity="0" />
        <stop offset=".33" stop-color="#ceedff" />
        <stop offset=".64" stop-color="#59aeff" />
        <stop offset=".87" stop-color="#98daff" />
        <stop offset="1" stop-color="#e3faff" />
      </linearGradient>
      <linearGradient :id="id + 'turn'" x1=".3" y1="1" x2=".58" y2=".01">
        <stop stop-color="#69c7ff" stop-opacity=".12" />
        <stop offset=".5" stop-color="#1078ff" />
        <stop offset="1" stop-color="#074ac4" />
      </linearGradient>
      <linearGradient :id="id + 'edge'" x1=".03" y1="1" x2=".78" y2=".18">
        <stop stop-color="#defbff" stop-opacity="0" />
        <stop offset=".62" stop-color="#e3f9ff" />
        <stop offset="1" stop-color="white" />
      </linearGradient>
    </defs>
    <path d="M0 154C129 156 113 18 196 18S244 140 112 191L250 197V166H0Z" :fill="'url(#'+id+'back)'" />
    <path d="M72 169C182 146 255 18 196 18C273 29 231 163 107 193Z" :fill="'url(#'+id+'turn)'" />
    <path d="M-8 145C115 175 111 -10 217 20C153 17 172 182 19 179Z" :fill="'url(#'+id+'face)'" />
    <path v-for="i in 14" :key="i" :d="'M-8 ' + (145 + 2*i) + 'C' + (115 + 4*i) + ' 175 ' + (111 + 3*i) + ' ' + (-10 + i*2) + ' 217 20'"
          :stroke="'url(#'+id+'edge)'" :stroke-width="i === 1 ? 1.5 : .45" fill="none" :opacity="1 - i * .055" />
    <path d="M60 196C165 189 178 87 266 61V174H60Z" :fill="'url(#'+id+'back)'" />
    <path d="M30 178C171 183 207 48 266 70V110C182 113 182 206 30 178Z" :fill="'url(#'+id+'face)'" />
    <path d="M30 178C171 183 207 48 266 70M27 182C169 186 209 58 266 73" :stroke="'url(#'+id+'edge)'" fill="none" />
  </svg>
</template>
