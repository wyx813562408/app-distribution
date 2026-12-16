<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import {
  ElButton,
  ElDialog,
  ElInput,
  ElMessage,
  ElMessageBox,
  ElIcon,
  ElSelect,
  ElOption,
} from 'element-plus'
import {
  Plus,
  Search,
  Upload,
  Key,
  ArrowRight,
  Refresh,
  SwitchButton,
  Lock,
  User,
  CopyDocument,
  Menu,
} from '@element-plus/icons-vue'
import {
  request,
  date,
  copy,
  size,
  states,
  label,
  versionText,
  type Product,
  type Platform,
  type Channel,
  icon, minimum, signing,
  type Receipt,
  type Version,
} from './api'
import UploadPanel from './UploadPanel.vue'
import SettingsPanel from './SettingsPanel.vue'

const site = ref({ name: '分发台', maxVersions: 5 })
const signedIn = ref(false),
  checking = ref(true),
  busy = ref(false),
  drawer = ref(false)
const name = ref('admin'),
  password = ref(''),
  search = ref(''),
  selection = ref(''),
  error = ref('')
const initial = ref<string>(), merging = ref(false), source = ref('')
const settings = ref(''),
  upload = ref(false),
  pending = ref(0),
  enabled = ref(true)
const products = ref<Product[]>([]),
  platform = ref<Platform>('android')
const share = ref<{ name: string; link: string; token: string }>()
const chosen = ref<Version>(),
  replacing = ref<Version>(),
  replacement = ref('')
const selected = computed(() => products.value.find((p) => p.product.id === selection.value))
const channel = computed(() => selected.value?.channels.find((c) => c.track.platform === platform.value))
const results = computed(() =>
  products.value.filter((p) =>
    [p.product.name, ...p.channels.flatMap((c) => [c.track.identifier, c.versions[0]?.data.displayName])]
      .join(' ')
      .toLowerCase()
      .includes(search.value.toLowerCase().trim()),
  ),
)
const current = (c: Channel) => c.versions.find((v) => v.data.id === c.track.currentId)
const selectable = computed(
  () =>
    channel.value?.versions.filter((v) => v.status === 'ready' && v.data.id !== replacing.value?.data.id) ||
    [],
)
const qr = (token: string) => '/api/qr/' + token
const notify = (e: unknown) => ElMessage.error(e instanceof Error ? e.message : '请求失败')
const confirm = (text: string, title: string) =>
  ElMessageBox.confirm(text, title, {
    confirmButtonText: '确认',
    cancelButtonText: '取消',
    type: 'warning',
  }).then(
    () => true,
    () => false,
  )
function openSettings(panel: 'key'|'password') {
  settings.value = panel
  drawer.value = false
}
function signout() {
  signedIn.value = false
  products.value = []
  selection.value = ''
  settings.value = ''
  password.value = ''
  share.value = chosen.value = replacing.value = undefined
  merging.value = false
  upload.value = false
}
window.addEventListener('session-ended', signout)
function choose(id: string) {
  selection.value = id
  drawer.value = false
  platform.value = selected.value?.channels.find((c) => c.versions.length)?.track.platform || 'android'
}
async function refresh() {
  const data = await request<{ products: Product[]; pending: number; downloads: boolean }>('products')
  products.value = data.products
  pending.value = data.pending
  enabled.value = data.downloads
  signedIn.value = true
  error.value = ''
  if (!selected.value) choose(products.value[0]?.product.id || '')
}
async function perform(job: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  try {
    await job()
  } catch (e) {
    notify(e)
  } finally {
    busy.value = false
  }
}
async function login() {
  await perform(async () => {
    await request('login', { username: name.value, password: password.value })
    password.value = ''
    await refresh()
  })
}
function startUpload(id?: string) {
  initial.value = id
  drawer.value = false
  upload.value = true
}
function uploaded(receipt: Receipt) {
  perform(async () => {
    await refresh()
    search.value = ''
    choose(receipt.productId)
    platform.value = receipt.platform
  })
}
function latest(p: Product) {
  return p.channels.flatMap(c => c.versions.slice(0, 1))
    .sort((a, b) => Date.parse(b.data.uploadedAt) - Date.parse(a.data.uploadedAt))[0]
}
async function toggle(c: Channel) {
  const paused = !c.track.paused
  const message = paused ? '固定码、历史版本码和文件下载将一起暂停。' : '仅恢复仍有效的版本，应用总开关保持不变。'
  const id = selection.value
  if (await confirm(message, (paused ? '暂停 ' : '恢复 ') + label[c.track.platform] + ' 分发'))
    await perform(async () => {
      await request('products/' + id + '/channels/' + c.track.platform, { paused })
      await refresh()
    })
}
const candidates = computed(() => products.value.filter(p => p.product.id !== selection.value &&
  p.channels.some(c => c.track.identifier)))
const incoming = computed(() => candidates.value.find(p => p.product.id === source.value))
const moved = computed(() => incoming.value?.channels.filter(c => c.track.identifier) || [])
const conflict = computed(() => moved.value.some(c => selected.value?.channels.some(
  own => own.track.platform === c.track.platform && own.track.identifier)))
async function merge() {
  if (!incoming.value || conflict.value) return
  await perform(async () => {
    await request('products/' + selection.value + '/merge', { source: source.value })
    merging.value = false
    await refresh()
    ElMessage.success('关联成功，原版本码已保留')
  })
}
async function control(reset = false) {
  const p = selected.value!.product
  const action = reset ? '重置固定码' : p.paused ? '恢复分发' : '暂停分发'
  const message = reset
    ? '旧固定码将永久失效，所有独立版本码保持不变。'
    : p.paused
      ? '恢复仍然有效的入口。各平台单独设置的暂停保持不变。'
      : '两个平台的固定码和所有版本码将停止提供下载。'
  if (await confirm(message, action + ' · ' + p.name))
    await perform(async () => {
      await request('products/' + p.id, reset ? { reset: true } : { paused: !p.paused })
      await refresh()
    })
}
async function change(v: Version, action: string) {
  const url = 'products/' + selection.value + '/releases/' + v.data.id
  const revision = channel.value!.track.revision
  const replacingCurrent = action === 'withdraw' && v.data.id === channel.value!.track.currentId
  if (replacingCurrent && !replacing.value) {
    replacing.value = v
    replacement.value = ''
    return
  }
  const messages: Record<string, string> = {
    withdraw: '下架后所有入口都无法再获取此包，且不能恢复。',
    reset: '旧版本码将永久失效，固定码和其他版本不变。',
    publish: '固定码将切换到此包，已安装的设备不会自动升级或降级。',
  }
  if (!replacingCurrent && !(await confirm(messages[action], label[platform.value] + ' · ' + versionText(v))))
    return
  await perform(async () => {
    await request(url, { action, revision, replacement: replacingCurrent ? replacement.value || null : null })
    replacing.value = undefined
    chosen.value = undefined
    await refresh()
    ElMessage.success('版本状态已更新')
  })
}
function copyText(text: string) {
  copy(text).then(() => ElMessage.success('已复制'), notify)
}
function openCode(v?: Version) {
  if (v && (!v.link || !v.data.token)) return
  const p = selected.value!
  share.value = v
    ? { name: label[v.data.platform] + ' · ' + versionText(v), link: v.link!, token: v.data.token! }
    : { name: p.product.name + ' · 固定码', link: p.link, token: p.product.token }
}
onMounted(async () => {
  try {
    const response = await fetch('/site', { cache: 'no-store' })
    if (!response.ok) throw new Error('站点配置不可用')
    site.value = await response.json()
    document.title = site.value.name + ' · 内部应用分发'
    await refresh()
  } catch (e) {
    if ((e as Error).message !== '请重新登录') error.value = '暂时无法连接分发服务'
  } finally {
    checking.value = false
  }
})
</script>

<template>
  <div v-if="checking" class="waiting">正在连接服务…</div>
  <main v-else-if="!signedIn" class="login">
    <section class="welcome">
      <div class="brand"><img src="/mobile/logo.svg" alt="" /><span>{{ site.name }}</span></div>
      <div class="art" aria-hidden="true">
        <div class="orbit"></div>
        <div class="orbit outer"></div>
        <div class="stack">
          <i></i><i></i><i><img src="/mobile/logo.svg" alt="" /></i>
        </div>
        <span class="device d1">iOS</span><span class="device d2">Android</span>
      </div>
      <div>
        <h1>一个入口，双端分发。</h1>
        <p>让团队扫码试装，随时切换发布版本。</p>
      </div>
    </section>
    <form @submit.prevent="login" class="login-form">
      <div class="brand compact"><img src="/mobile/logo.svg" alt="" /><span>{{ site.name }}</span></div>
      <small>内部应用分发</small>
      <h1>管理员登录</h1>
      <label>账号<ElInput v-model="name" :prefix-icon="User" autocomplete="username" size="large" /></label>
      <label
        >密码<ElInput
          v-model="password"
          :prefix-icon="Lock"
          type="password"
          autocomplete="current-password"
          show-password
          size="large"
          placeholder="请输入管理员密码"
      /></label>
      <p v-if="error" role="alert">{{ error }}</p>
      <ElButton native-type="submit" type="primary" size="large" :loading="busy" :disabled="!password"
        >登录 <ElIcon><ArrowRight /></ElIcon
      ></ElButton>
    </form>
  </main>
  <div v-else class="workspace">
    <div v-if="drawer" class="veil" @click="drawer = false"></div>
    <aside :class="{ open: drawer }">
      <div class="brand"><img src="/mobile/logo.svg" alt="" /><span>{{ site.name }}</span></div>
      <ElInput
        v-model="search"
        :prefix-icon="Search"
        placeholder="搜索应用或包名"
        clearable
        aria-label="搜索应用"
      />
      <div class="row aside-label">
        <b>我的应用 · {{ products.length }}</b
        ><button @click="startUpload()" aria-label="上传安装包">
          <ElIcon><Plus /></ElIcon>
        </button>
      </div>
      <nav>
        <button
          v-for="p in results"
          :key="p.product.id"
          :class="{ active: selection === p.product.id }"
          @click="choose(p.product.id)"
        >
          <img class="tile" :src="icon(latest(p))" alt="" /><span class="truncate">{{ p.product.name }}</span
          ><span v-if="p.product.paused">Ⅱ</span>
        </button>
        <p v-if="!results.length" class="hint">{{ products.length ? '没有匹配的应用' : '暂未添加应用' }}</p>
      </nav>
      <button
        @click="openSettings('key')"
      >
        <ElIcon><Key /></ElIcon>上传密钥
      </button>
      <div class="account">
        <button
          @click="openSettings('password')"
        >
          <ElIcon><User /></ElIcon>admin
        </button>
        <button
          @click="
            perform(async () => {
              await request('logout', {})
              signout()
            })
          "
          title="退出登录"
          aria-label="退出登录"
        >
          <ElIcon><SwitchButton /></ElIcon>
        </button>
      </div>
    </aside>
    <section class="stage">
      <header class="row">
        <div class="inline">
          <button class="compact" aria-label="应用列表" @click="drawer = true">
            <ElIcon><Menu /></ElIcon></button
          >应用管理 <ElIcon><ArrowRight /></ElIcon> <b>版本分发</b>
        </div>
        <div class="inline">
          <button title="刷新" aria-label="刷新" @click="perform(refresh)">
            <ElIcon><Refresh /></ElIcon>
          </button>
          <ElButton :icon="Plus" @click="startUpload()">上传安装包</ElButton>
        </div>
      </header>
      <div class="content" v-if="selected && channel">
        <div v-if="!enabled" class="notice">全站下载维护中，链接暂时无法下载。</div>
        <div v-if="pending" class="notice">
          {{ pending }} 个文件等待清理
          <button
            @click="
              perform(async () => {
                await request('cleanup', {})
                await refresh()
              })
            "
          >
            重试清理
          </button>
        </div>
        <div class="row heading">
          <div>
            <div class="inline">
              <img class="app-icon" :src="icon(latest(selected))" alt="" />
              <h1>{{ selected.product.name }}</h1>
              <span class="status" :class="{ muted: selected.product.paused }">{{
                selected.product.paused ? '已暂停' : '分发已开启'
              }}</span>
            </div>
            <button class="identifier" @click="copyText(selection)">
              ID {{ selection }} <ElIcon><CopyDocument /></ElIcon>
            </button>
          </div>
          <div class="inline">
            <ElButton v-if="candidates.length" @click="source = ''; merging = true">关联应用</ElButton>
            <ElButton @click="control()">{{ selected.product.paused ? '恢复分发' : '暂停分发' }}</ElButton>
            <ElButton type="primary" :icon="Upload" @click="startUpload(selection)">上传版本</ElButton>
          </div>
        </div>
        <div class="overview">
          <article class="code-card">
            <button @click="openCode()" aria-label="查看固定码">
              <img :src="qr(selected.product.token)" alt="应用固定二维码" />
            </button>
            <div>
              <h3>应用固定码</h3>
              <p>双端共用，指向各自当前版</p>
              <div class="links">
                <button @click="copyText(selected.link)">复制链接</button
                ><a :href="qr(selected.product.token)" download="app.png">下载码</a
                ><button @click="control(true)">重置</button>
              </div>
            </div>
          </article>
          <article v-for="c in selected.channels" :key="c.track.platform" class="os-card">
            <div class="row">
              <h3>{{ label[c.track.platform] }}</h3>
              <button v-if="c.track.identifier" class="channel-switch" :disabled="busy"
                @click="toggle(c)">{{ c.track.paused ? '恢复分发' : '暂停分发' }}</button>
              <small>{{ c.versions.length }} / {{ site.maxVersions }} 个版本</small>
            </div>
            <div class="release">
              <span v-if="c.track.paused" class="status muted">平台已暂停</span>
              {{ current(c)?.data.version || '暂无当前版' }}
              <small v-if="current(c)"
                >({{ current(c)?.data.build }}) {{ current(c)?.status === 'expired' ? '已过期' : '' }}</small
              >
            </div>
            <div v-if="current(c)" class="inline channel-name">
              <img :src="icon(current(c))" alt="" /><span class="truncate">{{ current(c)?.data.displayName }}</span>
            </div>
            <p class="truncate" :title="c.track.identifier || ''">
              {{ c.track.identifier || '首次上传后绑定包标识' }}
            </p>
          </article>
        </div>
        <article class="history">
          <div class="row tabs">
            <h3>版本记录</h3>
            <div class="segment">
              <button
                v-for="c in selected.channels"
                :class="{ active: platform === c.track.platform }"
                @click="platform = c.track.platform"
              >
                {{ label[c.track.platform] }} · {{ c.versions.length }}
              </button>
            </div>
          </div>
          <div class="empty" v-if="!channel.versions.length">
            <ElIcon><Upload /></ElIcon>
            <h3>还没有 {{ label[platform] }} 版本</h3>
            <p>上传已签名的 {{ platform === 'ios' ? 'IPA' : 'APK' }} 文件，为团队准备试装。</p>
            <ElButton @click="startUpload(selection)">选择安装包</ElButton>
          </div>
          <div v-else class="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>版本 / 构建号</th>
                  <th>分发状态</th>
                  <th>签名 / 大小</th>
                  <th>上传时间</th>
                  <th>操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="v in channel.versions" :key="v.data.id">
                  <td>
                    <button class="ver" @click="chosen = v">
                      {{ v.data.version }} <span>({{ v.data.build }})</span></button
                    ><small>{{ v.data.sha256.slice(0, 10) }}</small>
                  </td>
                  <td>
                    <span v-if="v.status === 'ready' && (channel.track.paused || selected.product.paused || !enabled)" class="status muted">
                      {{ v.data.id === channel.track.currentId ? '当前版 · 已暂停' : '已暂停' }}
                    </span>
                    <span v-else
                      class="status"
                      :class="{
                        muted: v.status !== 'ready',
                        trial: v.status === 'ready' && v.data.id !== channel.track.currentId,
                      }"
                      >{{
                        v.status === 'ready' && v.data.id === channel.track.currentId
                          ? '当前版'
                          : states[v.status]
                      }}</span
                    >
                  </td>
                  <td>
                    {{
                      v.data.signing === 'enterprise'
                        ? '企业签名'
                        : v.data.signing === 'adhoc'
                          ? 'Ad Hoc'
                          : 'APK'
                    }}<small>{{ size(v.data.bytes) }}</small>
                  </td>
                  <td>
                    {{ date(v.data.uploadedAt)
                    }}<small class="truncate">{{ v.data.notes || '未填写更新说明' }}</small>
                  </td>
                  <td>
                    <div class="links">
                      <button v-if="v.link && enabled && !selected.product.paused && !channel.track.paused" @click="openCode(v)">版本码</button>
                      <button
                        v-if="v.link && v.data.id !== channel.track.currentId"
                        @click="change(v, 'publish')"
                      >
                        设为当前
                      </button>
                      <button @click="chosen = v">详情</button>
                      <button class="danger" v-if="v.status !== 'withdrawn'" @click="change(v, 'withdraw')">
                        下架
                      </button>
                    </div>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
          <p class="foot">每个平台保留 {{ site.maxVersions }} 个版本。超出时优先清理最早的非当前版本。</p>
        </article>
      </div>
      <article v-else class="empty first">
        <img src="/mobile/logo.svg" alt="" />
        <h2>上传第一个安装包</h2>
        <p>选择 IPA 或 APK，按包内 App ID 自动创建应用并生成二维码。</p>
        <ElButton type="primary" :icon="Upload" @click="startUpload()">选择安装包</ElButton>
      </article>
    </section>

    <UploadPanel v-if="upload" :products="products" :initial="initial"
      @close="upload = false" @done="uploaded" />
    <ElDialog v-model="merging" title="关联应用" width="510px" align-center>
      <div class="details" v-if="selected">
        <b>保留主应用 · {{ selected.product.name }}</b>
        <small>{{ selected.product.id }}</small>
        <ElSelect v-model="source" placeholder="选择转入的应用" aria-label="选择转入的应用" filterable>
          <ElOption v-for="p in candidates" :key="p.product.id" :value="p.product.id"
            :label="p.product.name + ' · ' + p.channels.map(c => c.track.identifier).filter(Boolean).join(' / ')" />
        </ElSelect>
        <div v-for="c in moved" :key="c.track.platform">
          <b>{{ label[c.track.platform] }} · {{ c.track.identifier }}</b>
          <p>保留 {{ c.versions.length }} 个版本 · 当前版 {{ current(c)?.data.version || '无' }}
            · {{ incoming?.product.paused || c.track.paused ? '保持暂停' : '分发开启' }}</p>
          <small v-for="v in c.versions" :key="v.data.id">{{ versionText(v) }} · {{ states[v.status] }}</small>
        </div>
        <p v-if="conflict" class="notice" role="alert">主应用已有相同平台，无法重复关联。双方应用保持不变。</p>
        <p v-else-if="incoming" class="notice">
          关联后「{{ incoming.product.name }}」的固定码将永久失效，原版本码继续指向各自安装包。
          保留两端原有暂停状态。
        </p>
      </div>
      <template #footer>
        <ElButton :disabled="busy" @click="merging = false">取消</ElButton>
        <ElButton type="primary" :loading="busy" :disabled="!incoming || conflict" @click="merge">确认关联</ElButton>
      </template>
    </ElDialog>
    <SettingsPanel v-if="settings" :kind="settings" @close="settings = ''" @logout="signout" />
    <ElDialog :model-value="!!share" @close="share = undefined" title="扫码安装" width="410px" align-center>
      <div v-if="share" class="share">
        <b>{{ share.name }}</b
        ><img :src="qr(share.token)" alt="安装二维码" />
        <p>持有链接即可下载，请仅分享给指定测试人员。</p>
        <div class="inline">
          <ElButton @click="copyText(share.link)" :icon="CopyDocument">复制链接</ElButton>
          <a :href="qr(share.token)" download="distribution.png">下载二维码</a>
        </div>
      </div>
    </ElDialog>
    <ElDialog :model-value="!!chosen" title="版本详情" @close="chosen = undefined" width="530px" align-center>
      <div v-if="chosen" class="details">
        <div class="inline package-info">
          <img class="app-icon" :src="icon(chosen)" alt="" />
          <div><h3>{{ chosen.data.displayName }}</h3><small>{{ chosen.data.identifier }}</small></div>
        </div>
        <b>{{ label[chosen.data.platform] }} · {{ versionText(chosen) }} · {{ size(chosen.data.bytes) }}</b>
        <p>最低系统 {{ minimum(chosen.data) }} · 上传于 {{ date(chosen.data.uploadedAt) }}</p>
        <p>{{ chosen.data.notes || '未填写更新说明' }}</p>
        <b>签名类型</b>{{ signing(chosen.data.signing)
        }}<b v-if="chosen.data.expiresAt">有效期至 {{ date(chosen.data.expiresAt) }}</b>
        <b>签名证书 SHA-256</b><code>{{ chosen.data.fingerprint }}</code
        ><b>文件 SHA-256</b><code>{{ chosen.data.sha256 }}</code>
        <p v-if="chosen.status === 'enterprise'">企业签名包仅供解析，禁止安装和公开下载。</p>
        <ElButton v-if="chosen.link" @click="change(chosen, 'reset')">重置此版本二维码</ElButton>
      </div>
    </ElDialog>
    <ElDialog
      :model-value="!!replacing"
      @close="replacing = undefined"
      title="下架当前版本"
      width="460px"
      align-center
    >
      <p>此版本的所有下载入口将失效。请选择 {{ label[platform] }} 固定码接下来提供的版本。</p>
      <ElSelect v-model="replacement" aria-label="替代版本"
        ><ElOption value="" label="暂不提供下载" /><ElOption
          v-for="v in selectable"
          :key="v.data.id"
          :value="v.data.id"
          :label="versionText(v)"
      /></ElSelect>
      <template #footer
        ><ElButton @click="replacing = undefined">取消</ElButton
        ><ElButton type="danger" :loading="busy" @click="replacing && change(replacing, 'withdraw')"
          >确认下架</ElButton
        ></template
      >
    </ElDialog>
  </div>
</template>
