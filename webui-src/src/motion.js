import { ref } from 'vue'
import { MotionGlobalConfig } from 'motion-v'

const query = matchMedia('(prefers-reduced-motion: reduce)')
export const reduced = ref(query.matches)
function sync() {
  reduced.value = query.matches
  MotionGlobalConfig.skipAnimations = reduced.value
}
sync()
query.addEventListener('change', sync)
