<script setup>
import { ref } from 'vue'
import Icon from './Icon.vue'

const query = defineModel({ type: String })
defineProps({ label: String })
const field = ref(null)
</script>
<template>
  <div class="search row">
    <Icon name="search" :size="20" />
    <input ref="field" v-model="query" type="search" :placeholder="label" :aria-label="label"
           autocomplete="off" spellcheck="false" autocapitalize="off" enterkeyhint="search" />
    <button v-if="query" class="icon-button" aria-label="清除搜索" @click="query = ''; field.focus()">
      <Icon name="close" :size="17" />
    </button>
  </div>
</template>
