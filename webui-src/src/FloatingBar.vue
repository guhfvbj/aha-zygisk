<script setup>
import { onBeforeUnmount, ref, watch } from 'vue'
import { reduced } from './motion.js'
import Icon from './Icon.vue'

const props = defineProps({ tabs: Array, index: Number })
const emit = defineEmits(['select'])
const bar = ref(null)
const track = ref(null)
const pressed = ref(false)
const highlight = ref(props.index)
const clamp = n => Math.max(0, Math.min(3, n))

// Lens position in tab widths, shell deflection in pixels and lift in scale units.
const lens = { x: props.index, v: 0, target: props.index }
const shell = { x: 0, v: 0, target: 0 }
const lift = { x: 0, v: 0, target: 0 }
let pointer, startX, bounds, frame, lastTime

function step(spring, dt, stiffness, damping) {
  spring.v += ((spring.target - spring.x) * stiffness - spring.v * damping) * dt
  spring.x += spring.v * dt
  if (reduced.value || (Math.abs(spring.x - spring.target) < .0005 && Math.abs(spring.v) < .005)) {
    spring.x = spring.target
    spring.v = 0
  }
}

function animate(now) {
  // Substep slow frames to keep the spring stable on busy WebViews.
  const elapsed = Math.min((now - lastTime) / 1000, .04)
  const steps = Math.max(1, Math.ceil(elapsed * 120))
  for (let i = 0; i < steps; i++) {
    step(lens, elapsed / steps, pressed.value ? 1250 : 520, pressed.value ? 62 : 37)
    step(shell, elapsed / steps, 440, 31)
    step(lift, elapsed / steps, 580, 36)
  }
  const stretch = Math.min(Math.abs(lens.v) * .006, .115)
  const style = bar.value.style
  style.setProperty('--x', lens.x * 100 + '%')
  style.setProperty('--shine', (lens.x + .5) * 25 + '%')
  style.setProperty('--nudge', shell.x + 'px')
  style.setProperty('--sx', 1 + lift.x + stretch)
  style.setProperty('--sy', 1 + lift.x - stretch * .56)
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
  lift.target = reduced.value ? 0 : .085
  highlight.value = lens.target = Math.round(position(startX))
  start()
}
function move(event) {
  if (pointer !== event.pointerId) return
  const dx = event.clientX - startX
  if (Math.abs(dx) < 3 && !shell.target) return
  lens.target = position(event.clientX)
  highlight.value = Math.round(lens.target)
  shell.target = reduced.value ? 0 : 3.8 * Math.tanh(dx / 65)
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
onBeforeUnmount(() => cancelAnimationFrame(frame))
</script>
<template>
  <div class="bar-scrim" aria-hidden="true"></div>
  <nav ref="bar" class="floating-bar" :class="{ pressed }" aria-label="主导航">
    <div ref="track" class="bar-track" @pointerdown="down" @pointermove="move" @pointerup="up"
         @pointercancel="up($event, true)" @lostpointercapture="up($event, true)">
      <span class="liquid-lens" aria-hidden="true"></span>
      <button v-for="(tab, i) in tabs" :key="tab.id" :data-tab-target="tab.id" :class="{ active: highlight === i }"
              :aria-current="index === i ? 'page' : undefined" @click="!$event.detail && emit('select', i)">
        <Icon :name="tab.id" :size="23" />
        <span>{{ tab.label }}</span>
      </button>
    </div>
  </nav>
</template>
