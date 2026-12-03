<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { showApiError } from '../../api/api-result'
import { formatDate, milestoneStatusLabel } from '../../shared/display-labels'
import EmptyState from '../../shared/EmptyState.vue'
import PageHeader from '../../shared/PageHeader.vue'
import {
  isEndDateDisabled,
  isProjectDateDisabled,
  isStartDateDisabled,
  validateDateRange,
} from '../../shared/date-constraints'
import { projectApi } from '../project/project-api'
import type { Project } from '../project/types'
import { workApi } from './work-api'
import type { Milestone, MilestoneStatus } from './types'

const props = withDefaults(defineProps<{ embedded?: boolean }>(), { embedded: false })
const route = useRoute()
const projectId = route.params.projectId as string
const project = ref<Project | null>(null)
const milestones = ref<Milestone[]>([])
const loading = ref(false)
const saving = ref(false)
const deletingId = ref('')
const dialogVisible = ref(false)
const editing = ref<Milestone | null>(null)
const canManage = computed(() => project.value?.role === 'OWNER' || project.value?.role === 'ADMIN')
const form = reactive({
  name: '', description: '', startDate: '', endDate: '', targetDate: '',
  status: 'PLANNED' as MilestoneStatus, sortOrder: 0,
})
const startDateDisabled = (date: Date) => isStartDateDisabled(
  date, project.value?.startDate ?? null, project.value?.dueDate ?? null, form.endDate || null,
)
const endDateDisabled = (date: Date) => isEndDateDisabled(
  date, project.value?.startDate ?? null, project.value?.dueDate ?? null, form.startDate || null,
)
const targetDateDisabled = (date: Date) => isProjectDateDisabled(
  date, project.value?.startDate ?? null, project.value?.dueDate ?? null,
)
const validationMessage = computed(() => {
  if (!form.name.trim()) return '里程碑名称不能为空'
  if (form.name.length > 100) return '里程碑名称不能超过 100 个字符'
  if (form.description.length > 1000) return '里程碑描述不能超过 1000 个字符'
  if (form.sortOrder < 0) return '排序值不能小于 0'
  const dateError = validateDateRange(
    form.startDate || null,
    form.endDate || null,
    project.value?.startDate ?? null,
    project.value?.dueDate ?? null,
  )
  if (dateError) return dateError
  if (form.targetDate && (project.value?.startDate && form.targetDate < project.value.startDate
      || project.value?.dueDate && form.targetDate > project.value.dueDate)) {
    return `目标日期必须在项目周期 ${project.value.startDate ?? '不限'} 至 ${project.value.dueDate ?? '不限'} 内`
  }
  return ''
})

async function load(): Promise<void> {
  loading.value = true
  try {
    const [projectResult, milestoneResult] = await Promise.all([
      projectApi.get(projectId), workApi.milestones(projectId),
    ])
    project.value = projectResult.data
    milestones.value = milestoneResult.data
  } catch (error) {
    showApiError(error, '里程碑列表加载')
  } finally {
    loading.value = false
  }
}

function openEditor(item?: Milestone): void {
  editing.value = item ?? null
  form.name = item?.name ?? ''
  form.description = item?.description ?? ''
  form.startDate = item?.startDate ?? ''
  form.endDate = item?.endDate ?? ''
  form.targetDate = item?.targetDate ?? ''
  form.status = item?.status ?? 'PLANNED'
  form.sortOrder = item?.sortOrder ?? 0
  dialogVisible.value = true
}

async function save(): Promise<void> {
  if (validationMessage.value || saving.value) return
  const payload = {
    name: form.name,
    description: form.description,
    startDate: form.startDate || null,
    endDate: form.endDate || null,
    targetDate: form.targetDate || null,
    status: form.status,
    sortOrder: form.sortOrder,
    ...(editing.value ? { version: editing.value.version } : {}),
  }
  saving.value = true
  try {
    if (editing.value) await workApi.updateMilestone(projectId, editing.value.id, payload)
    else await workApi.createMilestone(projectId, payload)
    dialogVisible.value = false
    await load()
    ElMessage.success('里程碑已保存')
  } catch (error) {
    showApiError(error, editing.value ? '里程碑更新' : '里程碑创建')
  } finally {
    saving.value = false
  }
}

async function remove(item: Milestone): Promise<void> {
  if (deletingId.value) return
  try {
    await ElMessageBox.confirm(
      `确认删除里程碑“${item.name}”吗？任务不会被删除。`,
      '删除里程碑',
      { confirmButtonText: '确认删除', cancelButtonText: '取消', type: 'warning' },
    )
    deletingId.value = item.id
    await workApi.deleteMilestone(projectId, item.id)
    await load()
    ElMessage.success('里程碑已删除')
  } catch (error) {
    if (error === 'cancel' || error === 'close') return
    showApiError(error, '里程碑删除')
  } finally {
    deletingId.value = ''
  }
}

onMounted(load)
</script>

<template>
  <main class="workspace-page milestone-page" :class="{ 'embedded-view': props.embedded }">
    <PageHeader
      v-if="!props.embedded"
      title="任务中心"
      description="里程碑视图：管理阶段目标、目标日期和关联任务进度。"
    />
    <section class="milestone-content">
      <div class="milestone-toolbar">
        <span>阶段目标</span>
        <el-button v-if="canManage" type="primary" @click="openEditor()">新建里程碑</el-button>
      </div>
      <EmptyState
        v-if="!loading && milestones.length === 0"
        compact
        title="暂无里程碑"
        description="用里程碑标记阶段目标，再在任务中心归集任务。"
      >
        <el-button v-if="canManage" type="primary" size="small" @click="openEditor()">
          新建里程碑
        </el-button>
      </EmptyState>
      <el-table v-else v-loading="loading" :data="milestones" empty-text="">
        <el-table-column prop="name" label="名称" min-width="180" />
        <el-table-column label="状态" width="130">
          <template #default="{ row }">{{ milestoneStatusLabel(row.status) }}</template>
        </el-table-column>
        <el-table-column label="开始日期" width="120">
          <template #default="{ row }">{{ formatDate(row.startDate) }}</template>
        </el-table-column>
        <el-table-column label="截止日期" width="120">
          <template #default="{ row }">{{ formatDate(row.endDate) }}</template>
        </el-table-column>
        <el-table-column label="目标日期" width="120">
          <template #default="{ row }">{{ formatDate(row.targetDate) }}</template>
        </el-table-column>
        <el-table-column v-if="canManage" label="操作" width="220">
          <template #default="{ row }">
            <el-button text :disabled="Boolean(deletingId)" @click="openEditor(row)">编辑</el-button>
            <router-link :to="`/projects/${projectId}/agent?milestone=${row.id}`"><el-button text type="primary">交给 Agent</el-button></router-link>
            <el-button
              text
              type="danger"
              :loading="deletingId === row.id"
              :disabled="Boolean(deletingId)"
              @click="remove(row)"
            >
              删除
            </el-button>
          </template>
        </el-table-column>
      </el-table>
      <p v-if="project?.role === 'MEMBER'" class="readonly-note">成员仅可查看里程碑。</p>
    </section>
    <el-dialog v-model="dialogVisible" :title="editing ? '编辑里程碑' : '新建里程碑'" width="620px">
      <el-form label-position="top" @submit.prevent="save">
        <el-form-item label="名称"><el-input v-model="form.name" :maxlength="100" /></el-form-item>
        <el-form-item label="描述">
          <el-input v-model="form.description" type="textarea" :maxlength="1000" show-word-limit />
        </el-form-item>
        <div class="form-row">
          <el-form-item label="开始日期"><el-date-picker v-model="form.startDate" value-format="YYYY-MM-DD" :disabled-date="startDateDisabled" /></el-form-item>
          <el-form-item label="截止日期"><el-date-picker v-model="form.endDate" value-format="YYYY-MM-DD" :disabled-date="endDateDisabled" /></el-form-item>
        </div>
        <el-form-item label="目标日期"><el-date-picker v-model="form.targetDate" value-format="YYYY-MM-DD" :disabled-date="targetDateDisabled" /></el-form-item>
        <el-form-item label="状态">
          <el-select v-model="form.status">
            <el-option
              v-for="value in ['PLANNED','ACTIVE','COMPLETED','CANCELED']"
              :key="value"
              :label="milestoneStatusLabel(value)"
              :value="value"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="排序"><el-input-number v-model="form.sortOrder" :min="0" /></el-form-item>
        <div v-if="validationMessage" class="form-message" role="alert">
          {{ validationMessage }}
        </div>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button
          type="primary"
          :loading="saving"
          :disabled="Boolean(validationMessage) || saving"
          @click="save"
        >
          保存
        </el-button>
      </template>
    </el-dialog>
  </main>
</template>

<style scoped>
.milestone-page.embedded-view {
  width: 100%;
  max-width: none;
  margin: 0;
  padding: 0;
}

.milestone-content {
  min-width: 0;
  overflow-x: auto;
  padding: 14px 16px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-card);
  background: var(--color-surface);
}

.milestone-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 12px;
  color: var(--color-text);
  font-size: 14px;
  font-weight: 650;
}

.form-row {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 0 14px;
}

.form-message {
  margin: 0 0 14px;
  padding: 9px 12px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-control);
  background: var(--color-surface-raised);
  color: var(--color-text-secondary);
  font-size: 13px;
}

@media (max-width: 760px) {
  .milestone-content {
    padding: 10px;
  }
  .form-row {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
