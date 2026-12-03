<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage } from 'element-plus'
import { showApiError } from '../../api/api-result'
import { projectActivityApi } from './project-activity-api'
import { projectEventLabel } from './project-activity-labels'
import EmptyState from '../../shared/EmptyState.vue'
import PageHeader from '../../shared/PageHeader.vue'
import type { ProjectFeedItem, ProjectPresence } from './project-activity-types'

const route = useRoute()
const projectId = route.params.projectId as string

const items = ref<ProjectFeedItem[]>([])
const presence = ref<ProjectPresence | null>(null)
const unreadCount = ref(0)
const loading = ref(false)
const loadingMore = ref(false)
const hasMore = ref(true)
const cursor = ref<string | null>(null)
const pageSize = 20

const onlineHint = computed(() => {
  if (!presence.value) return '在线状态读取中'
  const dau = presence.value.dailyActive
  const approximate = presence.value.dailyActiveApproximate ? '（近似值）' : ''
  return `在线 ${presence.value.onlineCount} 人 · 今日活跃 ${dau}${approximate}`
})

async function loadFirstPage(): Promise<void> {
  loading.value = true
  cursor.value = null
  hasMore.value = true
  try {
    const result = await projectActivityApi.feed(projectId, null, pageSize)
    items.value = result.data.items
    cursor.value = result.data.nextCursor
    hasMore.value = result.data.hasMore
  } catch (error) {
    showApiError(error, '项目动态加载', '暂时无法加载项目动态')
  } finally {
    loading.value = false
  }
}

async function loadMore(): Promise<void> {
  if (loadingMore.value || !hasMore.value || !cursor.value) return
  loadingMore.value = true
  try {
    const result = await projectActivityApi.feed(projectId, cursor.value, pageSize)
    items.value = [...items.value, ...result.data.items]
    cursor.value = result.data.nextCursor
    hasMore.value = result.data.hasMore
  } catch (error) {
    showApiError(error, '更多动态加载', '暂时无法加载更多动态')
  } finally {
    loadingMore.value = false
  }
}

async function markRead(): Promise<void> {
  try {
    await projectActivityApi.markRead(projectId)
    unreadCount.value = 0
    ElMessage.success('已全部标为已读')
  } catch (error) {
    showApiError(error, '未读清零', '暂时无法清零未读')
  }
}

async function refresh(): Promise<void> {
  // 刷新必须同时更新动态与协作元数据：只重载列表会让新事件后的未读标签
  // 停留在旧值，用户看不到「标为已读」入口。
  await Promise.all([loadFirstPage(), loadMeta()])
}

async function loadMeta(): Promise<void> {
  try {
    const [unread, presenceResult] = await Promise.all([
      projectActivityApi.unreadCount(projectId),
      projectActivityApi.presence(projectId),
    ])
    unreadCount.value = unread.data.count
    presence.value = presenceResult.data
  } catch (error) {
    showApiError(error, '协作状态加载', '暂时无法加载协作状态')
  }
}

onMounted(() => {
  loadFirstPage()
  loadMeta()
})
</script>

<template>
  <main class="workspace-page">
    <PageHeader
      title="项目动态"
      description="按时间追踪项目任务、文档和成员变更。"
    >
      <template #actions>
        <el-tag v-if="unreadCount > 0" type="danger" effect="dark">{{ unreadCount }} 条未读</el-tag>
        <el-button v-if="unreadCount > 0" @click="markRead">标为已读</el-button>
        <el-button :loading="loading" @click="refresh">刷新</el-button>
      </template>
    </PageHeader>

    <div class="inline-notice activity-presence" role="status">
      <span class="status-dot run" />
      <span>{{ onlineHint }}</span>
    </div>

    <el-card shadow="never">
      <div v-if="loading && items.length === 0" class="inline-notice timeline-loading" role="status">
        <span class="status-dot run" />
        <span>正在加载项目动态…</span>
      </div>
      <EmptyState
        v-else-if="items.length === 0"
        compact
        title="暂无项目动态"
        description="成员在项目里的操作会按时间出现在这里。"
      />
      <el-timeline v-else>
        <el-timeline-item
          v-for="item in items"
          :key="item.eventId"
          :timestamp="new Date(item.occurredAtMillis).toLocaleString()"
          placement="top"
        >
          <div class="activity-item">
            <el-tag size="small" effect="plain">{{ projectEventLabel(item.eventType) }}</el-tag>
            <span class="activity-title">{{ item.title }}</span>
          </div>
        </el-timeline-item>
      </el-timeline>

      <div v-if="items.length > 0" class="activity-actions">
        <el-button
          v-if="hasMore"
          :loading="loadingMore"
          @click="loadMore"
        >
          加载更多
        </el-button>
      </div>
    </el-card>
  </main>
</template>

<style scoped>
.activity-presence {
  margin-bottom: 16px;
}

.timeline-loading {
  margin-bottom: 4px;
}

.activity-title {
  color: var(--color-text);
  font-size: 14px;
}

.activity-item {
  display: flex;
  align-items: center;
  gap: 8px;
}

.activity-actions {
  display: flex;
  justify-content: center;
  padding-top: 8px;
}
</style>
