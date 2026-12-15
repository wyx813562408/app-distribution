import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

export default defineConfig({
  plugins: [vue({ template: { transformAssetUrls: false } })],
  server: {
    host: '127.0.0.1',
    proxy: Object.fromEntries(
      ['/api', '/site', '/s/', '/share', '/mobile'].map((path) => [path, process.env.DIST_DEV_PROXY || 'http://127.0.0.1:8081']),
    ),
  },
})
