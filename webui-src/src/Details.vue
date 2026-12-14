<script setup>
import { useSession } from './session.js'
import { pretty } from './model.js'
import Icon from './Icon.vue'
import Overlay from './Overlay.vue'

const open = defineModel({ type: Boolean })
defineProps({ title: String, subtitle: String, sections: Array, json: String })
const { copy } = useSession()
</script>
<template>
  <Overlay v-model="open" :title="title" sheet>
    <div class="row detail-title">
      <h2 class="grow">{{ title }}</h2>
      <button class="button text-action" @click="copy(json)">复制 JSON</button>
      <button class="icon-button" aria-label="关闭" @click="open = false"><Icon name="close" /></button>
    </div>
    <div class="details">
      <div v-if="subtitle" class="sub">{{ subtitle }}</div>
      <slot />
      <template v-for="[name, content] in sections" :key="name">
        <h3>{{ name }}</h3>
        <pre>{{ typeof content === 'string' ? content : pretty(content) }}</pre>
      </template>
    </div>
  </Overlay>
</template>
