<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElButton, ElDialog, ElInput, ElMessage, ElMessageBox } from 'element-plus'
import { request, copy } from './api'
const props = defineProps<{ kind: string }>()
const emit = defineEmits<{ close: []; logout: [] }>()
const busy = ref(false),
  enabled = ref<boolean>(),
  secret = ref(''),
  password = ref(''),
  next = ref('')
async function save(action: string) {
  if (busy.value) return
  busy.value = true
  try {
    if (action === 'password') {
      await request('password', { password: password.value, newPassword: next.value })
      ElMessage.success('密码已更新，请重新登录')
      emit('logout')
      return
    }
    if (action === 'status') {
      enabled.value = (await request<{ enabled: boolean }>('key')).enabled
      return
    }
    if (
      !(await ElMessageBox.confirm(
        '所有项目的旧密钥将立即失效。已有的二维码和下载链接保持有效。',
        action === 'rotate' ? '生成新密钥' : '停用上传密钥',
        { confirmButtonText: '继续', cancelButtonText: '取消' },
      ).then(
        () => true,
        () => false,
      ))
    )
      return
    const result = await request<{ key?: string }>('key/' + action, {})
    secret.value = result?.key || ''
    enabled.value = action === 'rotate'
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    busy.value = false
  }
}
onMounted(() => {
  if (props.kind === 'key') save('status')
})
</script>
<template>
  <ElDialog
    model-value
    width="460px"
    :title="kind === 'key' ? '全局上传密钥' : '修改管理员密码'"
    align-center
    @close="emit('close')"
    :close-on-click-modal="false"
  >
    <div v-if="kind === 'key'" class="details">
      <b>{{ enabled === undefined ? '正在查询' : enabled ? '已启用' : '未启用' }}</b>
      <p>所有应用共用一个密钥，可通过上传自动创建应用、关联空缺平台、请求立即发布和查询回执。请保存到构建环境的秘密变量中。</p>
      <div v-if="secret" class="notice">
        仅展示一次，关闭后无法找回。<code>{{ secret }}</code>
        <ElButton
          @click="
            copy(secret).then(
              () => ElMessage.success('已复制'),
              () => ElMessage.error('请手动复制'),
            )
          "
          >复制密钥</ElButton
        >
      </div>
      <div v-else>
        <ElButton :disabled="busy || enabled === undefined" type="primary" @click="save('rotate')">{{
          enabled ? '更换密钥' : '生成密钥'
        }}</ElButton>
        <ElButton v-if="enabled" :disabled="busy" @click="save('disable')">停用</ElButton>
      </div>
    </div>
    <form v-else class="details" @submit.prevent="save('password')">
      <label>当前密码<ElInput v-model="password" type="password" autocomplete="current-password" /></label>
      <label
        >新密码<ElInput
          v-model="next"
          type="password"
          placeholder="至少 12 个字符"
          autocomplete="new-password"
          show-password
      /></label>
      <ElButton native-type="submit" type="primary" :disabled="!password || next.length < 12" :loading="busy"
        >修改并重新登录</ElButton
      >
    </form>
  </ElDialog>
</template>
