const el = (id) => document.getElementById(id)
const token = location.pathname.split('/').pop()
const ua = navigator.userAgent
const ios =
  /iPhone|iPad|iPod/i.test(ua) || (navigator.platform === 'MacIntel' && navigator.maxTouchPoints > 1)
const android = /Android/i.test(ua)
const browserBlocked = /MicroMessenger|QQ\/|DingTalk|Weibo|; wv\)/i.test(ua)
const names = { ios: 'iOS', android: 'Android' }
const messages = {
  paused: '该平台已暂停分发',
  empty: '该平台暂时没有可下载版本',
  withdrawn: '此版本已下架',
  expired: '签名已过期，请联系管理员重新上传',
  missing: '文件暂时不可用，请联系管理员',
  enterprise: '该版本不开放下载',
}
function text(id, value) {
  el(id).textContent = value || ''
  el(id).hidden = !value
}
function show(option) {
  const title = option.name || '应用安装'
  text('name', title)
  document.title = title + ' · ' + el('brand').textContent
  const image = document.createElement('img')
  image.alt = ''
  image.onerror = () => {
    image.onerror = null
    image.src = '/mobile/logo.svg'
  }
  image.src = option.icon || '/mobile/logo.svg'
  el('icon').replaceChildren(image)
  text('notes', '')
  text('minimum', option.minimum
    ? '最低要求 · ' + (option.platform === 'ios' ? 'iOS ' : 'Android API ') + option.minimum : '')
  for (const button of el('options').children)
    button.setAttribute('aria-pressed', String(button.dataset.platform === option.platform))
  for (const id of ['meta', 'guide', 'message', 'install']) text(id, '')
  el('install').removeAttribute('href')
  el('changes').hidden = true
  if (!option.url || option.status !== 'ready') {
    text('message', messages[option.status] || '安装链接已失效')
    return
  }
  const apple = option.platform === 'ios'
  const size =
    option.bytes < 1048576
      ? (option.bytes / 1024).toFixed(1) + ' KB'
      : (option.bytes / 1048576).toFixed(1) + ' MB'
  text('meta', names[option.platform] + '  ' + option.version + ' (' + option.build + ')  ·  ' + size)
  el('changes').hidden = !option.notes
  text('notes', option.notes)
  if (browserBlocked || (apple && ios && (!/Safari\//.test(ua) || /CriOS|FxiOS|EdgiOS/.test(ua)))) {
    text('message', apple ? '请在 Safari 中打开此页面' : '请在系统浏览器中打开此页面')
    return
  }
  if ((apple && !ios) || (!apple && ios)) {
    text('message', apple ? '请用已登记的 iPhone 或 iPad 在 Safari 中打开' : '请在 Android 设备上打开')
    return
  }
  if (apple && !option.url.startsWith('https://')) {
    text('message', 'iOS 安装需要有效的 HTTPS 站点')
    return
  }
  el('install').href = apple
    ? 'itms-services://?action=download-manifest&url=' + encodeURIComponent(option.url)
    : option.url
  text('install', apple ? '安装到 iOS 设备' : '下载 Android 安装包')
  text(
    'guide',
    apple
      ? '仅限已登记的设备。确认安装后，请返回主屏幕查看进度。'
      : '下载后打开 APK，核对应用名称和来源，按系统提示完成安装。',
  )
}

async function load() {
  try {
    if (!/^[a-zA-Z0-9_-]{43}$/.test(token)) throw new Error()
    const response = await fetch('/share/' + token, { credentials: 'omit', cache: 'no-store' })
    const data = await response.json()
    if (!response.ok) {
      text('icon', '!')
      text('name', data.message || '链接不可用')
      text('message', '请联系管理员确认分发状态或索取新二维码。')
      return
    }
    if (data.fixed)
      for (const item of data.options) {
        const btn = document.createElement('button')
        btn.dataset.platform = item.platform
        btn.textContent = names[item.platform]
        btn.onclick = () => show(item)
        el('options').appendChild(btn)
      }
    const preferred = ios ? 'ios' : android ? 'android' : null
    const chosen =
      data.options.find((o) => o.platform === preferred) || data.options.find((o) => o.url) || data.options[0]
    show(chosen)
  } catch {
    text('icon', '!')
    text('name', '暂时无法打开此链接')
    text('message', '请检查网络或重新扫码。')
  }
}
// 站点名称加载失败时仍允许页面根据分享链接获取安装信息。
fetch('/site', { cache: 'no-store', credentials: 'omit' })
  .then((res) => res.ok ? res.json() : null)
  .then((site) => {
    if (site?.name) {
      text('brand', site.name)
      document.title = el('name').textContent + ' · ' + site.name
    }
  })
  .catch(() => text('brand', '分发台'))
load()
window.addEventListener('pageshow', (event) => {
  if (event.persisted) location.reload()
})
