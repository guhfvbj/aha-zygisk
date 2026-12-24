import { inject, onBeforeUnmount, provide, reactive, ref, watch, watchEffect } from 'vue'
import { parseAppearance } from './appearance.js'

const key = 'aha.console.appearance.v1'
export const useAppearance = () => inject(key)

export function provideAppearance() {
  let stored
  const temporary = ref(false)
  try { stored = localStorage.getItem(key) } catch { temporary.value = true }
  const prefs = reactive(parseAppearance(stored))
  const scheme = matchMedia('(prefers-color-scheme: dark)')
  const dark = ref(scheme.matches)
  const changed = () => { dark.value = scheme.matches }
  scheme.addEventListener('change', changed)
  watchEffect(() => {
    const body = document.body
    const night = prefs.theme === 0 ? dark.value : prefs.theme === 2
    body.dataset.theme = night ? 'dark' : 'light'
    document.documentElement.style.colorScheme = body.dataset.theme
    body.classList.toggle('blur-on', prefs.blur)
    body.classList.toggle('progressive', prefs.blur && prefs.progressive)
    body.classList.toggle('no-motion', !prefs.motion)
    body.classList.toggle('docked', !prefs.floating)
    body.style.setProperty('--fog', prefs.radius + 'px')
    body.style.setProperty('--opacity', prefs.opacity / 100)
    body.style.setProperty('--shine-power', prefs.shine / 100)
  })

  // One write after the user finishes moving a slider, even when the view closes.
  let timer
  function save() {
    clearTimeout(timer)
    timer = undefined
    try {
      localStorage.setItem(key, JSON.stringify(prefs))
      temporary.value = false
    } catch { temporary.value = true }
  }
  watch(prefs, () => {
    clearTimeout(timer)
    timer = setTimeout(save, 160)
  }, { flush: 'sync' })
  const flush = () => { if (timer !== undefined) save() }
  window.addEventListener('pagehide', flush)
  onBeforeUnmount(() => {
    flush()
    window.removeEventListener('pagehide', flush)
    scheme.removeEventListener('change', changed)
  })
  provide(key, { prefs, temporary, flush })
}
