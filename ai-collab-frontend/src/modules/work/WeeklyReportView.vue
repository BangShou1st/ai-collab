<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { showApiError } from '../../api/api-result'
import EmptyState from '../../shared/EmptyState.vue'
import PageHeader from '../../shared/PageHeader.vue'
import { projectApi } from '../project/project-api'
import type { Project } from '../project/types'
import { reportApi, type WeeklyReport } from './report-api'

const route = useRoute()
const projectId = computed(() => String(route.params.projectId ?? ''))

const report = ref<WeeklyReport | null>(null)
const loading = ref(false)
const loadError = ref(false)
const project = ref<Project | null>(null)

// 报告周期：默认本周（周一起始，含今天），支持上/下周切换
const periodStart = ref('')
const periodEnd = ref('')

function toIsoDate(date: Date): string {
  const y = date.getFullYear()
  const m = String(date.getMonth() + 1).padStart(2, '0')
  const d = String(date.getDate()).padStart(2, '0')
  return `${y}-${m}-${d}`
}

function setPeriodFor(anchor: Date): void {
  const day = anchor.getDay()
  const mondayOffset = day === 0 ? -6 : 1 - day
  const monday = new Date(anchor)
  monday.setDate(anchor.getDate() + mondayOffset)
  const sunday = new Date(monday)
  sunday.setDate(monday.getDate() + 6)
  periodStart.value = toIsoDate(monday)
  periodEnd.value = toIsoDate(sunday)
}

function shiftPeriod(weeks: number): void {
  const anchor = new Date(`${periodStart.value}T00:00:00`)
  anchor.setDate(anchor.getDate() + weeks * 7)
  setPeriodFor(anchor)
  void load()
}

setPeriodFor(new Date())

// 请求令牌：快速切换项目时旧请求不得覆盖新项目的数据
let requestSeq = 0

async function load(): Promise<void> {
  const token = ++requestSeq
  const pid = projectId.value
  if (!pid) return
  loading.value = true
  loadError.value = false
  try {
    const [result, projectResult] = await Promise.all([
      reportApi.weeklyReport(pid, periodStart.value, periodEnd.value),
      projectApi.get(pid),
    ])
    if (token !== requestSeq || pid !== projectId.value) return
    report.value = result.data
    project.value = projectResult.data
  } catch (error) {
    if (token !== requestSeq) return
    loadError.value = true
    showApiError(error, '项目周报加载')
  } finally {
    if (token === requestSeq) loading.value = false
  }
}

function formatRate(rate: number | null): string {
  if (rate === null) return '—'
  return (rate * 100).toFixed(1) + '%'
}

function formatDateRange(start?: string, end?: string): string {
  if (start && end) return `${start} ~ ${end}`
  if (start) return `${start} 起`
  if (end) return `截至 ${end}`
  return ''
}

watch(projectId, () => { void load() })
onMounted(() => { void load() })
</script>

<template>
  <main class="workspace-page">
    <PageHeader
      title="项目周报"
      description="本周任务与里程碑统计；AI 撰写周报请使用协作 Agent"
    >
      <template #actions>
        <div class="period-controls">
          <el-button :disabled="loading" @click="shiftPeriod(-1)">上一周</el-button>
          <el-button :disabled="loading" @click="shiftPeriod(1)">下一周</el-button>
          <el-button :loading="loading" @click="load">刷新</el-button>
        </div>
      </template>
    </PageHeader>
    <section v-loading="loading" class="report-container">
      <el-result
        v-if="!loading && loadError && !report"
        icon="error"
        title="项目周报加载失败"
        sub-title="网络或服务异常，可能是临时问题"
      >
        <template #extra>
          <el-button type="primary" @click="load">重试</el-button>
        </template>
      </el-result>
      <EmptyState
        v-else-if="!loading && !report"
        compact
        title="暂无报告数据"
        description="当前周期还没有可汇总的任务与里程碑记录。"
      />
      <template v-else-if="report">
        <div v-if="report.startDate || report.endDate" class="period-banner" role="status">
          报告周期：{{ formatDateRange(report.startDate, report.endDate) }}
        </div>

        <el-card class="stats-card">
          <template #header>
            <h3>本期变化</h3>
          </template>
          <div class="stats-grid">
            <div class="stat-item">
              <span class="stat-value primary">{{ report.periodStats?.createdInPeriod ?? '—' }}</span>
              <span class="stat-label">本期新建任务</span>
            </div>
            <div class="stat-item">
              <span class="stat-value success">{{ report.periodStats?.completedInPeriod ?? '—' }}</span>
              <span class="stat-label">本期完成任务</span>
            </div>
            <div class="stat-item">
              <span class="stat-value">{{ report.periodStats?.milestoneCreatedInPeriod ?? '—' }}</span>
              <span class="stat-label">本期新建里程碑</span>
            </div>
            <div class="stat-item">
              <span class="stat-value">{{ report.periodStats?.milestoneCompletedInPeriod ?? '—' }}</span>
              <span class="stat-label">本期完成里程碑</span>
            </div>
          </div>
          <p class="period-note">
            本期变化按任务与里程碑事件记录还原，口径细节见下方数据说明。
          </p>
        </el-card>

        <el-card class="stats-card">
          <template #header>
            <h3>累计状态快照（截至报告生成时刻）</h3>
          </template>
          <div class="stats-grid">
            <div class="stat-item">
              <span class="stat-value">{{ report.taskStats.totalTasks }}</span>
              <span class="stat-label">任务总数（不含取消）</span>
            </div>
            <div class="stat-item">
              <span class="stat-value success">{{ report.taskStats.completedTasks }}</span>
              <span class="stat-label">已完成</span>
            </div>
            <div class="stat-item">
              <span class="stat-value primary">{{ report.taskStats.inProgressTasks }}</span>
              <span class="stat-label">进行中</span>
            </div>
            <div class="stat-item">
              <span class="stat-value danger">{{ report.taskStats.overdueTasks }}</span>
              <span class="stat-label">逾期</span>
            </div>
            <div v-if="report.taskStats.canceledTasks !== undefined" class="stat-item">
              <span class="stat-value">{{ report.taskStats.canceledTasks }}</span>
              <span class="stat-label">已取消（不计完成率）</span>
            </div>
            <div class="stat-item">
              <span class="stat-value">{{ formatRate(report.taskStats.completionRate) }}</span>
              <span class="stat-label" title="分母不含已取消任务">完成率</span>
            </div>
          </div>
        </el-card>

        <el-card class="stats-card">
          <template #header>
            <h3>里程碑状态</h3>
          </template>
          <div class="stats-grid">
            <div class="stat-item">
              <span class="stat-value">{{ report.milestoneStats.totalMilestones }}</span>
              <span class="stat-label">总里程碑</span>
            </div>
            <div class="stat-item">
              <span class="stat-value success">{{ report.milestoneStats.completedMilestones }}</span>
              <span class="stat-label">已完成</span>
            </div>
            <div class="stat-item">
              <span class="stat-value primary">{{ report.milestoneStats.upcomingMilestones }}</span>
              <span class="stat-label">即将到期{{ report.milestoneStats.dueSoonWindowDays ? `（${report.milestoneStats.dueSoonWindowDays} 天内）` : '' }}</span>
            </div>
            <div class="stat-item">
              <span class="stat-value danger">{{ report.milestoneStats.overdueMilestones }}</span>
              <span class="stat-label">已逾期</span>
            </div>
          </div>
        </el-card>

        <el-card v-if="report.topContributors.length > 0" class="stats-card">
          <template #header>
            <h3>贡献者</h3>
          </template>
          <div class="contributors-list">
            <div v-for="contributor in report.topContributors" :key="contributor.displayName" class="contributor-item">
              <span class="contributor-name">{{ contributor.displayName }}</span>
              <span class="contributor-stats">本期新建 {{ contributor.createdInPeriod ?? 0 }} · 本期完成 {{ contributor.completedInPeriod ?? 0 }}</span>
            </div>
          </div>
        </el-card>

        <el-card v-if="report.highlights.length > 0" class="stats-card">
          <template #header>
            <h3>亮点</h3>
          </template>
          <ul class="list-items">
            <li v-for="(highlight, index) in report.highlights" :key="index" class="highlight-item">
              {{ highlight }}
            </li>
          </ul>
        </el-card>

        <el-card v-if="report.risks.length > 0" class="stats-card">
          <template #header>
            <h3>风险</h3>
          </template>
          <ul class="list-items">
            <li v-for="(risk, index) in report.risks" :key="index" class="risk-item">
              {{ risk }}
            </li>
          </ul>
        </el-card>

        <el-card v-if="report.notes && report.notes.length > 0" class="stats-card notes-card">
          <template #header>
            <h3>数据说明</h3>
          </template>
          <ul class="list-items notes-list">
            <li v-for="(note, index) in report.notes" :key="index" class="note-item">
              {{ note }}
            </li>
          </ul>
        </el-card>
      </template>
    </section>
  </main>
</template>

<style scoped>
.report-container {
  display: grid;
  gap: 16px;
  min-width: 0;
}

.period-controls {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}

.period-banner {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 12px;
  margin-bottom: 16px;
  padding: 10px 14px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-control);
  background: var(--color-surface);
  font-size: 14px;
  font-weight: 500;
}

.period-note {
  margin: 14px 0 0;
  padding-top: 12px;
  border-top: 1px solid var(--color-border);
  font-size: 12px;
  color: var(--color-text-muted);
  line-height: 1.6;
}

.notes-card .notes-list .note-item {
  color: var(--color-text-secondary);
  overflow-wrap: anywhere;
}

.stats-card {
  min-width: 0;
  margin-bottom: 0;
}

.stats-card.el-card :deep(.el-card__header) {
  padding: 14px 20px 8px;
  border-bottom: 1px solid var(--color-border);
}

.stats-card.el-card :deep(.el-card__body) {
  padding: 14px 20px 18px;
}

.stats-card h3 {
  margin: 0;
  font-size: 15px;
  font-weight: 650;
  line-height: 1.4;
}

.stats-card .stats-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(132px, 1fr));
  gap: 16px 20px;
  border: 0;
  border-radius: 0;
  background: transparent;
  overflow: visible;
}

.stats-card .stat-item {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 4px;
  min-width: 0;
  padding: 4px 8px;
}

.stats-card .stat-item + .stat-item {
  border-left: 0;
}

.stat-value {
  font-size: 24px;
  font-weight: 600;
  color: var(--color-text);
  line-height: 1.2;
}

.stat-value.success { color: var(--color-success); }
.stat-value.primary { color: var(--color-primary); }
.stat-value.danger { color: var(--color-danger); }

.stat-label {
  font-size: 14px;
  color: var(--color-text-muted);
  max-width: 20ch;
  margin-top: 0;
  text-align: center;
  line-height: 1.45;
}

.contributors-list {
  display: flex;
  flex-direction: column;
  gap: 0;
}

.contributor-item {
  display: flex;
  justify-content: space-between;
  align-items: baseline;
  flex-wrap: wrap;
  gap: 4px 16px;
  padding: 10px 0;
  border-bottom: 1px solid var(--color-border);
}

.contributor-item:last-child {
  border-bottom: 0;
}

.contributor-name {
  font-weight: 500;
}

.contributor-stats {
  color: var(--color-text-muted);
}

.list-items {
  display: grid;
  gap: 10px;
  margin: 0;
  padding-left: 22px;
  line-height: 1.6;
}

.list-items li {
  padding-left: 3px;
  overflow-wrap: anywhere;
}

.highlight-item {
  color: var(--color-success);
}

.risk-item {
  color: var(--color-warning);
}

@media (max-width: 760px) {
  .report-container {
    gap: 12px;
  }

  .period-controls {
    justify-content: flex-start;
  }

  .stats-card.el-card :deep(.el-card__header) {
    padding: 12px 14px 8px;
  }

  .stats-card.el-card :deep(.el-card__body) {
    padding: 12px 14px 14px;
  }

  .stats-card .stats-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 14px 12px;
  }

  .stats-card .stat-item {
    align-items: flex-start;
    padding: 2px 0;
  }

  .stat-label {
    max-width: none;
    text-align: left;
  }
}
</style>
