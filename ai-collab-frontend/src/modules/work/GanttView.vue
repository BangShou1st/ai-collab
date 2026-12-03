<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute } from 'vue-router'
import { showApiError } from '../../api/api-result'
import { taskStatusLabel, formatDate } from '../../shared/display-labels'
import EmptyState from '../../shared/EmptyState.vue'
import PageHeader from '../../shared/PageHeader.vue'
import { projectApi } from '../project/project-api'
import type { Project } from '../project/types'
import { visualizationApi, type GanttTask, type GanttMilestone, type GanttDependency } from './visualization-api'

const route = useRoute()
const projectId = route.params.projectId as string

withDefaults(defineProps<{
  embedded?: boolean
}>(), {
  embedded: false,
})

const emit = defineEmits<{
  (e: 'select-task', taskId: string): void
}>()

const tasks = ref<GanttTask[]>([])
const milestones = ref<GanttMilestone[]>([])
const dependencies = ref<GanttDependency[]>([])
const loading = ref(false)

const project = ref<Project | null>(null)

async function load(): Promise<void> {
  loading.value = true
  try {
    const [result, projectResult] = await Promise.all([
      visualizationApi.gantt(projectId),
      projectApi.get(projectId),
    ])
    tasks.value = result.data.tasks
    milestones.value = result.data.milestones
    dependencies.value = result.data.dependencies
    project.value = projectResult.data
  } catch (error) {
    showApiError(error, '甘特图加载')
  } finally {
    loading.value = false
  }
}

const sortedTasks = computed(() => {
  return [...tasks.value].sort((a, b) => {
    const aDate = a.startDate || a.dueDate || ''
    const bDate = b.startDate || b.dueDate || ''
    return aDate.localeCompare(bDate)
  })
})

const DAY_MS = 86_400_000

function day(date: string | null | undefined): Date | null {
  if (!date) return null
  const value = new Date(`${date}T00:00:00`)
  return Number.isNaN(value.getTime()) ? null : value
}

const timeline = computed(() => {
  const dates = [
    ...tasks.value.flatMap(task => [day(task.startDate), day(task.dueDate)]),
    ...milestones.value.map(item => day(item.targetDate)),
    day(project.value?.startDate),
    day(project.value?.dueDate),
  ].filter((value): value is Date => Boolean(value))
  const now = new Date()
  now.setHours(0, 0, 0, 0)
  const start = dates.length ? new Date(Math.min(...dates.map(value => value.getTime()))) : now
  const end = dates.length ? new Date(Math.max(...dates.map(value => value.getTime()))) : now
  if (end.getTime() === start.getTime()) end.setDate(end.getDate() + 6)
  const values: Date[] = []
  for (let cursor = start.getTime(); cursor <= end.getTime(); cursor += DAY_MS) {
    values.push(new Date(cursor))
  }
  return { start, end, days: values }
})

const timelineStyle = computed(() => ({
  gridTemplateColumns: `240px repeat(${timeline.value.days.length}, 28px)`,
}))

function columnFor(value: string | null | undefined): number {
  const parsed = day(value)
  if (!parsed) return 2
  return Math.max(2, Math.round((parsed.getTime() - timeline.value.start.getTime()) / DAY_MS) + 2)
}

function taskBarStyle(task: GanttTask) {
  const start = task.startDate || task.dueDate
  const end = task.dueDate || task.startDate
  const startColumn = columnFor(start)
  const endColumn = Math.max(startColumn + 1, columnFor(end) + 1)
  return {
    gridColumn: `${startColumn} / ${endColumn}`,
    backgroundColor: getStatusColor(task.status),
  }
}

function isToday(value: Date): boolean {
  const today = new Date()
  return value.getFullYear() === today.getFullYear()
    && value.getMonth() === today.getMonth()
    && value.getDate() === today.getDate()
}

function dayLabel(value: Date): string {
  return value.getDate() === 1
    ? `${value.getMonth() + 1}月`
    : String(value.getDate())
}

function getStatusColor(status: string): string {
  const colors: Record<string, string> = {
    'TODO': 'var(--color-text-muted)',
    'IN_PROGRESS': 'var(--color-primary)',
    'BLOCKED': 'var(--color-warning)',
    'DONE': 'var(--color-success)',
    'CANCELED': 'var(--color-danger)',
  }
  return colors[status] || 'var(--color-text-muted)'
}

onMounted(load)
</script>

<template>
  <main class="workspace-page" :class="{ 'embedded-view': embedded }">
    <PageHeader
      v-if="!embedded"
      title="任务中心"
      description="甘特视图：沿时间轴查看任务安排、持续时间和截止日期。"
    />
    <section v-loading="loading" class="gantt-container">
      <EmptyState
        v-if="!loading && sortedTasks.length === 0"
        compact
        title="暂无任务数据"
        description="为任务补充开始或截止日期后，这里会生成时间轴。"
      />
      <div v-else class="gantt-chart" :style="{ minWidth: `${240 + timeline.days.length * 28}px` }">
        <div class="gantt-grid gantt-header" :style="timelineStyle">
          <div class="gantt-label-col">任务 / 负责人</div>
          <span
            v-for="value in timeline.days"
            :key="value.toISOString()"
            class="gantt-day"
            :class="{ today: isToday(value), weekend: [0, 6].includes(value.getDay()) }"
          >{{ dayLabel(value) }}</span>
        </div>
        <div
          v-for="task in sortedTasks"
          :key="task.id"
          class="gantt-grid gantt-row clickable-row"
          :style="timelineStyle"
          tabindex="0"
          role="button"
          :aria-label="`查看任务“${task.title}”详情`"
          @click="emit('select-task', task.id)"
          @keydown.enter="emit('select-task', task.id)"
          @keydown.space.prevent="emit('select-task', task.id)"
        >
          <div class="gantt-label-col">
            <span class="task-title">{{ task.title }}</span>
            <span class="task-assignee">
              {{ task.assigneeName || '未分配' }} · {{ formatDate(task.startDate) }}—{{ formatDate(task.dueDate) }}
            </span>
          </div>
          <span
            v-for="value in timeline.days"
            :key="value.toISOString()"
            class="day-cell"
            :class="{ today: isToday(value), weekend: [0, 6].includes(value.getDay()) }"
          />
          <div
            class="gantt-bar"
            :style="taskBarStyle(task)"
            :title="`${task.title} · ${taskStatusLabel(task.status)} (点击查看详情)`"
          >
            <span>{{ taskStatusLabel(task.status) }}</span>
          </div>
        </div>
        <div v-for="milestone in milestones" :key="milestone.id" class="gantt-grid gantt-row milestone-row" :style="timelineStyle">
          <div class="gantt-label-col">
            <span class="milestone-title">◆ {{ milestone.name }}</span>
            <span class="task-assignee">{{ formatDate(milestone.targetDate) }}</span>
          </div>
          <span
            v-for="value in timeline.days"
            :key="value.toISOString()"
            class="day-cell"
            :class="{ today: isToday(value), weekend: [0, 6].includes(value.getDay()) }"
          />
          <div
            class="gantt-milestone-marker"
            :style="{ gridColumn: columnFor(milestone.targetDate) }"
            :title="`${milestone.name} · ${formatDate(milestone.targetDate)}`"
          >◆</div>
        </div>
      </div>
    </section>
  </main>
</template>

<style scoped>
.gantt-container {
  padding: 0;
  overflow-x: auto;
}

.gantt-chart {
  min-width: 800px;
  border: 1px solid var(--color-border);
  border-radius: 12px;
  overflow: hidden;
}

.gantt-grid {
  display: grid;
  position: relative;
  align-items: stretch;
}

.gantt-header {
  position: sticky;
  z-index: 3;
  top: 0;
  border-bottom: 2px solid var(--color-border);
  background: var(--color-surface);
}

.gantt-label-col {
  position: sticky;
  z-index: 2;
  left: 0;
  display: flex;
  min-width: 0;
  padding: 9px 12px;
  flex-direction: column;
  justify-content: center;
  border-right: 1px solid var(--color-border);
  background: var(--color-surface-raised);
  font-weight: 500;
}

.gantt-day {
  padding: 9px 0;
  border-right: 1px solid var(--color-border);
  text-align: center;
  font-size: 12px;
  color: var(--color-text-muted);
}

.gantt-row {
  min-height: 58px;
  border-bottom: 1px solid var(--color-surface-raised);
}

.gantt-row:last-child { border-bottom: 0; }
.day-cell { grid-row: 1; border-right: 1px solid var(--color-border); }
.day-cell.weekend, .gantt-day.weekend { background: var(--color-page); }
.day-cell.today, .gantt-day.today { background: var(--color-primary-soft); box-shadow: inset 1px 0 var(--el-color-primary-light-5), inset -1px 0 var(--el-color-primary-light-5); }

.task-title {
  font-size: 14px;
}

.task-assignee {
  font-size: 12px;
  color: var(--color-text-muted);
}

.milestone-title {
  font-size: 14px;
  color: var(--color-warning);
}

.gantt-bar {
  z-index: 1;
  grid-row: 1;
  align-self: center;
  height: 28px;
  margin: 0 2px;
  border-radius: 7px;
  overflow: hidden;
  padding: 5px 8px;
  font-size: 12px;
  color: white;
  white-space: nowrap;
  text-overflow: ellipsis;
}

.gantt-milestone-marker {
  z-index: 1;
  grid-row: 1;
  align-self: center;
  justify-self: center;
  color: var(--color-warning);
  font-size: 24px;
  filter: drop-shadow(0 2px 2px color-mix(in srgb, var(--color-warning) 18%, transparent));
}
.clickable-row {
  cursor: pointer;
  transition: background-color 0.15s ease;
}
.clickable-row:hover {
  background-color: var(--el-fill-color-light);
}
.clickable-row:focus-visible {
  outline: 2px solid var(--color-focus);
  outline-offset: -2px;
}
.embedded-view {
  width: 100%;
  max-width: none;
  margin: 0;
  padding: 0;
}
.embedded-view .gantt-container {
  padding: 0;
}
</style>
