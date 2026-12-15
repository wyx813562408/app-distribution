import { createApp } from 'vue'
import 'element-plus/dist/index.css'
import 'element-plus/theme-chalk/dark/css-vars.css'
import './style.css'
import App from './App.vue'

const mode = matchMedia('(prefers-color-scheme: dark)')
const update = () => document.documentElement.classList.toggle('dark', mode.matches)
mode.addEventListener('change', update)
update()
createApp(App).mount('#app')
