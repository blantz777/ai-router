import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

export default defineConfig({
  plugins: [react()],
  base: '/mealie/',
  server: {
    proxy: {
      '/mealie/api': 'http://localhost:8080'
    }
  },
  build: {
    outDir: '../../resources/static/mealie',
    emptyOutDir: true
  }
})
