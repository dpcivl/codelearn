/// <reference types="vitest/config" />
import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

// Dev workflow (design doc week6-frontend-react.md §2-3-C): the Vite dev server (:5173)
// proxies REST calls to the Spring Boot dev server (:8080) so frontend code never needs
// an env-var-based API base URL (and can never accidentally leak one into the built JS
// bundle -- see the design doc's risk table). Production build is served BY Spring Boot
// itself (classpath:/static/), where relative paths resolve to the same origin with no
// proxy needed.
export default defineConfig({
  plugins: [react()],
  server: {
    proxy: {
      '/repositories': 'http://localhost:8080',
      '/reports': 'http://localhost:8080',
      '/health': 'http://localhost:8080',
    },
  },
  test: {
    environment: 'jsdom',
    globals: true,
    setupFiles: ['./src/test/setup.ts'],
  },
})
