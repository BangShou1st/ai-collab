<script setup lang="ts">
import { computed } from 'vue'
import SemanticDiff from '../../shared/SemanticDiff.vue'
import { presentApproval } from './approval-presentation'
import type { AgentApproval } from './types'
import type { ProjectMember } from '../project/types'
const props = defineProps<{ approval: AgentApproval; members?: ProjectMember[]; busyAction?: 'approve' | 'reject' | null }>()
const emit = defineEmits<{ (event: 'approve', value: AgentApproval): void; (event: 'reject', value: AgentApproval): void }>()

/** 根据 assigneeId 查找负责人显示名称 */
function resolveAssignee(approval: AgentApproval, memberList?: ProjectMember[]): string | null {
  if (!memberList?.length) return null
  const diff = approval.diff as Record<string, unknown> | undefined
  const after = diff?.after as Record<string, unknown> | undefined
  const args = approval.arguments as Record<string, unknown> | undefined
  const source = after ?? args ?? {}
  const assigneeId = source.assigneeId as string | undefined
  if (!assigneeId) return null
  const member = memberList.find(m => m.userId === assigneeId)
  return member?.displayName ?? null
}

const presentation = computed(() => {
  const p = presentApproval(props.approval)
  // 用成员列表解析的名称覆盖"已指定"
  const resolved = resolveAssignee(props.approval, props.members)
  if (resolved) {
    p.fields = p.fields.map(f => f.label === '负责人' ? { ...f, value: resolved } : f)
  }
  return p
})
const hasRevision = computed(() => props.approval.revision > 1)
const isUpdate = computed(() => props.approval.toolName.startsWith('update_')
  || Boolean(props.approval.diff?.before && typeof props.approval.diff.before === 'object'))
const summaryFields = computed(() => presentation.value.fields.filter(field => field.label !== '说明'))
const description = computed(() => presentation.value.fields.find(field => field.label === '说明')?.value ?? '')

/** 过滤掉 null/undefined 值，只保留有意义的字段 */
function cleanDiff(diff: Record<string, unknown>): Record<string, unknown> {
  const out: Record<string, unknown> = {}
  for (const [k, v] of Object.entries(diff)) {
    if (v === null || v === undefined) continue
    if (typeof v === 'object' && !Array.isArray(v) && v !== null) {
      const nested = cleanDiff(v as Record<string, unknown>)
      if (Object.keys(nested).length > 0) out[k] = nested
    } else {
      out[k] = v
    }
  }
  return out
}
const cleanedDiff = computed(() => {
  if (!props.approval.diff) return null
  const cleaned = cleanDiff(props.approval.diff)
  return Object.keys(cleaned).length > 0 ? cleaned : null
})
</script>

<template>
  <el-card class="approval">
    <template #header>
      <div class="approval-header">
        <strong>{{ presentation.actionLabel }}</strong>
        <div class="approval-tags">
          <el-tag v-if="hasRevision" type="info">修订 #{{ approval.revision }}</el-tag>
          <el-tag>{{ presentation.statusLabel }}</el-tag>
        </div>
      </div>
    </template>
    <template v-if="isUpdate">
      <SemanticDiff v-if="cleanedDiff" :diff="cleanedDiff" :show-raw-details="false" />
      <dl v-else><template v-for="field in summaryFields" :key="field.label"><dt>{{ field.label }}</dt><dd>{{ field.value }}</dd></template></dl>
    </template>
    <template v-else>
      <dl><template v-for="field in summaryFields" :key="field.label"><dt>{{ field.label }}</dt><dd>{{ field.value }}</dd></template></dl>
      <details v-if="description" class="approval__description">
        <summary>{{ description }}</summary>
        <p>{{ description }}</p>
      </details>
    </template>
    <details v-if="approval.diff && Object.keys(approval.diff).length" class="approval__technical-details">
      <summary>技术详情</summary>
      <pre>{{ JSON.stringify(approval.diff, null, 2) }}</pre>
    </details>
    <p>处理期限：{{ new Date(approval.expiresAt).toLocaleString('zh-CN') }}</p>
    <div v-if="approval.status === 'PENDING'">
      <!-- 提交期间批准、拒绝同时禁用；loading 只出现在实际提交的按钮上，防止重复提交。 -->
      <el-button type="success" :loading="busyAction === 'approve'" :disabled="Boolean(busyAction)" @click="emit('approve', approval)">批准并执行</el-button>
      <el-button :loading="busyAction === 'reject'" :disabled="Boolean(busyAction)" @click="emit('reject', approval)">拒绝</el-button>
    </div>
  </el-card>
</template>

<style scoped>
.approval { margin-bottom: 12px; border: 1px solid var(--color-border); border-radius: var(--radius-surface); background: var(--color-surface-raised); box-shadow: var(--shadow-card); }
.approval :deep(.el-card__header) { display: flex; justify-content: space-between; padding: 10px 14px; border-bottom: 1px solid var(--color-border); background: var(--color-surface); }
.approval :deep(.el-card__body) { padding: 12px 14px; }
.approval-header { display: flex; align-items: center; gap: 8px; }
.approval-tags { display: flex; gap: 4px; }
dl { display: grid; grid-template-columns: 120px minmax(0, 1fr); gap: 8px 16px; margin: 0 0 14px; }
dt, p { color: var(--color-text-secondary); }
dd { margin: 0; font-weight: 600; }
p { font-size: 13px; }
.approval__description { margin: -4px 0 14px; }
.approval__description summary { color: var(--color-text-primary); cursor: pointer; display: -webkit-box; -webkit-box-orient: vertical; -webkit-line-clamp: 3; overflow: hidden; }
.approval__description[open] summary { display: block; }
.approval__description p { margin: 8px 0 0; white-space: pre-wrap; overflow-wrap: anywhere; }
.approval__technical-details { margin: 12px 0; padding: 8px; border-radius: var(--radius-control); background: var(--color-surface); font-size: 12px; }
.approval__technical-details summary { cursor: pointer; color: var(--color-text-secondary); }
.approval__technical-details pre { max-height: 240px; overflow: auto; margin: 8px 0 0; white-space: pre-wrap; overflow-wrap: anywhere; }
</style>
