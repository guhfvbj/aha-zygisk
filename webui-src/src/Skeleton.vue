<script setup>
defineProps({ count: { type: Number, default: 3 }, kind: { type: String, default: 'row' } })
</script>
<template>
  <div class="skeleton" :class="'sk-' + kind" role="status" aria-label="加载中">
    <div v-for="i in count" :key="i" class="sk-line row">
      <i></i>
      <div class="grow"><b></b><b></b></div>
      <i></i>
    </div>
  </div>
</template>
