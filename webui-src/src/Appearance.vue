<script setup>
import { computed, ref, watch } from 'vue'
import { parseAppearance, sliders } from './appearance.js'
import { useAppearance } from './useAppearance.js'
import Overlay from './Overlay.vue'
import FloatingBar from './FloatingBar.vue'
import Segments from './Segments.vue'
import Switch from './Switch.vue'
import Icon from './Icon.vue'
import Ribbon from './Ribbon.vue'

const open = defineModel({ type: Boolean })
const props = defineProps({ tabs: Array, index: Number, badges: Object })
const { prefs, temporary, flush } = useAppearance()
const sampleIndex = ref(0)
const picker = ref(null)
const message = ref('')
const supportsBlur = CSS.supports('backdrop-filter', 'blur(1px)') || CSS.supports('-webkit-backdrop-filter', 'blur(1px)')
const supportsLens = !!window.ResizeObserver && CSS.supports('backdrop-filter', 'url(#glass-optics)')
const liquid = computed(() => prefs.floating && prefs.glass)
const switches = computed(() => [
  { key: 'floating', label: '悬浮底栏', icon: 'float' },
  { key: 'glass', label: '液态玻璃', icon: 'drop', disabled: !prefs.floating, hint: prefs.floating ? '' : '开启悬浮底栏后可用' },
  { key: 'blur', label: '背景模糊', icon: 'blur', hint: '柔化顶栏和底栏背后的内容', disabled: !supportsBlur },
  { key: 'progressive', label: '渐进式背景模糊', icon: 'layers', disabled: !prefs.blur || !supportsBlur },
  { key: 'motion', label: '界面动效', icon: 'motion', hint: '跟手拉伸、回弹和页面过渡' },
  { key: 'badges', label: '导航栏角标', icon: 'badge', hint: '显示白名单条数和工具数量' },
  { key: 'labels', label: '显示底栏文字', icon: 'type' },
])
function disabled(key) {
  if (key === 'radius') return !prefs.blur || !supportsBlur
  if (key === 'refraction' || key === 'dispersion') {
    return !liquid.value || !supportsLens || (key === 'dispersion' && !prefs.refraction)
  }
  return !liquid.value
}
watch(open, visible => {
  if (visible) {
    sampleIndex.value = props.index
    message.value = ''
  } else flush()
})

let slot, revision = 0
function choose(id) {
  slot = id
  picker.value.click()
}
async function loadIcon(event) {
  const file = event.target.files?.[0]
  if (!file) return
  const request = ++revision
  const id = slot
  event.target.value = ''
  if (!['image/png', 'image/jpeg', 'image/webp'].includes(file.type) || file.size > 4 * 1024 * 1024) {
    message.value = '请选择 4 MB 以内的 PNG、JPG 或 WebP 图片'
    return
  }
  const url = URL.createObjectURL(file)
  try {
    const img = new Image()
    img.src = url
    await img.decode()
    if (request !== revision) return
    const canvas = document.createElement('canvas')
    canvas.width = canvas.height = 88
    const w = img.naturalWidth, h = img.naturalHeight
    const scale = 88 / Math.max(w, h)
    canvas.getContext('2d').drawImage(img, (88 - w * scale) / 2, (88 - h * scale) / 2, w * scale, h * scale)
    prefs.icons[id] = canvas.toDataURL('image/png')
    message.value = ''
  } catch { message.value = '图片读取失败，请换一张图片' }
  finally { URL.revokeObjectURL(url) }
}
function reset() {
  revision++
  // Keep personalized icons. Each one has a separate restore action.
  Object.assign(prefs, { ...parseAppearance(), icons: prefs.icons })
  message.value = '已恢复默认外观，保留自定义图标'
}
</script>
<template>
  <Overlay v-model="open" sheet title="外观与导航" appearance>
    <div class="row detail-title">
      <h2 class="grow">外观与导航</h2>
      <button class="button text-action" @click="open = false">完成</button>
    </div>
    <div class="sample-stage">
      <Ribbon />
      <FloatingBar sample :tabs="tabs" :index="sampleIndex" :badges="badges" @select="sampleIndex = $event" />
    </div>
    <div class="details preferences">
      <div v-if="temporary" class="error" role="status">本地存储不可用，设置仅在本次打开期间生效。</div>
      <div v-if="!supportsBlur || !supportsLens" class="sub">
        {{ supportsBlur ? '当前内核不支持折射，已使用高光与阴影。' : '当前内核不支持背景模糊，已使用实色底栏。' }}
      </div>
      <h3>主题</h3>
      <Segments v-model="prefs.theme" :tabs="['跟随系统', '浅色', '深色']" aria-label="主题" />
      <h3>底栏与导航</h3>
      <div class="card list">
        <div v-for="option in switches" :key="option.key" class="row item pref" :class="{ unavailable: option.disabled }">
          <Icon :name="option.icon" />
          <label class="grow" :for="'pref-' + option.key"
                 @click.prevent="!option.disabled && (prefs[option.key] = !prefs[option.key])">
            {{ option.label }}
            <span v-if="option.hint" class="sub">{{ option.hint }}</span>
          </label>
          <Switch :id="'pref-' + option.key" v-model="prefs[option.key]" :aria-label="option.label" :disabled="option.disabled" />
        </div>
      </div>
      <h3>玻璃参数</h3>
      <div class="card list optics">
        <label v-for="item in sliders" :key="item.key" :class="{ unavailable: disabled(item.key) }">
          <span class="row">{{ item.label }}<output>{{ prefs[item.key] }}{{ item.unit || '%' }}</output></span>
          <input v-model.number="prefs[item.key]" type="range" :aria-label="item.label"
                 :min="item.min ?? 0" :max="item.max ?? 100" :disabled="disabled(item.key)"
                 :style="{ '--progress': (prefs[item.key] - (item.min || 0)) / ((item.max || 100) - (item.min || 0)) * 100 + '%' }">
        </label>
      </div>
      <h3>自定义底栏图标</h3>
      <div class="card icon-choices">
        <input ref="picker" type="file" hidden accept="image/png,image/jpeg,image/webp" @change="loadIcon">
        <div v-for="tab in tabs" :key="tab.id">
          <button :aria-label="'选择' + tab.label + '图标'" @click="choose(tab.id)">
            <img v-if="prefs.icons[tab.id]" :src="prefs.icons[tab.id]" alt="">
            <Icon v-else :name="tab.id" :size="24" />
            {{ tab.label }}
          </button>
          <button v-if="prefs.icons[tab.id]" class="accent" :aria-label="'恢复' + tab.label + '图标'"
                  @click="delete prefs.icons[tab.id]">恢复</button>
        </div>
      </div>
      <p v-if="message" role="status">{{ message }}</p>
      <button class="button reset" @click="reset"><Icon name="restart" :size="16" />恢复默认外观</button>
    </div>
  </Overlay>
</template>
