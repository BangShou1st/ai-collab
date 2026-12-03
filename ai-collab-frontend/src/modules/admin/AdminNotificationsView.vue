<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { Check, Finished, Refresh, Right } from '@element-plus/icons-vue'
import { showApiError } from '../../api/api-result'
import { adminNotificationApi, type AdminNotification } from '../../api/admin-notification-api'
import { useAdminNotificationStore } from '../../stores/admin-notification-store'
import EmptyState from '../../shared/EmptyState.vue'
import PageHeader from '../../shared/PageHeader.vue'

const router = useRouter()
const notificationStore = useAdminNotificationStore()

const loading = ref(false)
const loadFailed = ref(false)
const notifications = ref<AdminNotification[]>([])
const filterTab = ref<'unread' | 'all'>('unread')

const filteredList = computed(() => {
  if (filterTab.value === 'unread') {
    return notifications.value.filter((n) => !n.isRead)
  }
  return notifications.value
})

const unreadCount = computed(() => notificationStore.unreadCount)

async function loadNotifications(): Promise<void> {
  loading.value = true
  loadFailed.value = false
  try {
    const res = await adminNotificationApi.list(false, 100)
    notifications.value = res.data
    try {
      await notificationStore.fetchUnreadCount()
    } catch {
      notificationStore.setUnreadCount(notifications.value.filter((n) => !n.isRead).length)
    }
  } catch (err) {
    loadFailed.value = true
    showApiError(err, '管理通知加载')
  } finally {
    loading.value = false
  }
}

async function markRead(item: AdminNotification): Promise<void> {
  if (item.isRead) return
  try {
    await adminNotificationApi.markAsRead(item.id)
    item.isRead = true
    notificationStore.decrementUnread()
  } catch (err) {
    showApiError(err, '标记已读')
  }
}

async function markAllRead(): Promise<void> {
  try {
    await adminNotificationApi.markAllAsRead()
    notifications.value.forEach((n) => (n.isRead = true))
    notificationStore.setUnreadCount(0)
    ElMessage.success('已全部标记为已读')
  } catch (err) {
    showApiError(err, '批量标记已读')
  }
}

async function handleAction(item: AdminNotification): Promise<void> {
  await markRead(item)
  if (item.targetPath) {
    await router.push(item.targetPath)
  }
}

function categoryLabel(cat: string): string {
  switch (cat) {
    case 'AI_PROVIDER': return 'AI 供应商'
    case 'EMBEDDING': return '向量索引'
    case 'ACCOUNT': return '账号安全'
    case 'MAINTENANCE': return '系统维护'
    default: return '系统通知'
  }
}

function formatTime(iso: string): string {
  try {
    const d = new Date(iso)
    return d.toLocaleString('zh-CN', {
      month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit',
    })
  } catch {
    return iso
  }
}

onMounted(loadNotifications)
</script>

<template>
  <div class="workspace-page notifications-container">
    <PageHeader title="系统通知中心" description="集中处理平台通知、模型发布提醒与系统异常告警">
      <template #actions>
        <el-button :icon="Refresh" @click="loadNotifications">刷新</el-button>
        <el-button
          type="primary"
          plain
          :icon="Finished"
          :disabled="unreadCount === 0"
          @click="markAllRead"
        >
          全部标为已读
        </el-button>
      </template>
    </PageHeader>

    <!-- 筛选 Tab -->
    <div class="filter-tab-bar">
      <el-radio-group v-model="filterTab" size="default">
        <el-radio-button value="unread">
          未读事件 ({{ unreadCount }})
        </el-radio-button>
        <el-radio-button value="all">
          全部历史 ({{ notifications.length }})
        </el-radio-button>
      </el-radio-group>
    </div>

    <!-- 通知列表 -->
    <div v-loading="loading" class="notification-list-area">
      <div v-if="loadFailed" class="state-panel state-panel--error" role="alert">
        <div>
          <strong>通知加载失败</strong>
          <span>当前状态未知，请重试。</span>
        </div>
        <el-button size="small" @click="loadNotifications">重试</el-button>
      </div>

      <EmptyState
        v-else-if="filteredList.length === 0 && !loading"
        :title="filterTab === 'unread' ? '暂无未读事件' : '暂无系统通知'"
        :description="filterTab === 'unread' ? '系统运行平稳；新事件会在这里提醒。' : '平台运行、模型发布与异常告警会记录在此。'"
      />

      <div v-else-if="!loadFailed" class="notification-stack">
        <div
          v-for="item in filteredList"
          :key="item.id"
          class="notification-card"
          :class="{ 'is-unread': !item.isRead, [`level-${item.level.toLowerCase()}`]: true }"
        >
          <div class="card-left">
            <div class="tag-row">
              <el-tag
                size="small"
                :type="item.level === 'ERROR' ? 'danger' : (item.level === 'WARNING' ? 'warning' : 'primary')"
                effect="plain"
              >
                {{ item.level === 'ERROR' ? '异常告警' : (item.level === 'WARNING' ? '重要提醒' : '通知') }}
              </el-tag>
              <el-tag size="small" effect="plain">{{ categoryLabel(item.category) }}</el-tag>
              <span class="time-stamp">{{ formatTime(item.createdAt) }}</span>
            </div>
            <h3 class="event-title">{{ item.title }}</h3>
            <p v-if="item.content" class="event-content">{{ item.content }}</p>
          </div>

          <div class="card-right">
            <el-button
              v-if="item.targetPath"
              type="primary"
              size="small"
              text
              :icon="Right"
              @click="handleAction(item)"
            >
              前往处理
            </el-button>
            <el-button
              v-if="!item.isRead"
              size="small"
              text
              :icon="Check"
              @click="markRead(item)"
            >
              标为已读
            </el-button>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.notifications-container { display: flex; flex-direction: column; gap: 14px; }

.filter-tab-bar {
  padding: 10px 12px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-card);
  background: var(--color-surface);
}

.state-panel {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  padding: 14px 16px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-card);
  background: var(--color-surface-raised);
}
.state-panel--error {
  border-color: var(--color-danger-border);
  background: var(--color-danger-soft);
}
.state-panel strong {
  display: block;
  color: var(--color-text);
}
.state-panel span {
  display: block;
  margin-top: 2px;
  color: var(--color-text-secondary);
  font-size: 12px;
}

.notification-stack {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.notification-card {
  background: var(--color-surface-raised);
  border: 1px solid var(--el-border-color-lighter, var(--color-border));
  border-radius: 10px;
  padding: 16px 20px;
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 16px;
  transition: all 0.15s ease;
}
.notification-card.is-unread {
  background: var(--color-surface-raised);
  border-color: var(--color-primary);
}
.notification-card.is-unread.level-error {
  border-color: var(--color-danger);
  background: var(--color-danger-soft);
}
.notification-card.is-unread.level-warning {
  border-color: var(--color-warning);
  background: var(--color-warning-soft);
}

.card-left {
  flex: 1;
  min-width: 0;
}
.tag-row {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 8px;
}
.time-stamp {
  font-size: 12px;
  color: var(--color-text-muted);
  margin-left: 4px;
}
.event-title {
  font-size: 15px;
  font-weight: 600;
  color: var(--color-text);
  margin: 0 0 4px;
}
.event-content {
  font-size: 13px;
  color: var(--color-text-secondary);
  margin: 0;
  line-height: 1.5;
}

.card-right {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}

@media (max-width: 640px) {
  .notification-card {
    flex-direction: column;
    align-items: flex-start;
  }
  .card-right {
    width: 100%;
    justify-content: flex-end;
    margin-top: 8px;
  }
}
</style>
