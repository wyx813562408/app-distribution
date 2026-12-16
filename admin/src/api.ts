export type Platform = 'android' | 'ios'
export interface Release {
  id: string
  platform: Platform
  displayName: string
  identifier: string
  minimum: string | null
  hasIcon: boolean
  signing: string
  version: string
  build: string
  expiresAt: string | null
  fingerprint: string
  uploadedAt: string
  notes: string
  bytes: number
  sha256: string
  token: string | null
}
export interface Version {
  data: Release
  status: string
  link: string | null
}
export interface Channel {
  track: { platform: Platform; identifier: string | null; currentId: string | null; revision: number; paused: boolean }
  versions: Version[]
}
export interface Product {
  product: { id: string; name: string; paused: boolean; token: string }
  link: string
  channels: Channel[]
}
export interface Plan {
  productId: string | null
  productName: string
  reason: 'matched' | 'paired' | 'selected' | 'new'
  corrected: boolean
  currentId: string | null
  revision: number
  duplicateId: string | null
  willPublish: boolean
  paused: boolean
  removals: Pick<Release, 'id' | 'version' | 'build' | 'sha256'>[]
}
export interface PackageDetails extends Pick<Release,
  'platform' | 'minimum' | 'identifier' | 'version' | 'build' | 'signing' | 'fingerprint' | 'expiresAt' | 'bytes' | 'sha256'> {
  name: string
  icon: string | null
}
export interface Preview extends PackageDetails {
  requestId: string
  check: string
  expires: string
  plan: Plan
}
export const icon = (v?: Version) => v?.data.hasIcon ? '/api/icons/' + v.data.id : '/mobile/logo.svg'
export const minimum = (data: Pick<Release, 'minimum' | 'platform'>) =>
  data.minimum ? (data.platform === 'ios' ? 'iOS ' : 'Android API ') + data.minimum : '未识别'
export const signing = (value: string) => value === 'adhoc' ? 'Ad Hoc' : value === 'enterprise' ? '企业签名' : 'APK'
// 版本清理后，回执仍保留标识和版本号，包内展示字段为 null。
export interface Receipt extends Pick<PackageDetails, 'platform' | 'identifier' | 'version' | 'build' | 'icon' | 'minimum' | 'expiresAt'> {
  name: string | null
  signing: string | null
  bytes: number | null
  sha256: string | null
  fingerprint: string | null
  uploadedAt: string | null
  productId: string
  productName: string
  corrected: boolean
  removedIds: string[]
  requestId: string
  releaseId: string
  status: string
  published: boolean
  current: boolean
  duplicated: boolean
  skipped: boolean
  removedId: string | null
  link: string | null
}

export class RequestError extends Error {
  constructor(public status: number, message: string) {
    super(message)
  }
}

function checkStatus(status: number) {
  if (status === 401) window.dispatchEvent(new Event('session-ended'))
}
export async function request<T>(path: string, payload?: object): Promise<T> {
  const response = await fetch(
    '/api/' + path,
    payload === undefined
      ? {}
      : {
          method: 'POST',
          headers: { 'Content-Type': 'application/json', 'X-Distribution-Admin': '1' },
          body: JSON.stringify(payload),
        },
  )
  const data = await response.text()
  checkStatus(response.status)
  let value
  try {
    value = data && JSON.parse(data)
  } catch {
    throw new Error('服务响应异常，请检查请求大小或网络')
  }
  if (!response.ok) throw new RequestError(response.status, value.message || '请求失败，请稍后重试')
  return value as T
}

export function send(form: FormData, progress: (n: number) => void): Promise<Preview> {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest()
    xhr.open('POST', '/api/previews')
    xhr.timeout = 15 * 60 * 1000
    xhr.setRequestHeader('X-Distribution-Admin', '1')
    xhr.upload.onprogress = (e) => {
      if (e.lengthComputable) progress(Math.round((e.loaded * 100) / e.total))
    }
    xhr.onerror = xhr.ontimeout = () => reject(new Error('预览连接中断，请重新选择文件'))
    xhr.onload = () => {
      checkStatus(xhr.status)
      let result
      try {
        result = JSON.parse(xhr.responseText)
      } catch {
        reject(new Error('未收到预览信息，请重新选择文件'))
        return
      }
      if (xhr.status === 200) resolve(result)
      else reject(new Error(result.message || '上传失败'))
    }
    xhr.send(form)
  })
}

export const label = { android: 'Android', ios: 'iOS' }
export const states: Record<string, string> = {
  ready: '可试装',
  enterprise: '仅解析',
  withdrawn: '已下架',
  expired: '已过期',
  paused: '已暂停',
  removed: '已清理',
}
export const size = (bytes: number) =>
  bytes < 1048576 ? (bytes / 1024).toFixed(1) + ' KB' : (bytes / 1048576).toFixed(1) + ' MB'
export const date = (value: string) =>
  new Intl.DateTimeFormat('zh-CN', {
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    hour12: false,
  }).format(new Date(value))
export const versionText = (v: Version) =>
  v.data.version + ' (' + v.data.build + ') · ' + v.data.sha256.slice(0, 8)

export async function copy(value: string) {
  await navigator.clipboard.writeText(value)
}
