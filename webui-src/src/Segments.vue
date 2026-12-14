<script setup>
const index = defineModel({ type: Number, required: true })
const props = defineProps({ tabs: Array, heading: Boolean, disabled: Boolean })

function step(event, delta) {
  index.value = (index.value + delta + props.tabs.length) % props.tabs.length
  event.currentTarget.querySelectorAll('button')[index.value].focus()
}
</script>
<template>
  <div role="tablist" :class="heading ? 'view-tabs' : 'segments'"
       :style="{ '--count': tabs.length, '--index': index }"
       @keydown.left.prevent="step($event, -1)" @keydown.right.prevent="step($event, 1)">
    <button v-for="(tab, i) in tabs" :key="tab" role="tab" type="button" :disabled="disabled"
            :tabindex="index === i ? 0 : -1" :aria-selected="index === i" @click="index = i">
      {{ tab }}
    </button>
  </div>
</template>
