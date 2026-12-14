<script setup>
defineProps({ path: String })
</script>
<template>
  <template v-for="(part, i) in path.split('/')" :key="i"><template v-if="i">/<wbr></template>{{ part }}</template>
</template>
