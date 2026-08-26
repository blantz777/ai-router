import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

export default defineConfig({
  plugins: [react()],
  base: '/chat/',
  server: {
    port: 5173,
    host: true,
    proxy: { '/api': 'http://localhost:8080' },
  },
  build: {
    outDir: '../../resources/static/chat',
    emptyOutDir: true,
  },
});
