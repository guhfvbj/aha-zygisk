// The SVG displacement channels encode a source pixel offset from the capsule.
// Keep the middle nearly flat for text. Bend the last few pixels toward the rim.
export function refractionMap(width, height) {
  const canvas = document.createElement('canvas')
  canvas.width = width
  canvas.height = height
  const ctx = canvas.getContext('2d')
  if (!ctx) return ''
  const map = ctx.createImageData(width, height)
  const r = height / 2
  const straight = Math.max(0, width / 2 - r)
  const zoom = Math.min(.83, 70 / width)
  for (let y = 0; y < height; y++) {
    const dy = y + .5 - r
    for (let x = 0; x < width; x++) {
      const dx = x + .5 - width / 2
      const nx = dx - Math.max(-straight, Math.min(dx, straight))
      const distance = Math.hypot(nx, dy)
      const edge = Math.min(1, Math.max(0, (distance - r + 12) / 12))
      const bend = Math.sin(edge * Math.PI * .83) ** 2
      const offset = 4 * (y * width + x)
      // At scale=20 the center magnifies by ~1.07 and the shoulders by ~1.24.
      map.data[offset] = 127.5 - zoom * dx - 65 * bend * nx / r
      map.data[offset + 1] = 127.5 - zoom * dy - 65 * bend * dy / r
      map.data[offset + 3] = 255
    }
  }
  ctx.putImageData(map, 0, 0)
  return canvas.toDataURL()
}
