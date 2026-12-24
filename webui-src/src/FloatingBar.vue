<script setup>
import { computed, onMounted, onBeforeUnmount, ref, watch } from 'vue'
import GlassFilter from './GlassFilter.vue'
import { badgeText } from './appearance.js'
import { useAppearance } from './useAppearance.js'
import Icon from './Icon.vue'

const props = defineProps({ tabs: Array, index: Number, badges: Object, sample: Boolean })
const emit = defineEmits(['select'])
const bar = ref(null)
const track = ref(null)
const pressed = ref(false)
const highlight = ref(props.index)
const { prefs } = useAppearance()
const width = ref(0)
const glass = computed(() => prefs.floating && prefs.glass)
const refract = computed(() => glass.value && width.value >= 224 && prefs.refraction > 0)
const id = props.sample ? 'sample-optics' : 'glass-optics'
const motion = matchMedia('(prefers-reduced-motion: reduce)')
const still = () => !prefs.motion || motion.matches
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
  if (still() || (Math.abs(s.x - s.target) < .0005 && Math.abs(s.v) < .005)) {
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
  const stretch = glass.value ? Math.min(Math.abs(lens.v) * .008, .14) : 0
  const style = bar.value.style
  style.setProperty('--x', lens.x * 100 + '%')
  style.setProperty('--shine', (lens.x + .5) * 25 + '%')
  style.setProperty('--nudge', shell.x + 'px')
  style.setProperty('--press', lift.x)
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
  if (!still() && glass.value) {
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
  shell.target = still() || !glass.value ? 0 : 5.5 * Math.tanh(dx / 62)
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
  lastTime = performance.now()
  animate(lastTime)
  if (!window.ResizeObserver || !CSS.supports('backdrop-filter', 'url(#glass-optics)')) return
  observer = new ResizeObserver(([entry]) => {
    width.value = Math.round(entry.contentRect.width)
  })
  observer.observe(track.value)
})
onBeforeUnmount(() => {
  observer?.disconnect()
  cancelAnimationFrame(frame)
})
</script>
<template>
  <svg v-if="refract" width="0" height="0" class="filter-defs" aria-hidden="true">
    <defs>
      <GlassFilter :id="id + '-base'" :width="width + 8" :height="64" :strength="prefs.refraction * .21" />
      <GlassFilter :id="id" :width="Math.round(width / 4)" :height="56" :strength="prefs.refraction * .32"
                   :dispersion="prefs.dispersion" />
    </defs>
  </svg>
  <div v-if="!sample" class="bar-scrim" aria-hidden="true"></div>
  <nav ref="bar" class="floating-bar" :class="{ pressed, refract, glass, sample, flat: !prefs.floating }"
       :aria-label="sample ? '底栏预览' : '主导航'">
    <div ref="track" class="bar-track" @pointerdown="down" @pointermove="move" @pointerup="up"
         @pointercancel="up($event, true)" @lostpointercapture="up($event, true)">
      <button v-for="(tab, i) in tabs" :key="tab.id" :data-tab-target="sample ? undefined : tab.id"
              :aria-label="tab.label" :class="{ active: highlight === i }"
              :aria-current="index === i ? 'page' : undefined" @click="!$event.detail && emit('select', i)">
        <span class="nav-icon">
          <img v-if="prefs.icons[tab.id]" :src="prefs.icons[tab.id]" alt="">
          <Icon v-else :name="tab.id" :size="23" />
          <b v-if="prefs.badges && badgeText(badges?.[tab.id])" class="nav-count">{{ badgeText(badges[tab.id]) }}</b>
        </span>
        <span v-if="prefs.labels">{{ tab.label }}</span>
      </button>
      <span class="liquid-lens" aria-hidden="true"></span>
    </div>
  </nav>
</template>
