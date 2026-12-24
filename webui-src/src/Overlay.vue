<script setup>
import { ref, watch, nextTick } from 'vue'

const open = defineModel({ type: Boolean })
defineProps({ title: String, sheet: Boolean, appearance: Boolean })
const panel = ref(null)
const offset = ref(0)
const dragging = ref(false)
let lastFocus, startY, startTime

watch(open, async visible => {
  if (!visible) {
    await nextTick()
    lastFocus?.focus({ preventScroll: true })
    return
  }
  lastFocus = document.activeElement
  offset.value = 0
  await nextTick()
  panel.value?.focus({ preventScroll: true })
})
function cycle(event) {
  const elements = [...panel.value.querySelectorAll('button, input, textarea, select, summary, [tabindex]')]
    .filter(el => !el.disabled && el.tabIndex >= 0 && el.getClientRects().length)
  const first = elements[0]
  const last = elements[elements.length - 1]
  if (event.shiftKey && (event.target === first || event.target === panel.value)) {
    event.preventDefault()
    last?.focus()
  } else if (!event.shiftKey && event.target === last) {
    event.preventDefault()
    first?.focus()
  }
}
function begin(event) {
  if (!event.isPrimary || event.button !== 0) return
  event.currentTarget.setPointerCapture(event.pointerId)
  dragging.value = true
  startY = event.clientY
  startTime = event.timeStamp
}
function move(event) {
  if (dragging.value && event.isPrimary) offset.value = Math.max(0, event.clientY - startY)
}
function end(event) {
  if (!dragging.value || !event.isPrimary) return
  const velocity = offset.value / Math.max(1, event.timeStamp - startTime)
  if (event.type === 'pointerup' && (offset.value > 100 || (offset.value > 28 && velocity > .48))) {
    open.value = false
  } else {
    offset.value = 0
  }
  dragging.value = false
}
</script>
<template>
  <Teleport to="body">
    <Transition name="overlay">
      <div v-if="open" class="overlay" :class="{ sheet, dragging, appearance }" @click.self="open = false"
           @keydown.esc.prevent="open = false" @keydown.tab="cycle">
        <div ref="panel" class="panel" :style="{ '--drag-y': offset + 'px' }" role="dialog"
             :aria-label="title" aria-modal="true" tabindex="-1">
          <div v-if="sheet" class="grip" @pointerdown="begin" @pointermove="move"
               @pointerup="end" @pointercancel="end"></div>
          <slot />
        </div>
      </div>
    </Transition>
  </Teleport>
</template>
