import test from 'node:test'
import assert from 'node:assert/strict'
import { defaults, parseAppearance, badgeText } from '../src/appearance.js'

test('appearance survives a round trip without inheriting foreign keys', () => {
  const icon = 'data:image/png;base64,iVBORw0KGgo='
  const choices = { ...defaults, theme: 2, floating: false, blur: false, icons: { scope: icon } }
  const result = parseAppearance(JSON.stringify({ ...choices, command: 'unknown' }))
  assert.deepEqual(result, choices)
  assert.notEqual(result.icons, defaults.icons)
})

test('malformed preferences fall back without breaking navigation', () => {
  for (const bad of [null, undefined, '', '{', '[]', '"oops"', 'false']) {
    assert.deepEqual(parseAppearance(bad), defaults)
  }
  const invalid = parseAppearance(JSON.stringify({
    theme: 4, floating: 0, glass: 'false', labels: null,
    radius: -3, dispersion: 185, opacity: 0, shine: 31.7, refraction: '10px',
  }))
  assert.deepEqual(invalid, { ...defaults, radius: 1, dispersion: 100, opacity: 10, shine: 32 })
})

test('icons only accept bounded local PNGs in the four known slots', () => {
  const icons = {
    scope: 'file:///demo.png', tools: 'data:image/svg+xml;base64,AAAA',
    status: 'data:image/png;base64,' + 'a'.repeat(65536),
    captures: 'data:image/png;base64,not valid',
    unknown: 'data:image/png;base64,AAAA',
  }
  assert.deepEqual(parseAppearance(JSON.stringify({ icons })).icons, {})
})

test('navigation badges stay compact and omit missing and empty values', () => {
  assert.deepEqual([undefined, null, 0, 1, 99, 100].map(badgeText), ['', '', '', '1', '99', '99+'])
})
