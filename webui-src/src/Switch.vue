<script setup>
import { ref } from 'vue'

const checked = defineModel({ type: Boolean, required: true })
defineProps({ disabled: Boolean })
const drag = ref(null)
let start, pointer

function press(event) {
  if (!event.isPrimary || event.button !== 0) return
  pointer = event.pointerId
  event.currentTarget.setPointerCapture(pointer)
  start = event.clientX
  drag.value = null
}
function move(event) {
  if (pointer !== event.pointerId) return
  const dx = event.clientX - start
  if (Math.abs(dx) > 4 || drag.value !== null) {
    drag.value = Math.max(0, Math.min(1, Number(checked.value) + dx / 20))
  }
}
function cancel() {
  pointer = null
  drag.value = null
}
function release(event) {
  if (event.pointerId !== pointer) return
  checked.value = drag.value === null ? !checked.value : drag.value >= .5
  cancel()
}
</script>
<template>
  <button type="button" class="switch" role="switch" :aria-checked="checked" :disabled="disabled"
          :class="{ dragging: drag !== null }" :style="{ '--thumb': drag ?? Number(checked) }"
          @pointerdown="press" @pointermove="move" @pointerup="release" @pointercancel="cancel"
          @lostpointercapture="cancel" @click="!$event.detail && (checked = !checked)">
    <span></span>
  </button>
</template>
