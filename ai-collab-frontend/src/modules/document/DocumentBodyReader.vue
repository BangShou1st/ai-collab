<script setup lang="ts">
import { ref, watch } from 'vue'
import { documentApi } from './document-api'
import { showApiError } from '../../api/api-result'
import type { DocumentBodyRead, DocumentReadingStatus } from './types'
const props = defineProps<{ projectId: string; documentId: string; chunkId?: string }>()
const status = ref<DocumentReadingStatus | null>(null)
const body = ref<DocumentBodyRead | null>(null)
const loading = ref(false)
let revision = 0
async function read(next = false) {
  if (loading.value) return
  loading.value = true
  const current = revision
  try {
    const cursor = next ? body.value?.continuation : undefined
    const response = await documentApi.readBody(props.projectId, props.documentId, {
      ...(cursor ?? {}), chunkId: props.chunkId, maxChars: 3000,
    })
    if (current === revision) body.value = response.data
  } catch (error) { if (current === revision) showApiError(error, '正文读取') }
  finally { if (current === revision) loading.value = false }
}
watch(() => [props.projectId, props.documentId, props.chunkId], async () => {
  const current = ++revision
  status.value = null; body.value = null; loading.value = false
  try {
    const response = await documentApi.readingStatus(props.projectId, props.documentId)
    if (current !== revision) return
    status.value = response.data
    if (props.chunkId) await read()
  } catch (error) { if (current === revision) showApiError(error, '正文状态加载') }
}, { immediate: true })
</script>
<template>
  <section v-if="status" class="document-reader" aria-label="文档正文">
    <header class="reader-head">
      <div class="reader-status">
        <span class="reader-status__item" :class="{ available: status.bodyReadable }">
          {{ status.bodyReadable ? '正文可读' : '正文尚不可读' }}
        </span>
        <span class="reader-status__sep" aria-hidden="true">{{ ' · ' }}</span>
        <span class="reader-status__item" :class="{ available: status.searchAvailable }">
          {{ status.searchAvailable ? '检索可用' : '检索尚不可用' }}
        </span>
      </div>
      <p v-if="status.failureStage" class="reader-failure">失败阶段：{{ status.failureStage }}</p>
    </header>
    <el-button v-if="status.bodyReadable && !body" :loading="loading" @click="read()">
      {{ chunkId ? '查看引用片段' : '阅读正文' }}
    </el-button>
    <template v-if="body">
      <p class="reader-range">本次仅阅读下列范围{{ body.hasMore ? '，可继续读取' : '' }}。</p>
      <article v-for="item in body.items" :key="item.chunkId" class="reader-article">
        <header class="reader-article__head">
          <strong>{{ item.heading || '正文' }}</strong>
          <small v-if="item.location?.pageNumber">
            第 {{ item.location.pageNumber }} 页{{ item.location.pageThrough && item.location.pageThrough !== item.location.pageNumber ? `至 ${item.location.pageThrough} 页` : '' }}
          </small>
        </header>
        <p class="reader-meta">片段 {{ item.chunkNo + 1 }}，字符 {{ item.fromOffset }}–{{ item.throughOffset }}</p>
        <pre class="reader-body">{{ item.content }}</pre>
      </article>
      <el-button v-if="body.hasMore" :loading="loading" @click="read(true)">继续阅读</el-button>
      <details class="reader-source">
        <summary>来源详情</summary>
        <p>原件摘要：{{ body.originalContentHash || '历史资料未记录' }}</p>
        <p>解析版本：{{ body.parseVersion || '历史资料未记录' }}</p>
      </details>
    </template>
  </section>
</template>

<style scoped>
.document-reader {
  display: grid;
  gap: 12px;
  padding: 14px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-surface);
  background: var(--color-surface);
}
.reader-head { display: grid; gap: 6px; }
.reader-status { display: flex; flex-wrap: wrap; gap: 6px; }
.reader-status__sep { color: var(--color-text-muted); font-size: 12px; line-height: 1.9; }
.reader-status__item {
  padding: 2px 8px;
  border: 1px solid var(--color-border);
  border-radius: 4px;
  background: var(--color-surface-raised);
  color: var(--color-text-muted);
  font-size: 12px;
  line-height: 1.6;
}
.reader-status__item.available {
  border-color: color-mix(in srgb, var(--color-success) 30%, var(--color-border));
  background: var(--color-success-soft);
  color: var(--color-success);
}
.reader-failure,
.reader-range,
.reader-meta {
  margin: 0;
  color: var(--color-text-secondary);
  font-size: 12.5px;
  line-height: 1.6;
  overflow-wrap: anywhere;
}
.reader-failure { color: var(--color-danger); }
.reader-article {
  padding-top: 12px;
  border-top: 1px solid var(--color-border);
}
.reader-article__head { display: flex; flex-wrap: wrap; align-items: baseline; gap: 6px; }
.reader-article__head strong { font-size: 14px; }
.reader-article__head small { color: var(--color-text-muted); font-size: 12px; }
.reader-body {
  margin: 6px 0 0;
  padding: 10px 12px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-control);
  background: var(--color-surface-raised);
  color: var(--color-text);
  font-size: 13px;
  line-height: 1.7;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
.reader-source { color: var(--color-text-secondary); font-size: 12.5px; }
.reader-source summary { cursor: pointer; color: var(--color-text-secondary); }
.reader-source p { margin: 6px 0 0; overflow-wrap: anywhere; }
</style>
