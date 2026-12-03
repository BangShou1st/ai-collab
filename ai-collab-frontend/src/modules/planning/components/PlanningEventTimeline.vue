<script setup lang="ts">
import type { TaskPlanEvent } from '../types'
import { eventLabel } from '../planning-labels'

const props = defineProps<{
  events: TaskPlanEvent[]
}>()

const formatTime = (ts: string | null) => {
  if (!ts) return ''
  return new Date(ts).toLocaleString('zh-CN')
}

const formatEventDescription = (event: TaskPlanEvent) => {
  const { eventType, changedFields, changedTargets, issueCodes, comment } = event

  // 如果有用户自定义的comment，优先显示
  if (comment && comment.trim()) {
    return comment.trim()
  }

  // 简化显示：根据事件类型返回简洁描述
  if (eventType === 'PLAN_GENERATED' || eventType === 'PLAN_GENERATED_WITH_ISSUES') {
    return 'AI 生成了规划'
  }
  if (eventType === 'PARTIAL_REPAIR' || eventType === 'TASK_PLAN_PARTIAL_REGENERATED') {
    return `AI 重新生成了 ${changedTargets.length} 个任务`
  }
  if (eventType === 'TASK_PLAN_USER_EDITED') {
    // 统计实际修改的字段数量（去重后）
    const uniqueFields = new Set(changedFields.map(f => {
      // 提取最后一个段作为字段名
      const lastDot = f.lastIndexOf('.')
      return lastDot === -1 ? f : f.substring(lastDot + 1)
    }))
    return `用户修改了 ${uniqueFields.size} 个字段`
  }
  if (eventType === 'TASK_PLAN_REGENERATED') {
    return 'AI 重新生成了整个规划'
  }
  if (eventType === 'TASK_PLAN_CONFIRMED') {
    return '规划已确认并创建任务'
  }
  if (eventType === 'TASK_PLAN_VERSION_SAVED') {
    return '规划新版本已保存'
  }

  // 默认显示变更统计
  if (changedFields.length > 0) {
    const uniqueFields = new Set(changedFields.map(f => {
      const lastDot = f.lastIndexOf('.')
      return lastDot === -1 ? f : f.substring(lastDot + 1)
    }))
    return `更新了 ${uniqueFields.size} 个字段`
  }
  return ''
}
</script>

<template>
  <div class="event-timeline" v-if="events.length > 0">
    <h4>变更记录</h4>
    <div class="event-list">
      <div v-for="event in events" :key="event.id" class="event-item">
        <div class="event-dot"></div>
        <div class="event-content">
          <span class="event-label">{{ eventLabel(event.eventType) }}</span>
          <span class="event-time">{{ formatTime(event.createdAt) }}</span>
          <div class="event-description" v-if="formatEventDescription(event)">
            {{ formatEventDescription(event) }}
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.event-timeline h4 {
  margin: 0 0 12px 0;
  font-size: 14px;
  color: var(--color-text-secondary);
}
.event-list {
  display: flex;
  flex-direction: column;
  gap: 0;
}
.event-item {
  display: flex;
  gap: 10px;
  align-items: flex-start;
  padding: 7px 8px;
  border-bottom: 1px solid var(--color-border);
}
.event-item:last-child {
  border-bottom: 0;
}
.event-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--color-text-muted);
  margin-top: 7px;
  flex-shrink: 0;
}
.event-content {
  display: flex;
  flex-direction: column;
  gap: 1px;
  min-width: 0;
}
.event-label {
  color: var(--color-text);
  font-size: 13px;
  font-weight: 550;
}
.event-time {
  font-size: 11.5px;
  color: var(--color-text-muted);
}
.event-description {
  font-size: 12.5px;
  color: var(--color-text-secondary);
}
</style>
