<script setup lang="ts">
import { computed, ref } from 'vue'
import { ElButton, ElDialog, ElCheckbox, ElInput, ElProgress, ElIcon, ElMessage } from 'element-plus'
import { UploadFilled, CircleCheckFilled } from '@element-plus/icons-vue'
import {
  request,
  send,
  states,
  versionText,
  label,
  size,
  copy,
  type Product,
  type Platform,
  type Receipt,
} from './api'
const props = defineProps<{ product: Product; maxVersions: number }>()
const emit = defineEmits<{ close: []; done: [platform: Platform] }>()
const file = ref<File>(),
  notes = ref(''),
  publish = ref(false),
  busy = ref(false),
  progress = ref(0),
  error = ref('')
const result = ref<Receipt>(),
  lastId = ref(''),
  dragging = ref(false)
const channel = computed(
  () =>
    props.product.channels.find(
      (c) => c.track.platform === (file.value?.name.toLowerCase().endsWith('.ipa') ? 'ios' : 'android'),
    )!,
)
// 与后端一致，取上传前的版本顺序，保留原当前版。
const removed = computed(() => {
  const { versions, track } = channel.value
  const count = Math.max(0, versions.length + 1 - props.maxVersions)
  return [...versions].reverse().filter((v) => v.data.id !== track.currentId).slice(0, count)
})
function choose(f?: File) {
  dragging.value = false
  if (!f || busy.value) return
  file.value = undefined
  error.value = ''
  if (!/\.(apk|ipa)$/i.test(f.name) || f.size > 512 * 1024 ** 2 || !f.size) {
    error.value = '请选择不超过 512 MB 的有效 APK 或 IPA'
    return
  }
  file.value = f
}
async function submit(lookup = false) {
  if (busy.value || !file.value) return
  busy.value = true
  error.value = ''
  progress.value = 0
  try {
    if (lookup) result.value = await request<Receipt>('uploads/' + lastId.value)
    else {
      lastId.value = crypto.randomUUID()
      const form = new FormData()
      form.append('product', props.product.product.id)
      form.append('requestId', lastId.value)
      form.append('revision', String(channel.value.track.revision))
      form.append('notes', notes.value)
      form.append('publish', String(publish.value))
      form.append('file', file.value)
      result.value = await send(form, (n) => (progress.value = n))
    }
    emit('done', result.value.platform)
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
</script>
<template>
  <ElDialog
    model-value
    :title="'上传版本 · ' + product.product.name"
    width="510px"
    :show-close="!busy"
    :close-on-click-modal="false"
    :close-on-press-escape="!busy"
    @close="emit('close')"
    align-center
  >
    <div v-if="result" class="details">
      <h3>
        <ElIcon><CircleCheckFilled /></ElIcon>
        {{ result.duplicated ? '已复用已有版本' : result.published ? '上传并发布成功' : '上传成功' }}
      </h3>
      <b
        >{{ label[result.platform] }} · {{ result.version }} ({{ result.build }}) ·
        {{ result.current ? '当前版' : states[result.status] }}</b
      >
      <p v-if="result.duplicated">文件内容相同，原有发布状态和名额保持不变。</p>
      <p v-if="result.status === 'enterprise'">企业签名仅保留解析结果与文件，无法公开下载。</p>
      <p v-else-if="result.skipped">上传期间当前版已改变，请核对后手动发布。</p>
      <p v-if="result.removedId">已清理旧版本，最早移除的版本 ID 为 {{ result.removedId }}</p>
      <ElButton
        v-if="result.link"
        @click="
          copy(result.link).then(
            () => ElMessage.success('已复制'),
            () => ElMessage.error('无法访问剪贴板'),
          )
        "
        >复制版本链接</ElButton
      >
    </div>
    <div v-else class="details">
      <label
        class="drop"
        :class="{ hover: dragging }"
        @dragover.prevent="dragging = true"
        @dragleave="dragging = false"
        @drop.prevent="choose($event.dataTransfer?.files[0])"
      >
        <input
          type="file"
          accept=".apk,.ipa"
          :disabled="busy"
          @change="choose(($event.target as HTMLInputElement).files?.[0])"
        />
        <ElIcon><UploadFilled /></ElIcon><b>{{ file?.name || '点击选择文件，或拖入此处' }}</b>
        <small>{{
          file ? label[channel.track.platform] + ' · ' + size(file.size) : '已签名的 APK 或 IPA，最大 512 MB'
        }}</small>
      </label>
      <div class="notice" v-if="file && removed.length">
        每个平台保留 {{ maxVersions }} 版。上传不同文件将清理 {{ removed.length }} 个旧版本，
        包括 {{ versionText(removed[0]) }}。以提交时状态为准。
      </div>
      <label
        >更新说明<ElInput
          v-model="notes"
          :disabled="busy"
          type="textarea"
          :rows="3"
          maxlength="4000"
          placeholder="说明本次改动及测试重点（选填）"
      /></label>
      <ElCheckbox v-model="publish" :disabled="busy">立即发布为当前版本</ElCheckbox>
      <small>默认仅生成试装码，持码即可下载。企业签名 IPA 仅解析。</small>
      <ElProgress v-if="busy" :percentage="progress" :format="(n) => (n === 100 ? '校验中' : n + '%')" />
      <div v-if="error" class="notice" role="alert">
        {{ error }}<small v-if="lastId">请求 {{ lastId }}</small>
      </div>
    </div>
    <template #footer
      ><ElButton :disabled="busy" @click="emit('close')">{{ result ? '完成' : '取消' }}</ElButton>
      <ElButton v-if="lastId && error" :disabled="busy" @click="submit(true)">查询回执</ElButton>
      <ElButton v-if="!result" :loading="busy" :disabled="!file" type="primary" @click="submit()">{{
        publish ? '上传并发布' : '上传版本'
      }}</ElButton>
    </template>
  </ElDialog>
</template>
