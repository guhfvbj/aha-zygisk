<script setup>
import { MiuixBottomSheet, MiuixIconButton, MiuixButton, MiuixSmallTitle } from 'miuix-vue'
import { useSession } from './session.js'
import { pretty } from './model.js'
import Icon from './Icon.vue'

const open = defineModel({ type: Boolean })
defineProps({ title: String, subtitle: String, sections: Array, json: String })
const { copy } = useSession()
</script>
<template>
  <MiuixBottomSheet v-model="open" :title="title">
    <template #start-action><MiuixIconButton aria-label="关闭" @click="open = false"><Icon name="close" /></MiuixIconButton></template>
    <template #end-action><MiuixButton class="tonal" @click="copy(json)">复制 JSON</MiuixButton></template>
    <div class="sub">{{ subtitle }}</div>
    <slot />
    <template v-for="[name, content] in sections" :key="name">
      <MiuixSmallTitle :text="name" />
      <pre>{{ typeof content === 'string' ? content : pretty(content) }}</pre>
    </template>
  </MiuixBottomSheet>
</template>
