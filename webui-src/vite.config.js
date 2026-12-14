import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// Keep public/index.html verbatim so file:// WebViews never need a module loader.
export default defineConfig({
  define: { __VUE_OPTIONS_API__: false },
  plugins: [
    vue(),
    {
      // These Miuix components only need motion-v's domAnimation feature set.
      // Use the public LazyMotion entry to leave out layout projection and drag.
      name: 'miuix-motion',
      enforce: 'pre',
      resolveId(id, importer) {
        if (id === 'motion-v' && importer?.includes('/miuix-vue/')) return '\0miuix-motion'
      },
      load(id) {
        if (id === '\0miuix-motion') {
          return "export { M as Motion, AnimatePresence, animate, motionValue } from 'motion-v'"
        }
      },
    },
    {
      name: 'offline-vue-errors',
      renderChunk(code) {
        // Retain Vue's error code without the online documentation link.
        return code.replaceAll('https://vuejs.org/error-reference/#runtime-', 'Vue runtime error #')
      },
    },
  ],
  base: './',
  build: {
    outDir: '../zygisk-module/webroot',
    emptyOutDir: true,
    target: 'chrome87',
    cssCodeSplit: false,
    modulePreload: false,
    rollupOptions: {
      input: 'src/main.js',
      output: {
        format: 'iife',
        inlineDynamicImports: true,
        entryFileNames: 'app.js',
        assetFileNames: 'style.css',
      },
    },
  },
})
