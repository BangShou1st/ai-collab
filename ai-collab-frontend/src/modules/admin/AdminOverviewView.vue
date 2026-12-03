<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import {
  Bell, Cpu, Plus, Setting, User,
} from '@element-plus/icons-vue'
import { adminApi } from './admin-api'
import { adminAiProviderApi, type AdminSharedAiProvider } from '../../api/admin-ai-provider-api'
import { adminNotificationApi } from '../../api/admin-notification-api'
import { systemConfigApi, type SystemConfig, type SystemRuntimeStatus } from './system-config-api'
import type { AdminUser } from './types'
import EmptyState from '../../shared/EmptyState.vue'
import PageHeader from '../../shared/PageHeader.vue'
import { providerTypeLabel } from '../ai/capability-labels'

const router = useRouter()

const loading = ref(true)
const loadFailed = ref(false)
const users = ref<AdminUser[]>([])
const providers = ref<AdminSharedAiProvider[]>([])
const unreadNotificationCount = ref(0)
const config = ref<SystemConfig | null>(null)
const runtimeStatus = ref<SystemRuntimeStatus | null>(null)

async function loadOverview(): Promise<void> {
  loading.value = true
  loadFailed.value = false
  try {
    const [userRes, providerRes, unreadRes, configRes, statusRes] = await Promise.all([
      adminApi.users(),
      adminAiProviderApi.list(),
      adminNotificationApi.unreadCount(),
      systemConfigApi.getConfig(),
      systemConfigApi.getRuntimeStatus(),
    ])
    users.value = userRes.data
    providers.value = providerRes.data
    unreadNotificationCount.value = unreadRes.data.unreadCount
    config.value = configRes.data
    runtimeStatus.value = statusRes.data
  } catch {
    loadFailed.value = true
  } finally {
    loading.value = false
  }
}

onMounted(loadOverview)
</script>

<template>
  <div class="workspace-page overview-container">
    <PageHeader title="平台概览" description="查看系统运行、账号分布与全站 AI 服务状态">
      <template #actions>
        <el-button type="primary" :icon="Plus" @click="router.push('/admin/ai-providers')">配置 AI 供应商</el-button>
        <el-button :icon="User" @click="router.push('/admin/users')">管理账号</el-button>
      </template>
    </PageHeader>

    <div v-if="loading" class="inline-notice" role="status">正在加载平台概览…</div>
    <div v-else-if="loadFailed" class="page-load-error" role="alert">
      <div class="page-load-error-copy">
        <strong>平台概览暂时无法加载</strong>
        <span>连接恢复后可以重试。</span>
      </div>
      <el-button size="small" @click="loadOverview">重试</el-button>
    </div>
    <template v-else>

    <!-- 关键核心指标 -->
    <section class="stat-grid">
      <div class="stat-card" @click="router.push('/admin/users')">
        <div class="stat-icon user-icon"><el-icon><User /></el-icon></div>
        <div class="stat-info">
          <span class="stat-label">总注册账号</span>
          <strong class="stat-value">{{ users.length }}</strong>
          <span class="stat-hint">正常 {{ users.filter(u => u.status === 'ACTIVE').length }} 人</span>
        </div>
      </div>

      <div class="stat-card" @click="router.push('/admin/ai-providers')">
        <div class="stat-icon ai-icon"><el-icon><Cpu /></el-icon></div>
        <div class="stat-info">
          <span class="stat-label">全站共享供应商</span>
          <strong class="stat-value">{{ providers.filter(p => p.isShared).length }}</strong>
          <span class="stat-hint">已配置 {{ providers.length }} 个</span>
        </div>
      </div>

      <div class="stat-card" @click="router.push('/admin/notifications')">
        <div class="stat-icon alert-icon"><el-icon><Bell /></el-icon></div>
        <div class="stat-info">
          <span class="stat-label">未读管理通知</span>
          <strong class="stat-value" :class="{ 'has-unread': unreadNotificationCount > 0 }">
            {{ unreadNotificationCount }}
          </strong>
          <span class="stat-hint">{{ unreadNotificationCount > 0 ? '需处理事件' : '暂无异常' }}</span>
        </div>
      </div>

      <div class="stat-card" :class="{ 'is-maintenance': config?.systemMaintenanceMode }" @click="router.push('/admin/settings')">
        <div class="stat-icon setting-icon" :class="{ 'is-maintenance': config?.systemMaintenanceMode }"><el-icon><Setting /></el-icon></div>
        <div class="stat-info">
          <span class="stat-label">运行模式</span>
          <strong class="stat-value status-text" :class="{ 'has-unread': config?.systemMaintenanceMode }">
            {{ config?.systemMaintenanceMode ? '维护停站中' : '正常服务' }}
          </strong>
          <span class="stat-hint">
            {{ config?.systemMaintenanceMode
              ? (config?.systemMaintenanceMessage || '普通用户已拦截，点击关闭')
              : (config?.publicRegistrationEnabled ? '开放注册' : '邀请制') }}
          </span>
        </div>
      </div>
    </section>

    <!-- 核心板块与快速管理 -->
    <div class="dashboard-columns">
      <!-- 平台功能就绪状态 -->
      <el-card class="content-card" shadow="never">
        <template #header>
          <div class="card-title-bar">
            <strong>核心服务状态</strong>
            <el-tag :type="config?.systemMaintenanceMode ? 'danger' : 'success'" size="small">
              {{ config?.systemMaintenanceMode ? '维护模式' : '健康运行' }}
            </el-tag>
          </div>
        </template>
        <div class="feature-status-list">
          <div class="feature-row">
            <span class="feature-name">协作 Agent 引擎</span>
            <el-tag :type="config?.agentEnabled ? 'success' : 'info'" size="small">
              {{ config?.agentEnabled ? '已启用' : '已停用' }}
            </el-tag>
          </div>
          <div class="feature-row">
            <span class="feature-name">AI 对话问答</span>
            <el-tag :type="config?.chatEnabled ? 'success' : 'info'" size="small">
              {{ config?.chatEnabled ? '已启用' : '已停用' }}
            </el-tag>
          </div>
          <div class="feature-row">
            <span class="feature-name">RAG 语义阈值</span>
            <span class="feature-val">{{ config?.ragRetrievalThreshold ?? 0.55 }}（最大 {{ config?.ragMaxSources ?? 12 }} 源）</span>
          </div>
        </div>
      </el-card>

      <!-- 共享 AI 供应商摘要 -->
      <el-card class="content-card" shadow="never">
        <template #header>
          <div class="card-title-bar">
            <strong>全站 AI 供应商</strong>
            <el-button text type="primary" size="small" @click="router.push('/admin/ai-providers')">管理全部 →</el-button>
          </div>
        </template>
        <EmptyState
          v-if="providers.length === 0"
          compact
          title="暂未配置 AI 供应商"
          description="添加供应商并完成连接测试后，可发布为全站共享模型。"
        />
        <div v-else class="provider-mini-list">
          <div v-for="item in providers.slice(0, 4)" :key="item.id" class="provider-mini-item">
            <div class="item-left">
              <strong>{{ item.name }}</strong>
              <small>{{ item.modelName }} · {{ providerTypeLabel(item.providerType) }}</small>
            </div>
            <div class="item-right">
              <el-tag v-if="item.isShared" type="success" size="small">全站共享</el-tag>
              <el-tag v-else type="info" size="small">私有</el-tag>
            </div>
          </div>
        </div>
      </el-card>
    </div>
    </template>
  </div>
</template>

<style scoped>
.overview-container { display: flex; flex-direction: column; gap: 16px; }

/* 统计卡片栅格 */
.stat-grid {
  display: grid;
  grid-template-columns: repeat(4, 1fr);
  gap: 16px;
  margin-bottom: 0;
}
.stat-card {
  background: var(--color-surface-raised);
  border: 1px solid var(--el-border-color-lighter, var(--color-border));
  border-radius: 12px;
  padding: 18px 20px;
  display: flex;
  align-items: center;
  gap: 16px;
  cursor: pointer;
  transition: all 0.2s ease;
}
.stat-card:hover {
  border-color: var(--color-primary);
  background: var(--color-surface);
}
.stat-icon {
  width: 44px;
  height: 44px;
  border-radius: 10px;
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 22px;
  flex-shrink: 0;
}
.user-icon { background: var(--color-primary-soft); color: var(--color-primary); }
.ai-icon { background: var(--color-info-soft); color: var(--color-info); }
.alert-icon { background: var(--color-danger-soft); color: var(--color-danger); }
.setting-icon { background: var(--color-success-soft); color: var(--color-success); }
.setting-icon.is-maintenance { background: var(--color-danger-soft); color: var(--color-danger); }
.stat-card.is-maintenance { border-color: var(--color-danger); background: var(--color-danger-soft); }

.stat-info {
  display: flex;
  flex-direction: column;
}
.stat-label {
  font-size: 12px;
  color: var(--color-text-secondary);
  font-weight: 500;
}
.stat-value {
  font-size: 22px;
  font-weight: 700;
  color: var(--color-text);
  margin: 2px 0;
}
.stat-value.has-unread {
  color: var(--color-danger);
}
.stat-value.status-text {
  font-size: 18px;
}
.stat-hint {
  font-size: 11px;
  color: var(--color-text-muted);
}

/* 左右分栏 */
.dashboard-columns {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 20px;
}
.content-card {
  border-radius: 12px;
  border: 1px solid var(--el-border-color-lighter, var(--color-border));
}
.card-title-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
}
.feature-status-list {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.feature-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 8px 0;
  border-bottom: 1px solid var(--color-surface-raised);
}
.feature-row:last-child {
  border-bottom: none;
}
.feature-name {
  font-size: 13px;
  color: var(--color-text-secondary);
}
.feature-val {
  font-size: 13px;
  color: var(--color-text-secondary);
  font-weight: 500;
}

.provider-mini-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.provider-mini-item {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 10px 12px;
  background: var(--color-surface-raised);
  border-radius: 8px;
}
.item-left {
  display: flex;
  flex-direction: column;
}
.item-left strong {
  font-size: 13px;
  color: var(--color-text);
}
.item-left small {
  font-size: 11px;
  color: var(--color-text-secondary);
  margin-top: 2px;
}
@media (max-width: 1024px) {
  .stat-grid {
    grid-template-columns: repeat(2, 1fr);
  }
  .dashboard-columns {
    grid-template-columns: 1fr;
  }
}

@media (max-width: 640px) {
  .stat-grid {
    grid-template-columns: 1fr;
  }
}
</style>
