// Only visual preferences are saved. Ignore keys or values from incompatible versions.
export const defaults = Object.freeze({
  theme: 0, floating: true, glass: true, blur: true, progressive: true,
  badges: false, labels: true, motion: true,
  radius: 14, opacity: 46, refraction: 70, dispersion: 45, shine: 80,
  icons: Object.freeze({}),
})

export const sliders = [
  { key: 'radius', label: '模糊半径', min: 1, max: 32, unit: 'px' },
  { key: 'opacity', label: '玻璃不透明度', min: 10, max: 100 },
  { key: 'refraction', label: '边缘折射' },
  { key: 'dispersion', label: '色散' },
  { key: 'shine', label: '高光强度' },
]

export function parseAppearance(json) {
  let data
  try { data = JSON.parse(json) } catch { data = null }
  const result = { ...defaults, icons: {} }
  if (!data || typeof data !== 'object') return result
  for (const [key, value] of Object.entries(defaults)) {
    if (typeof value === 'boolean' && typeof data[key] === 'boolean') result[key] = data[key]
  }
  if ([0, 1, 2].includes(data.theme)) result.theme = data.theme
  for (const { key, min = 0, max = 100 } of sliders) {
    if (Number.isFinite(data[key])) result[key] = Math.max(min, Math.min(max, Math.round(data[key])))
  }
  for (const id of ['status', 'scope', 'captures', 'tools']) {
    const url = data.icons?.[id]
    if (typeof url === 'string' && url.length < 65536 && /^data:image\/png;base64,[A-Za-z0-9+/]+=*$/.test(url)) {
      result.icons[id] = url
    }
  }
  return result
}

export function badgeText(count) {
  if (!(count > 0)) return ''
  return count > 99 ? '99+' : String(count)
}
