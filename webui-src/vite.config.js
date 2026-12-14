import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// Keep public/index.html verbatim so file:// WebViews never need a module loader.
export default defineConfig({
  define: { __VUE_OPTIONS_API__: false },
  plugins: [
    vue(),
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
