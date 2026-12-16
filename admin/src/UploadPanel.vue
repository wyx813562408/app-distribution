<script setup lang="ts">
import { computed, ref } from 'vue'
import { ElButton, ElDialog, ElCheckbox, ElInput, ElProgress, ElIcon, ElMessage, ElSelect, ElOption } from 'element-plus'
import { UploadFilled, CircleCheckFilled } from '@element-plus/icons-vue'
import {
  request, send, states, copy, date, RequestError,
  type Product, type Preview, type Plan, type Receipt,
} from './api'

import PackageSummary from './PackageSummary.vue'

const props = defineProps<{ products: Product[]; initial?: string }>()
const emit = defineEmits<{ close: []; done: [receipt: Receipt] }>()
const notes = ref(''), publish = ref(false), product = ref(props.initial || '')
const busy = ref(false), dragging = ref(false), progress = ref(0), error = ref('')
const preview = ref<Preview>(), result = ref<Receipt>(), previous = ref<Plan>()
const filename = ref(''), uncertain = ref(false)
const reasons = { new: '自动创建', matched: '已绑定此 App ID', paired: '两端 App ID 相同', selected: '关联至现有应用' }
const targets = computed(() => props.products.filter((p) =>
  p.channels.some((c) => c.track.platform === preview.value?.platform && !c.track.identifier)))
const selectable = computed(() => preview.value && ['new', 'selected'].includes(preview.value.plan.reason))
function summary(p: Plan) {
  const removals = p.removals.map(v => v.version + ' (' + v.build + ') · ' + v.sha256.slice(0, 10))
  const action = p.duplicateId ? '复用已有版本' : p.willPublish ? '立即发布' : '不切换当前版'
  return [p.productName, reasons[p.reason], action, p.duplicateId ? '版本 ' + p.duplicateId.slice(0, 8) : '', p.paused ? '分发暂停中' : '',
    removals.length ? '清理 ' + removals.join('、') : '不清理版本'].filter(Boolean).join(' · ')
}
async function discard() {
  const current = preview.value
  preview.value = undefined
  previous.value = undefined
  if (current && !result.value && !uncertain.value)
    await request('previews/' + current.requestId + '/cancel', {}).catch(() => {
      ElMessage.info('暂存文件如仍存在，将在到期后回收')
    })
}
function close() {
  if (busy.value) return
  void discard()
  emit('close')
}
async function choose(f?: File) {
  dragging.value = false
  if (!f || busy.value || uncertain.value) return
  busy.value = true
  error.value = ''
  progress.value = 0
  try {
    await discard()
    filename.value = f.name
    if (!/\.(apk|ipa)$/i.test(f.name) || f.size > 512 * 1024 ** 2 || !f.size)
      throw new Error('请选择不超过 512 MB 的有效 APK 或 IPA')
    product.value = props.initial || ''
    publish.value = false
    const form = new FormData()
    form.append('requestId', crypto.randomUUID())
    if (product.value) form.append('product', product.value)
    form.append('file', f)
    preview.value = await send(form, n => (progress.value = n))
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
async function update(target: string, now: boolean) {
  if (!preview.value || busy.value) return
  busy.value = true
  error.value = ''
  try {
    const old = preview.value.plan
    preview.value = await request<Preview>('previews/' + preview.value.requestId + '/options',
      { product: target || null, publish: now })
    const next = preview.value.plan
    if (product.value === target && (next.productId !== old.productId || next.currentId !== old.currentId ||
        next.duplicateId !== old.duplicateId || JSON.stringify(next.removals) !== JSON.stringify(old.removals)))
      previous.value = old
    product.value = target
    publish.value = now
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
async function submit(lookup = false) {
  if (!preview.value || busy.value) return
  busy.value = true
  error.value = ''
  const current = preview.value
  try {
    if (!lookup) {
      const response = await request<{ result: Receipt; changed: Preview }>(
        'previews/' + current.requestId + '/confirm', { check: current.check, notes: notes.value })
      if (response.changed) {
        previous.value = current.plan
        preview.value = response.changed
        uncertain.value = false
        return
      }
      result.value = response.result
    } else result.value = await request<Receipt>('uploads/' + current.requestId)
    emit('done', result.value)
  } catch (e) {
    // 确认请求可能已经完成，不自动重传文件或产生新的请求 ID。
    error.value = (e as Error).message
    if (lookup) return
    // 明确拒绝时允许修正字段。超时、服务端异常或已消费的预览先查原回执。
    if (e instanceof RequestError && e.status < 500 && e.status !== 410) return
    try {
      result.value = await request<Receipt>('uploads/' + current.requestId)
      emit('done', result.value)
    } catch (queryError) {
      if (e instanceof RequestError && e.status === 410 &&
          queryError instanceof RequestError && queryError.status === 404) {
        preview.value = undefined
        previous.value = undefined
        uncertain.value = false
      } else uncertain.value = true
    }
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <ElDialog model-value title="上传安装包" width="570px" :show-close="!busy"
    :close-on-click-modal="false" :close-on-press-escape="!busy" @close="close" align-center>
    <div v-if="result" class="details">
      <h3><ElIcon><CircleCheckFilled /></ElIcon>
        {{ result.status === 'removed' ? '版本已清理' : result.duplicated ? '已复用已有版本' : result.published && result.current ? '上传并发布成功' : '上传成功' }}</h3>
      <PackageSummary :info="result" />
      <div class="notice">
        <b>{{ result.current ? '当前版' : states[result.status] }}</b>
        <span v-if="result.current && result.status !== 'ready'"> · {{ states[result.status] }}</span>
        <p v-if="result.productName !== result.name">所属应用 · {{ result.productName }}</p>
        <small>平台应用编号 {{ result.productId }}</small>
      </div>
      <p v-if="result.corrected">已按包内 App ID 纠正归属。</p>
      <p v-if="result.duplicated">文件内容相同，原有发布状态和名额保持不变。</p>
      <p v-if="result.status === 'enterprise'">企业签名仅归档，无法公开下载。</p>
      <p v-else-if="result.skipped">当前版已改变，请核对后手动发布。</p>
      <p v-if="result.removedIds.length">已清理 {{ result.removedIds.length }} 个旧版本。</p>
      <ElButton v-if="result.link" @click="copy(result.link).then(
          () => ElMessage.success('已复制'), () => ElMessage.error('无法访问剪贴板'))">复制版本链接</ElButton>
    </div>
    <div v-else class="details upload-form">
      <label class="drop" :class="{ hover: dragging, compactDrop: preview }" @dragover.prevent="dragging = true"
        @dragleave="dragging = false" @drop.prevent="choose($event.dataTransfer?.files[0])">
        <input type="file" accept=".apk,.ipa" :disabled="busy || uncertain"
          @change="choose(($event.target as HTMLInputElement).files?.[0]); ($event.target as HTMLInputElement).value = ''" />
        <ElIcon v-if="!preview"><UploadFilled /></ElIcon>
        <b>{{ filename || '点击选择文件，或拖入此处' }}</b>
        <small>{{ preview ? '重新选择' : '已签名的 APK 或 IPA，最大 512 MB' }}</small>
      </label>
      <ElProgress v-if="busy && !preview" :percentage="progress" :format="n => n === 100 ? '解析中' : n + '%'" />
      <template v-if="preview">
        <PackageSummary :info="preview" />
        <div class="notice" role="status">
          <template v-if="previous">
            <b>预览结果已变化，请重新核对后确认</b>
            <p>原计划 · {{ summary(previous) }}</p>
            <p v-if="previous.productId && previous.productId !== preview.plan.productId">原应用 ID {{ previous.productId }}</p>
            <p>当前版本 · {{ previous.currentId?.slice(0, 8) || '无' }} → {{ preview.plan.currentId?.slice(0, 8) || '无' }}</p>
          </template>
          <b v-if="preview.plan.corrected">已按包内 App ID 纠正归属</b>
          <p>本次 · {{ summary(preview.plan) }}</p>
          <small v-if="preview.plan.productId">应用 ID {{ preview.plan.productId }}</small>
        </div>
        <label v-if="selectable && targets.length">手动关联
          <ElSelect :model-value="preview.plan.reason === 'selected' ? product : ''" :disabled="busy || uncertain"
            @change="(value: string) => update(value, publish)">
            <ElOption value="" label="自动归类 · 新建应用" />
            <ElOption v-for="p in targets" :key="p.product.id" :value="p.product.id"
              :label="p.product.name + ' · ' + (p.channels.find(c => c.track.identifier)?.track.identifier || p.product.id)" />
          </ElSelect>
        </label>
        <label>更新说明<ElInput v-model="notes" :disabled="busy || uncertain || !!preview.plan.duplicateId"
            type="textarea" :rows="2" maxlength="4000" placeholder="说明本次改动及测试重点（选填）" /></label>
        <p v-if="preview.plan.duplicateId">重复文件将保留原版本资料和发布状态。</p>
        <p v-else-if="preview.signing === 'enterprise'">企业签名 IPA 仅归档，无下载入口。</p>
        <ElCheckbox v-else :model-value="publish" :disabled="busy || uncertain"
          @change="value => update(product, !!value)">立即发布为当前版本</ElCheckbox>
        <small>预览保留至 {{ date(preview.expires) }}，取消后释放暂存文件。</small>
      </template>
      <div v-if="error" class="notice" role="alert">{{ error }}
        <small v-if="uncertain">请查询回执或使用同一请求重试确认。请求 ID {{ preview?.requestId }}</small>
      </div>
    </div>
    <template #footer>
      <ElButton :disabled="busy" @click="close">{{ result ? '完成' : '取消' }}</ElButton>
      <ElButton v-if="uncertain && !result" :disabled="busy" @click="submit(true)">查询回执</ElButton>
      <ElButton v-if="!result" :loading="busy" :disabled="!preview" type="primary" @click="submit()">
        {{ previous ? '再次确认' : preview?.plan.willPublish ? '确认上传并发布' : '确认上传' }}
      </ElButton>
    </template>
  </ElDialog>
</template>
