<script setup>
import { onMounted, onBeforeUnmount, ref, watch } from 'vue'
import { refractionMap } from './lens.js'
import Icon from './Icon.vue'

const props = defineProps({ tabs: Array, index: Number })
const emit = defineEmits(['select'])
const bar = ref(null)
const track = ref(null)
const pressed = ref(false)
const highlight = ref(props.index)
const map = ref('')
const motion = matchMedia('(prefers-reduced-motion: reduce)')
const clamp = n => Math.max(0, Math.min(3, n))

// Positions are measured in tab widths, shell deflection in pixels and lift in scale units.
const spring = x => ({ x, v: 0, target: x })
const lens = spring(props.index)
const shell = spring(0)
const lift = spring(0)
let pointer, startX, bounds, frame, lastTime

function step(s, dt, stiffness, damping) {
  s.v += ((s.target - s.x) * stiffness - s.v * damping) * dt
  s.x += s.v * dt
  if (motion.matches || (Math.abs(s.x - s.target) < .0005 && Math.abs(s.v) < .005)) {
    s.x = s.target
    s.v = 0
  }
}

function animate(now) {
  // Substep slow frames to keep the spring stable on busy WebViews.
  const elapsed = Math.max(0, Math.min((now - lastTime) / 1000, .04))
  const steps = Math.max(1, Math.ceil(elapsed * 120))
  for (let i = 0; i < steps; i++) {
    step(lens, elapsed / steps, pressed.value ? 1500 : 505, pressed.value ? 72 : 35)
    step(shell, elapsed / steps, 420, 29)
    step(lift, elapsed / steps, 540, 31)
  }
  const stretch = Math.min(Math.abs(lens.v) * .0065, .11)
  const style = bar.value.style
  style.setProperty('--x', lens.x * 100 + '%')
  style.setProperty('--shine', (lens.x + .5) * 25 + '%')
  style.setProperty('--nudge', shell.x + 'px')
  style.setProperty('--sx', 1 + lift.x + stretch)
  style.setProperty('--sy', 1 + lift.x - stretch * .58)
  style.setProperty('--glint', 50 - Math.tanh(lens.v / 6) * 36 + '%')
  lastTime = now
  frame = [lens, shell, lift].some(s => s.v || s.target !== s.x) ? requestAnimationFrame(animate) : 0
}
function start() {
  if (frame) return
  lastTime = performance.now()
  frame = requestAnimationFrame(animate)
}
function position(x) {
  return clamp((x - bounds.left) / bounds.width * 4 - .5)
}
function down(event) {
  if (pointer != null || event.button !== 0 || !event.isPrimary) return
  pointer = event.pointerId
  bounds = track.value.getBoundingClientRect()
  startX = event.clientX
  track.value.setPointerCapture(pointer)
  pressed.value = true
  if (!motion.matches) {
    lift.target = .095
    lift.v = 2.8 // Also give short taps lift when both events land in one frame.
  }
  highlight.value = lens.target = Math.round(position(startX))
  start()
}
function move(event) {
  if (pointer !== event.pointerId) return
  const dx = event.clientX - startX
  if (Math.abs(dx) < 3 && !shell.target) return
  lens.target = position(event.clientX)
  highlight.value = Math.round(lens.target)
  shell.target = motion.matches ? 0 : 3.8 * Math.tanh(dx / 62)
  start()
}
function up(event, cancel = false) {
  if (pointer !== event.pointerId) return
  pointer = null
  pressed.value = false
  shell.target = lift.target = 0
  highlight.value = lens.target = cancel ? props.index : Math.round(position(event.clientX))
  if (!cancel) emit('select', highlight.value)
  start()
}
watch(() => props.index, index => {
  highlight.value = lens.target = index
  start()
})

// The displacement texture is local and rebuilt only when the track width changes.
let observer
onMounted(() => {
  if (!window.ResizeObserver || !CSS.supports('backdrop-filter', 'url(#glass-optics)')) return
  observer = new ResizeObserver(([entry]) => {
    const width = Math.round(entry.contentRect.width / 4)
    if (width >= 56) map.value = refractionMap(width, 56)
  })
  observer.observe(track.value)
})
onBeforeUnmount(() => {
  observer?.disconnect()
  cancelAnimationFrame(frame)
})
</script>
<template>
  <svg v-if="map" width="0" height="0" class="filter-defs" aria-hidden="true">
    <defs>
      <filter id="glass-optics" x="0%" y="0%" width="100%" height="100%" color-interpolation-filters="sRGB">
        <feImage :href="map" width="100%" height="100%" preserveAspectRatio="none" result="offsets" />
        <feDisplacementMap in="SourceGraphic" in2="offsets" scale="20" xChannelSelector="R" yChannelSelector="G" />
      </filter>
    </defs>
  </svg>
  <div class="bar-scrim" aria-hidden="true"></div>
  <nav ref="bar" class="floating-bar" :class="{ pressed, refract: !!map }" aria-label="主导航">
    <div ref="track" class="bar-track" @pointerdown="down" @pointermove="move" @pointerup="up"
         @pointercancel="up($event, true)" @lostpointercapture="up($event, true)">
      <button v-for="(tab, i) in tabs" :key="tab.id" :data-tab-target="tab.id" :class="{ active: highlight === i }"
              :aria-current="index === i ? 'page' : undefined" @click="!$event.detail && emit('select', i)">
        <Icon :name="tab.id" :size="23" />
        <span>{{ tab.label }}</span>
      </button>
      <span class="liquid-lens" aria-hidden="true"></span>
    </div>
  </nav>
</template>
