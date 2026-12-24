<script>
const paths = {
  adjust: 'M3 7h3m5 0h10M3 17h10m5 0h3M11 7a2.5 2.5 0 1 1-5 0 2.5 2.5 0 0 1 5 0ZM18 17a2.5 2.5 0 1 1-5 0 2.5 2.5 0 0 1 5 0Z',
  float: 'M3 15V6q0-3 3-3h12q3 0 3 3v9 M7 14h10a3 3 0 0 1 0 6H7a3 3 0 0 1 0-6Z',
  drop: 'M12 2C10 5 4.5 10 4.5 14a7.5 7.5 0 0 0 15 0C19.5 10 14 5 12 2Z M8.5 14a4 4 0 0 0 3.5 4',
  blur: 'M12 3a9 9 0 0 0 0 18ZM16 4h.1m3 3h.1m-3 2h.1m4 3h.1m-4 2h.1m3 3h.1m-3 3h.1',
  layers: 'm2 7 10-5 10 5-10 5L2 7Zm0 5 10 5 10-5M2 17l10 5 10-5',
  badge: 'M21 12v4q0 5-5 5H8q-5 0-5-5V8q0-5 5-5h4m9 3a3 3 0 1 1-6 0 3 3 0 0 1 6 0Z',
  type: 'M4 7V4h16v3M12 4v16m-4 0h8',
  motion: 'M10 5h7a5 5 0 0 1 0 10h-3a3 3 0 1 0 0 6M3 10h12M5 15h2',
  bag: 'M5 7h14l1 11q0 3-3 3H7q-3 0-3-3L5 7Zm4 2V6a3 3 0 1 1 6 0v3M9 13a3 3 0 0 0 6 0',
  book: 'M12 6Q8 3 2 5v14q6-2 10 1 4-3 10-1V5q-6-2-10 1v14',
  note: 'M9 17.5V6l11-2v11M9 17.5a3 2.7 0 1 1-6 0 3 2.7 0 0 1 6 0ZM20 15a3 2.7 0 1 1-6 0 3 2.7 0 0 1 6 0Z',
  cloud: 'M7 18a5 5 0 1 1 0-10 6 6 0 0 1 11 2 4 4 0 0 1 0 8Z',
  map: 'M12 22s8-7 8-12a8 8 0 0 0-16 0c0 5 8 12 8 12ZM15 10a3 3 0 1 1-6 0 3 3 0 0 1 6 0Z',
  pen: 'M14 6l4 4M4 20l5-1L21 7l-4-4L5 15Z',
  status: 'M3 6a3 3 0 0 1 3-3h4v7H3z M14 3h4a3 3 0 0 1 3 3v4h-7z M3 14h7v7H6a3 3 0 0 1-3-3z M14 14h7v4a3 3 0 0 1-3 3h-4z',
  scope: 'M9 3H6a3 3 0 0 0-3 3v3m12-6h3a3 3 0 0 1 3 3v3M3 15v3a3 3 0 0 0 3 3h3m12-6v3a3 3 0 0 1-3 3h-3 M16 12a4 4 0 1 1-8 0 4 4 0 0 1 8 0Z',
  captures: 'M3 11v2 M7.5 6v12 M12 2.5v19 M16.5 8v8 M21 10v4',
  tools: 'M8 7V5a2 2 0 0 1 2-2h4a2 2 0 0 1 2 2v2 M5 7h14q3 0 3 3v7q0 3-3 3H5q-3 0-3-3v-7q0-3 3-3Z M2 12q10 3 20 0 M12 12v3',
  terminal: 'M5.5 4h13Q22 4 22 7.5v9q0 3.5-3.5 3.5h-13Q2 20 2 16.5v-9Q2 4 5.5 4Z M6.7 9l3 3-3 3m6.3 0h4',
  search: 'M17 10a7 7 0 1 1-14 0 7 7 0 0 1 14 0Zm-2 5 6 6',
  restart: 'M4 5v5h5 M4.5 10a8 8 0 1 1 1 7',
  refresh: 'M20.4 10a8.5 8.5 0 1 0-1 6.5M20.5 4.5V10H15',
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
}
</script>
<script setup>
defineProps({ name: String, size: { type: Number, default: 20 } })
</script>
<template>
  <svg :width="size" :height="size" viewBox="0 0 24 24" fill="none" stroke="currentColor"
       stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
    <path :d="paths[name]" />
  </svg>
</template>
