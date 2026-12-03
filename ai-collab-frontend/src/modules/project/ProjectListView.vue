<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { showApiError } from '../../api/api-result'
import {
  formatDate,
  projectStatusLabel,
  projectTypeLabel,
  roleLabel,
} from '../../shared/display-labels'
import PageHeader from '../../shared/PageHeader.vue'
import EmptyState from '../../shared/EmptyState.vue'
import StatusBadge from '../../shared/StatusBadge.vue'
import { MoreFilled } from '@element-plus/icons-vue'
import { isEndDateDisabled, isStartDateDisabled } from '../../shared/date-constraints'
import { projectApi } from './project-api'
import type { Project, ProjectType } from './types'

const projects = ref<Project[]>([])
const loading = ref(false)
const saving = ref(false)
const deletingProjectId = ref('')
const dialogVisible = ref(false)
const editingProject = ref<Project | null>(null)
const form = reactive({
  name: '',
  description: '',
  type: 'OTHER' as ProjectType,
  startDate: '',
  dueDate: '',
  status: 'ACTIVE' as Project['status'],
})
const dialogTitle = computed(() => editingProject.value ? '编辑项目' : '新建项目')
const startDateDisabled = (date: Date) => isStartDateDisabled(date, null, null, form.dueDate || null)
const dueDateDisabled = (date: Date) => isEndDateDisabled(date, null, null, form.startDate || null)
const validationMessage = computed(() => {
  if (!form.name.trim()) return '项目名称不能为空'
  if (form.name.length > 100) return '项目名称不能超过 100 个字符'
  if (form.description.length > 2000) return '项目描述不能超过 2000 个字符'
  if (form.startDate && form.dueDate && form.startDate > form.dueDate) {
    return '截止日期不能早于开始日期'
  }
  return ''
})

async function load(): Promise<void> {
  loading.value = true
  try {
    projects.value = (await projectApi.list()).data
  } catch (error) {
    showApiError(error, '项目列表加载')
  } finally {
    loading.value = false
  }
}

function resetForm(): void {
  editingProject.value = null
  form.name = ''
  form.description = ''
  form.type = 'OTHER'
  form.startDate = ''
  form.dueDate = ''
  form.status = 'ACTIVE'
}

function openCreate(): void {
  resetForm()
  dialogVisible.value = true
}

function openEdit(project: Project): void {
  editingProject.value = project
  form.name = project.name
  form.description = project.description
  form.type = project.type
  form.startDate = project.startDate ?? ''
  form.dueDate = project.dueDate ?? ''
  form.status = project.status
  dialogVisible.value = true
}

async function saveProject(): Promise<void> {
  if (validationMessage.value || saving.value) return
  saving.value = true
  try {
    const project = editingProject.value
    if (project) {
      await projectApi.update(project.id, {
        name: form.name.trim(),
        description: form.description,
        type: form.type,
        startDate: form.startDate || null,
        dueDate: form.dueDate || null,
        status: form.status,
        version: project.version,
      })
    } else {
      await projectApi.create({
        name: form.name.trim(),
        description: form.description,
        type: form.type,
        startDate: form.startDate || null,
        dueDate: form.dueDate || null,
      })
    }
    dialogVisible.value = false
    resetForm()
    await load()
    ElMessage.success(project ? '项目已更新' : '项目已创建')
  } catch (error) {
    showApiError(error, editingProject.value ? '项目更新' : '项目创建')
  } finally {
    saving.value = false
  }
}

async function deleteProject(project: Project): Promise<void> {
  try {
    await ElMessageBox.confirm(
      `确定删除项目“${project.name}”吗？此操作不可恢复。`,
      '删除项目',
      { confirmButtonText: '确认删除', cancelButtonText: '取消', type: 'warning' },
    )
  } catch {
    return
  }
  deletingProjectId.value = project.id
  try {
    await projectApi.remove(project.id)
    projects.value = projects.value.filter((candidate) => candidate.id !== project.id)
    ElMessage.success('项目已删除')
  } catch (error) {
    showApiError(error, '项目删除')
  } finally {
    deletingProjectId.value = ''
  }
}

onMounted(load)
</script>

<template>
  <main class="workspace-page">
    <PageHeader title="我的项目" description="创建、维护并进入你的项目空间">
      <template #actions>
        <el-button type="primary" @click="openCreate">新建项目</el-button>
      </template>
    </PageHeader>
    <section v-loading="loading" class="project-grid">
      <el-card v-for="project in projects" :key="project.id" class="project-card object-card">
        <template #header>
          <div class="header-row">
            <h2>{{ project.name }}</h2>
          </div>
        </template>
        <p class="project-description">{{ project.description || '暂无项目描述' }}</p>
        <p class="project-card-meta">
          <StatusBadge :label="projectStatusLabel(project.status)" />
          <span>{{ projectTypeLabel(project.type) }}</span>
          <span>{{ roleLabel(project.role) }}</span>
        </p>
        <p v-if="project.startDate || project.dueDate" class="project-card-meta">
          项目周期：{{ formatDate(project.startDate) || '未设置' }} 至 {{ formatDate(project.dueDate) || '未设置' }}
        </p>
        <div class="project-card-foot">
          <router-link class="el-button el-button--primary" :to="`/projects/${project.id}/dashboard`">
            进入项目
          </router-link>
          <el-dropdown v-if="project.role === 'OWNER'" trigger="click">
            <el-button text aria-label="更多操作"><el-icon><MoreFilled /></el-icon></el-button>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item data-action="edit-project" @click="openEdit(project)">编辑</el-dropdown-item>
                <el-dropdown-item
                  data-action="delete-project"
                  :disabled="deletingProjectId === project.id"
                  @click="deleteProject(project)"
                >删除项目</el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </div>
      </el-card>
      <EmptyState
        v-if="!loading && projects.length === 0"
        compact
        title="还没有项目"
        description="创建第一个项目，把任务、文档与成员放进同一个空间。"
      >
        <el-button type="primary" size="small" @click="openCreate">新建项目</el-button>
      </EmptyState>
    </section>
    <el-dialog v-model="dialogVisible" :title="dialogTitle" width="560px" @closed="resetForm">
      <el-form label-position="top" @submit.prevent="saveProject">
        <el-form-item label="项目名称" required>
          <el-input v-model="form.name" :maxlength="100" placeholder="例如：新版本协作空间" />
        </el-form-item>
        <el-form-item label="项目描述">
          <el-input
            v-model="form.description"
            type="textarea"
            :rows="3"
            :maxlength="2000"
            show-word-limit
            placeholder="说明项目目标、范围与协作方式（可选）"
          />
        </el-form-item>
        <el-form-item label="项目类型">
          <el-select v-model="form.type">
            <el-option-group label="通用类型">
              <el-option label="产品研发" value="PRODUCT_DEVELOPMENT" />
              <el-option label="客户交付" value="CLIENT_DELIVERY" />
              <el-option label="内部项目" value="INTERNAL_PROJECT" />
              <el-option label="研究探索" value="RESEARCH_EXPLORATION" />
              <el-option label="其他" value="OTHER" />
            </el-option-group>
            <el-option-group v-if="editingProject" label="历史类型">
              <el-option label="竞赛项目" value="COMPETITION" />
              <el-option label="课程设计" value="COURSE_DESIGN" />
              <el-option label="软件实训" value="SOFTWARE_TRAINING" />
            </el-option-group>
          </el-select>
        </el-form-item>
        <div class="form-row">
          <el-form-item label="开始日期">
            <el-date-picker v-model="form.startDate" value-format="YYYY-MM-DD" :disabled-date="startDateDisabled" />
          </el-form-item>
          <el-form-item label="截止日期">
            <el-date-picker v-model="form.dueDate" value-format="YYYY-MM-DD" :disabled-date="dueDateDisabled" />
          </el-form-item>
        </div>
        <el-form-item v-if="editingProject" label="项目状态">
          <el-select v-model="form.status">
            <el-option label="准备中" value="PREPARING" />
            <el-option label="进行中" value="ACTIVE" />
            <el-option label="已完成" value="COMPLETED" />
            <el-option label="已归档" value="ARCHIVED" />
          </el-select>
        </el-form-item>
        <div
          v-if="validationMessage"
          class="form-message"
          role="alert"
        >{{ validationMessage }}</div>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button
          type="primary"
          :loading="saving"
          :disabled="Boolean(validationMessage) || saving"
          @click="saveProject"
        >
          {{ editingProject ? '保存修改' : '创建项目' }}
        </el-button>
      </template>
    </el-dialog>
  </main>
</template>

<style scoped>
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

.project-grid > .empty-state {
  grid-column: 1 / -1;
}

@media (max-width: 640px) {
  .form-row {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
