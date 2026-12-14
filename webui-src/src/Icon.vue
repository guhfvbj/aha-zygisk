<script>
const paths = {
  status: 'M3 6a3 3 0 0 1 3-3h4v7H3z M14 3h4a3 3 0 0 1 3 3v4h-7z M3 14h7v7H6a3 3 0 0 1-3-3z M14 14h7v4a3 3 0 0 1-3 3h-4z',
  scope: 'M9 3H6a3 3 0 0 0-3 3v3m12-6h3a3 3 0 0 1 3 3v3M3 15v3a3 3 0 0 0 3 3h3m12-6v3a3 3 0 0 1-3 3h-3 M16 12a4 4 0 1 1-8 0 4 4 0 0 1 8 0Z',
  captures: 'M3 11v2 M7.5 6v12 M12 2.5v19 M16.5 8v8 M21 10v4',
  tools: 'M8 7V5a2 2 0 0 1 2-2h4a2 2 0 0 1 2 2v2 M5 7h14q3 0 3 3v7q0 3-3 3H5q-3 0-3-3v-7q0-3 3-3Z M2 12q10 3 20 0 M12 12v3',
  terminal: 'M5.5 4h13Q22 4 22 7.5v9q0 3.5-3.5 3.5h-13Q2 20 2 16.5v-9Q2 4 5.5 4Z M6.7 9l3 3-3 3m6.3 0h4',
  refresh: 'M20.4 10a8.5 8.5 0 1 0-1 6.5M20.5 4.5V10H15',
  monitor: 'M5 4h14q2 0 2 2v9q0 2-2 2H5q-2 0-2-2V6q0-2 2-2Z M12 17v4m-4 0h8',
  chip: 'M7 5h10q2 0 2 2v10q0 2-2 2H7q-2 0-2-2V7q0-2 2-2Z M9 9h6v6H9Z M9 2v3m6-3v3m-6 14v3m6-3v3M2 9h3m-3 6h3m14-6h3m-3 6h3',
  shield: 'M12 2 3.8 5.4v5.2q0 7.3 8.2 11 8.2-3.7 8.2-11V5.4Z M8.5 11.8l2.5 2.5 4.8-5',
  pulse: 'M2 12h5l3.5-9 4 18 3.5-9h4',
  box: 'M12 2 3 7v10l9 5 9-5V7Z M3 7l9 5 9-5m-9 5v10M7.5 4.5l9 5',
  copy: 'M9 8h10q2 0 2 2v10q0 2-2 2H9q-2 0-2-2V10q0-2 2-2Z M3 15V5q0-3 3-3h9',
  trash: 'M3 6h18M9 6V3h6v3M5 6l1 13q.2 2 2 2h8q1.8 0 2-2l1-13M10 10v7m4-7v7',
  folder: 'M3 18V6q0-2 2-2h5l2 3h7q2 0 2 2v9q0 2-2 2H5q-2 0-2-2Z M3 10h18',
  expand: 'M7 8l5-5 5 5M7 16l5 5 5-5',
  collapse: 'M7 4l5 5 5-5M7 20l5-5 5 5',
  down: 'M6 9l6 6 6-6',
  next: 'M9 6l6 6-6 6',
  close: 'M6 6l12 12M18 6 6 18',
  check: 'M4 12l5 5L20 6',
  export: 'M12 15V3m-5 5 5-5 5 5M4 13v5q0 2 2 2h12q2 0 2-2v-5',
  list: 'M8 5h13M8 12h13M8 19h13M3 5h.2M3 12h.2M3 19h.2',
  bag: 'M5 7h14l1 12q0 2-2 2H6q-2 0-2-2Z M9 10V6a3 3 0 0 1 6 0v4',
  book: 'M12 6Q7 3 2 5v14q5-2 10 1 5-3 10-1V5q-5-2-10 1v14',
  music: 'M8 17V6l12-3v12 M8 17a3 3 0 1 1-6 0 3 3 0 0 1 6 0 M20 15a3 3 0 1 1-6 0 3 3 0 0 1 6 0',
  sun: 'M17 12a5 5 0 1 1-10 0 5 5 0 0 1 10 0 M12 2v2m0 16v2M2 12h2m16 0h2M5 5l1 1m12 12 1 1M5 19l1-1M18 6l1-1',
}
</script>
<script setup>
defineProps({ name: String, size: { type: Number, default: 20 } })
</script>
<template>
  <svg :width="size" :height="size" viewBox="0 0 24 24" fill="none" stroke="currentColor"
       stroke-width="1.85" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
    <path :d="paths[name]" />
  </svg>
</template>
