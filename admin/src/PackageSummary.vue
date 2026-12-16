<script setup lang="ts">
import { date, label, minimum, signing, size, type Preview, type Receipt } from './api'

defineProps<{ info: Preview | Receipt }>()
</script>

<template>
  <section class="details package-summary" aria-label="安装包信息">
    <div class="inline package-info">
      <img class="app-icon" :src="info.icon ? 'data:image/png;base64,' + info.icon : '/mobile/logo.svg'" alt="" />
      <div>
        <h3>{{ info.name || ('productName' in info ? info.productName : info.identifier) }}</h3>
        <small>App ID · {{ info.identifier }}</small>
        <p>{{ label[info.platform] }} · {{ info.version }} ({{ info.build }})<template v-if="info.bytes"> · {{ size(info.bytes) }}</template></p>
      </div>
    </div>
    <div v-if="info.signing">
      <p>{{ signing(info.signing) }} · 最低系统 {{ minimum(info) }}</p>
      <p v-if="info.expiresAt">分发有效期至 {{ date(info.expiresAt) }}</p>
      <p v-if="'uploadedAt' in info && info.uploadedAt">上传时间 {{ date(info.uploadedAt) }}</p>
    </div>
    <details v-if="info.fingerprint || info.sha256">
      <summary>查看签名和文件指纹</summary>
      签名证书 SHA-256<code>{{ info.fingerprint }}</code>
      文件 SHA-256<code>{{ info.sha256 }}</code>
    </details>
  </section>
</template>
