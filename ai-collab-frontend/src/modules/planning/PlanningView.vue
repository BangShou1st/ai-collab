<script setup lang="ts">
import { computed } from 'vue'
import {
  planStatusLabel,
  priorityLabel,
  versionSourceLabel,
  fieldLabel,
} from './planning-labels'
import { usePlanningView } from './use-planning-view'
import PlanningIssuePanel from './components/PlanningIssuePanel.vue'
import PlanningReflectPanel from './components/PlanningReflectPanel.vue'
import PlanningEventTimeline from './components/PlanningEventTimeline.vue'
import { ArrowRight } from '@element-plus/icons-vue'
import ToolWorkspaceHeader from '../../shared/ToolWorkspaceHeader.vue'
import EmptyState from '../../shared/EmptyState.vue'
import { repairRuleLabel } from './planning-failure'
import AiModelSelector from '../ai/AiModelSelector.vue'

const {
  projectId, plans, selected, permissions, draft, versions, selectedVersionId,
  expandedMilestone, selectedTaskTempKey, createVisible, checked, saveDialogVisible, saveComment,
  aiConfigured, canCreate, pendingConfirmation, documents, members, project,
  selectedModelConfigId, creatingPlan, planModelDisabled, planModelDisabledReason,
  structuredIssues, reflectIssues, repairDiagnostics, adoptAssignee, events, form, dirty, editingLatest, canEditCurrent,
  confirmationSummary, targetNames, getTaskCount, getUnassignedCount,
  titleConflictEntries, titleConflictCount, titleConflictSummary,
  failureMessage, hasPendingItems,
  formStartDisabled, formDueDisabled, milestoneDateDisabled,
  taskStartDateDisabled, taskDueDateDisabled,
  open, openVersion, requestVersion, create, action, restore, save, confirmSave,
  manualEdit, locate, removePlan, confirm, refresh, repairTask,
  addMilestone, addTask, removeTask, removeMilestone, addAssumption, addRisk,
  memberName, toggleMilestone, selectTask, closeDetail,
  historyReadOnlyMessage, dependencyWouldCycle,
} = usePlanningView()

const detailTask = computed(() => draft.value?.tasks.find(task => task.tempKey === selectedTaskTempKey.value) ?? null)
const detailMilestone = computed(() => draft.value?.milestones.find(milestone => milestone.tempKey === expandedMilestone.value) ?? null)
const detailTaskStartDisabled = computed(() => {
  const task = detailTask.value
  return task ? taskStartDateDisabled(task) : () => false
})
const detailTaskDueDisabled = computed(() => {
  const task = detailTask.value
  return task ? taskDueDateDisabled(task) : () => false
})
const detailTaskAdoptDisabled = computed(() => {
  const task = detailTask.value
  if (!task) return true
  return !canEditCurrent.value || !members.value.some(member => member.userId === task.suggestedAssigneeId)
})

const detailTaskDependencyCandidates = computed(() => {
  const task = detailTask.value
  if (!task || !draft.value) return []
  return draft.value.tasks.filter(candidate => candidate.tempKey !== task.tempKey)
})

function candidateDependencyDisabled(candidateTempKey: string): boolean {
  const task = detailTask.value
  return !task || !draft.value || dependencyWouldCycle(draft.value, task.tempKey, candidateTempKey)
}
</script>

<template>
  <main class="workspace-page planning-page">
    <ToolWorkspaceHeader title="AI 任务规划" subtitle="把项目目标整理成可编辑草案，确认后再创建正式任务">
      <template #actions><router-link v-if="selected" :to="`/projects/${projectId}/agent?plan=${selected.id}`"><el-button text type="primary">交给 Agent</el-button></router-link><el-button v-if="canCreate" type="primary" @click="createVisible = true">创建规划</el-button></template>
    </ToolWorkspaceHeader>
    <section class="planning-layout">
      <div class="planning-list-panel">
        <div v-if="!plans.length" class="planning-panel-head"><strong>规划</strong><small>0 份</small></div>
        <button v-for="plan in plans" :key="plan.id" class="planning-list-item" :class="{ 'is-active': selected?.id === plan.id }" @click="open(plan)">
          <span class="planning-item-title">{{ plan.title }}</span>
          <span class="planning-item-meta"><span class="status-dot" :class="plan.status === 'CONFIRMED' ? 'done' : plan.status === 'FAILED' ? 'fail' : 'run'" /><span>{{ planStatusLabel(plan.status) }}</span><span>·</span><span>v{{ plan.latestVersionNo }}</span></span>
          <small class="planning-item-desc">{{ plan.goal }}</small>
        </button>
        <EmptyState
          v-if="!plans.length"
          compact
          title="当前还没有规划"
          description="描述你的目标，AI 会生成一份草案"
        />
      </div>
      <section v-if="!selected" class="planning-detail-empty">
        <EmptyState
          compact
          title="选择一份规划查看详情"
          description="描述目标，AI 生成草案；确认后才会创建任务。"
        />
        <div class="planning-empty-actions">
          <el-button v-if="canCreate" type="primary" @click="createVisible = true">创建规划</el-button>
        </div>
        <div v-if="!aiConfigured" class="planning-note">
          <strong>尚未配置 AI</strong>
          <p>配置个人 AI 后即可生成规划</p>
          <router-link to="/settings/ai"><el-button text type="primary">前往 AI 设置</el-button></router-link>
        </div>
      </section>
      <section v-if="selected" class="planning-detail-card">
        <div class="actions planning-detail-head"><strong>{{ selected.title }}</strong>
          <div class="planning-model-control">
            <AiModelSelector
              v-model="selectedModelConfigId"
              :disabled="planModelDisabled"
              :disabled-reason="planModelDisabledReason"
              aria-label="选择规划生成模型"
              placeholder="选择规划模型"
              data-test="planning-model-selector"
            />
          </div>
          <el-button v-if="permissions?.canCancel && editingLatest" @click="action('cancel')">取消</el-button>
          <el-button v-if="permissions?.canRetryDetail && editingLatest" @click="action('retry-detail')">重试细节</el-button>
          <el-button v-if="permissions?.canRegenerate && editingLatest" @click="action('regenerate')">重新生成</el-button>
          <el-button v-if="permissions?.canDelete" type="danger" @click="removePlan">删除规划</el-button>
        </div>
        <div v-if="failureMessage" class="planning-error-bar" role="alert">{{ failureMessage }}</div>
        <ul v-if="failureMessage && repairDiagnostics.length" aria-label="修复失败原因">
          <li v-for="(issue, index) in repairDiagnostics" :key="index">
            {{ targetNames[issue.targetTempKey ?? ''] ?? issue.targetTempKey ?? '规划' }} · {{ fieldLabel(issue.field) }}：{{ repairRuleLabel(issue.code) }}
          </li>
        </ul>
        <PlanningIssuePanel
          v-if="structuredIssues.length > 0"
          :issues="structuredIssues"
          :target-names="targetNames"
          :actions-enabled="editingLatest"
          @locate="locate"
          @edit="manualEdit"
        />
        <PlanningReflectPanel
          v-if="reflectIssues.length > 0"
          :issues="reflectIssues"
          :target-names="targetNames"
          @locate="locate"
        />
        <PlanningEventTimeline v-if="events.length > 0" :events="events" />
        <el-select data-testid="planning-version-select" :model-value="selectedVersionId" @change="requestVersion"><el-option v-for="v in versions" :key="v.id" :label="`v${v.versionNo} ${versionSourceLabel(v.sourceType)}`" :value="v.id" /></el-select>
        <template v-if="draft">
          <div v-if="!editingLatest" class="planning-note">{{ historyReadOnlyMessage }}</div>
          <div class="planning-outline">
            <section class="planning-outline-block summary-block">
              <div class="planning-outline-heading"><h3>规划摘要</h3></div>
              <el-input v-model="draft.summary" type="textarea" :readonly="!permissions?.canEdit || !editingLatest" placeholder="规划摘要" />
            </section>
            <section class="planning-outline-block">
              <div class="planning-outline-heading"><h3>假设</h3><small>{{ draft.assumptions.length }} 项</small></div>
              <div class="planning-repeat-list">
                <div v-for="(_, index) in draft.assumptions" :key="`a-${index}`" class="planning-repeat-row">
                  <label>假设 {{ index + 1 }}</label>
                  <el-input v-model="draft.assumptions[index]" :readonly="!canEditCurrent" />
                  <el-button v-if="canEditCurrent" @click="draft.assumptions.splice(index, 1)">删除</el-button>
                </div>
              </div>
              <el-button v-if="canEditCurrent" class="planning-outline-add" @click="addAssumption">添加假设</el-button>
            </section>
            <section class="planning-outline-block">
              <div class="planning-outline-heading"><h3>风险</h3><small>{{ draft.risks.length }} 项</small></div>
              <div class="planning-repeat-list">
                <div v-for="(_, index) in draft.risks" :key="`r-${index}`" class="planning-repeat-row">
                  <label>风险 {{ index + 1 }}</label>
                  <el-input v-model="draft.risks[index]" :readonly="!canEditCurrent" />
                  <el-button v-if="canEditCurrent" @click="draft.risks.splice(index, 1)">删除</el-button>
                </div>
              </div>
              <el-button v-if="canEditCurrent" class="planning-outline-add" @click="addRisk">添加风险</el-button>
            </section>
          </div>

          <!-- 里程碑任务树 + 详情主从布局：紧凑任务行在左，唯一完整表单在右 -->
          <div class="planning-structure" :class="{ 'detail-open': Boolean(detailTask || detailMilestone) }">
            <div class="planning-tree">
            <div v-for="m in draft.milestones" :key="m.tempKey" class="milestone-section" :class="{ 'milestone-pending': hasPendingItems(m.tempKey), 'is-open': expandedMilestone === m.tempKey }">
              <div
                class="milestone-header"
                :id="`planning-${m.tempKey}-entity`"
                role="button"
                tabindex="0"
                :aria-expanded="expandedMilestone === m.tempKey"
                @click="toggleMilestone(m.tempKey)"
                @keydown.enter.prevent="toggleMilestone(m.tempKey)"
                @keydown.space.prevent="toggleMilestone(m.tempKey)"
              >
                <div class="milestone-expand-icon" :class="{ 'is-expanded': expandedMilestone === m.tempKey }" aria-hidden="true">
                  <el-icon><ArrowRight /></el-icon>
                </div>
                <div class="milestone-title-row">
                  <h3 class="milestone-title">{{ m.title }}</h3>
                  <span class="milestone-date" v-if="m.targetDate">目标：{{ m.targetDate }}</span>
                </div>
                <div class="milestone-stats">
                  <span class="stat-item">{{ getTaskCount(m.tempKey) }} 个任务</span>
                  <span v-if="getUnassignedCount(m.tempKey) > 0" class="stat-unassigned">
                    {{ getUnassignedCount(m.tempKey) }} 未分配
                  </span>
                </div>
                <div class="milestone-actions" v-if="canEditCurrent" @click.stop>
                  <el-button size="small" @click="addTask(m.tempKey)">添加任务</el-button>
                  <el-button size="small" type="danger" @click="removeMilestone(m.tempKey)">删除</el-button>
                </div>
              </div>

              <!-- 展开的里程碑下仅渲染紧凑任务行，完整表单统一在右侧详情区 -->
              <div v-if="expandedMilestone === m.tempKey" class="task-list">
                <button v-for="task in draft.tasks.filter(t => t.milestoneTempKey === m.tempKey)"
                        :id="`planning-${task.tempKey}-entity`"
                        :key="task.tempKey"
                        type="button"
                        class="task-row"
                        :class="{ 'is-selected': selectedTaskTempKey === task.tempKey, 'task-unassigned': !task.assigneeId }"
                        @click="selectTask(task.tempKey)">
                  <span class="task-row-title">{{ task.title }}</span>
                  <span class="task-row-meta">
                    <span v-if="!task.assigneeId" class="task-row-badge">未分配</span>
                    <span class="task-row-priority">{{ priorityLabel(task.priority) }}</span>
                  </span>
                </button>
                <p v-if="!draft.tasks.some(t => t.milestoneTempKey === m.tempKey)" class="task-empty">该里程碑下暂无任务</p>
              </div>
            </div>
            <el-button v-if="canEditCurrent" class="tree-add-milestone" @click="addMilestone">添加里程碑</el-button>
            </div>

            <aside class="planning-detail">
              <div class="detail-panel-close">
                <el-button size="small" text @click="closeDetail">收起详情</el-button>
              </div>
              <div v-if="detailTask" class="task-details">
                <h3 class="detail-heading">任务详情</h3>
                <div class="detail-row">
                  <label>标题</label>
                  <el-input v-model="detailTask.title" :readonly="!permissions?.canEdit || !editingLatest" />
                </div>
                <div class="detail-row">
                  <label>描述</label>
                  <el-input :id="`planning-${detailTask.tempKey}-description`" v-model="detailTask.description" type="textarea" :readonly="!permissions?.canEdit || !editingLatest" />
                </div>
                <div class="detail-row">
                  <label>目标</label>
                  <el-input v-model="detailTask.objective" :readonly="!canEditCurrent" />
                </div>
                <div class="detail-row-inline">
                  <div class="detail-item">
                    <label>优先级</label>
                    <span :id="`planning-${detailTask.tempKey}-priority`">
                      <el-select v-model="detailTask.priority" :disabled="!canEditCurrent">
                        <el-option v-for="p in ['LOW','MEDIUM','HIGH','URGENT']" :key="p" :label="priorityLabel(p)" :value="p" />
                      </el-select>
                    </span>
                  </div>
                  <div class="detail-item">
                    <label>预估工时</label>
                    <el-input-number v-model="detailTask.estimatedHours" :min="0.5" :max="80" :disabled="!canEditCurrent" />
                  </div>
                </div>
                <div class="detail-row-inline">
                  <div class="detail-item">
                    <label>开始日期</label>
                    <span :id="`planning-${detailTask.tempKey}-startDate`">
                      <el-date-picker v-model="detailTask.startDate" value-format="YYYY-MM-DD" :disabled="!canEditCurrent" :disabled-date="detailTaskStartDisabled" />
                    </span>
                  </div>
                  <div class="detail-item">
                    <label>截止日期</label>
                    <span :id="`planning-${detailTask.tempKey}-dueDate`">
                      <el-date-picker v-model="detailTask.dueDate" value-format="YYYY-MM-DD" :disabled="!canEditCurrent" :disabled-date="detailTaskDueDisabled" />
                    </span>
                  </div>
                </div>
                <div class="detail-row">
                  <label>AI 建议负责人</label>
                  <small>{{ memberName(detailTask.suggestedAssigneeId) }}</small>
                  <el-button v-if="detailTask.suggestedAssigneeId && detailTask.assigneeId !== detailTask.suggestedAssigneeId"
                    :disabled="detailTaskAdoptDisabled"
                    @click="adoptAssignee(detailTask)">采纳建议负责人</el-button>
                  <small v-if="detailTask.suggestedAssigneeId && !detailTask.assigneeId">采纳并保存后才会成为正式负责人</small>
                </div>
                <div class="detail-row">
                  <label>负责人</label>
                  <el-select v-model="detailTask.assigneeId" clearable :disabled="!canEditCurrent">
                    <el-option v-for="member in members" :key="member.userId" :label="member.displayName" :value="member.userId" />
                  </el-select>
                </div>
                <div class="detail-row">
                  <label>前置任务</label>
                  <el-select v-model="detailTask.dependencyTempKeys" multiple :disabled="!canEditCurrent">
                    <el-option v-for="candidate in detailTaskDependencyCandidates"
                               :key="candidate.tempKey"
                               :label="candidate.title"
                               :value="candidate.tempKey"
                               :disabled="candidateDependencyDisabled(candidate.tempKey)" />
                  </el-select>
                </div>
                <div class="detail-row">
                  <label>参考来源</label>
                  <el-select v-model="detailTask.sourceRefs" multiple :disabled="!canEditCurrent">
                    <el-option v-for="source in draft.sources" :key="source.ref" :label="source.documentName" :value="source.ref" />
                  </el-select>
                </div>
                <div class="task-actions" v-if="canEditCurrent">
                  <el-button v-if="permissions?.canPartialRegenerate && editingLatest" size="small" @click="repairTask(detailTask.tempKey)">AI 局部修复</el-button>
                  <el-button type="danger" size="small" @click="removeTask(detailTask.tempKey)">删除任务</el-button>
                </div>
              </div>

              <!-- 里程碑详情：展开但未选中任务时显示 -->
              <div v-else-if="detailMilestone" class="milestone-details">
                <h3 class="detail-heading">里程碑详情</h3>
                <div class="detail-row">
                  <label>标题</label>
                  <el-input v-model="detailMilestone.title" :readonly="!permissions?.canEdit || !editingLatest" />
                </div>
                <div class="detail-row">
                  <label>目标</label>
                  <el-input v-model="detailMilestone.objective" type="textarea" :readonly="!canEditCurrent" />
                </div>
                <div class="detail-row">
                  <label>描述</label>
                  <el-input v-model="detailMilestone.description" type="textarea" :readonly="!canEditCurrent" placeholder="里程碑描述" />
                </div>
                <div class="detail-row">
                  <label>目标日期</label>
                  <span :id="`planning-${detailMilestone.tempKey}-targetDate`">
                    <el-date-picker v-model="detailMilestone.targetDate" value-format="YYYY-MM-DD" :disabled="!canEditCurrent" :disabled-date="milestoneDateDisabled" />
                  </span>
                </div>
                <div class="detail-row">
                  <label>参考来源</label>
                  <el-select v-model="detailMilestone.sourceRefs" multiple :disabled="!canEditCurrent">
                    <el-option v-for="source in draft.sources" :key="source.ref" :label="source.documentName" :value="source.ref" />
                  </el-select>
                </div>
              </div>

              <EmptyState v-else compact title="选择任务查看详情" description="点击左侧任务在右侧编辑完整信息；点击里程碑标题查看里程碑信息。" />
            </aside>
          </div>
          <div class="actions">
            <el-tooltip :disabled="dirty" content="草案尚未修改，修改后方可保存新版本" placement="top">
              <span>
                <el-button v-if="permissions?.canEdit && editingLatest" :disabled="!dirty" @click="save">保存新版本</el-button>
              </span>
            </el-tooltip>
            <el-button v-if="permissions?.canRestore && !editingLatest" @click="restore">恢复为新版本</el-button>
            <template v-if="permissions?.canConfirm && editingLatest">
              <div
                v-if="titleConflictCount > 0"
                class="title-conflict-warning"
                role="alert"
                data-test="title-conflict-warning"
              >
                <strong>{{ titleConflictSummary }}，请核对后再确认</strong>
                <ul>
                  <li v-for="entry in titleConflictEntries" :key="entry.key">{{ entry.targetType === 'MILESTONE' ? '里程碑' : '任务' }}「{{ entry.title }}」</li>
                </ul>
              </div>
              <span>将创建 {{ confirmationSummary.milestones }} 里程碑 / {{ confirmationSummary.tasks }} 任务 / {{ confirmationSummary.dependencies }} 依赖；未分配 {{ confirmationSummary.unassigned }}</span>
              <el-checkbox v-model="checked" data-test="planning-review-checkbox">我已检查规划</el-checkbox>
              <el-button type="success" :disabled="!checked || dirty" @click="confirm">确认并创建任务</el-button>
            </template>
            <span v-else-if="editingLatest && !permissions?.canConfirm && structuredIssues.some(i => i.severity === 'BLOCKING_EDITABLE' || i.severity === 'HARD')" class="blocking-hint">
              存在阻断性问题，请参考上方问题面板修复并保存新版本后即可确认创建任务
            </span>
          </div>
        </template>
      </section>
    </section>
    <el-dialog v-model="createVisible" title="创建规划" class="planning-dialog" :close-on-click-modal="!creatingPlan" :close-on-press-escape="!creatingPlan"><el-form label-position="top" @submit.prevent="create">
      <el-form-item label="标题"><el-input v-model="form.title" /></el-form-item><el-form-item label="目标"><el-input v-model="form.goal" type="textarea" /></el-form-item>
      <el-form-item label="约束"><el-input v-model="form.constraints" /></el-form-item><el-form-item label="开始"><el-date-picker v-model="form.planStartDate" value-format="YYYY-MM-DD" :disabled-date="formStartDisabled" /></el-form-item>
      <el-form-item label="截止"><el-date-picker v-model="form.planDueDate" value-format="YYYY-MM-DD" :disabled-date="formDueDisabled" /></el-form-item><el-form-item label="最大任务数"><el-input-number v-model="form.maxTaskCount" :min="1" :max="40" :step="1" controls-position="right" /></el-form-item>
      <el-form-item label="可用参考文档（最多 10 个）"><el-select v-model="form.documentIds" multiple :multiple-limit="10"><el-option v-for="document in documents" :key="document.id" :label="document.displayName" :value="document.id" /></el-select></el-form-item>
      <el-form-item label="生成模型">
        <AiModelSelector
          v-model="selectedModelConfigId"
          :disabled="creatingPlan"
          :disabled-reason="creatingPlan ? '当前规划正在生成，结束后可切换模型' : ''"
          aria-label="选择规划生成模型"
          placeholder="选择规划模型"
          data-test="planning-create-model-selector"
        />
      </el-form-item>
      <el-button native-type="submit" type="primary" :disabled="creatingPlan || !selectedModelConfigId">{{ creatingPlan ? '正在创建…' : '创建并生成' }}</el-button>
    </el-form></el-dialog>
    <el-dialog v-model="saveDialogVisible" title="保存新版本" class="planning-dialog">
      <el-form label-position="top">
        <el-form-item label="修改说明（可选）">
          <el-input v-model="saveComment" type="textarea" placeholder="描述本次修改的内容..." />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="saveDialogVisible = false">取消</el-button>
        <el-button type="primary" @click="confirmSave">确认保存</el-button>
      </template>
    </el-dialog>
  </main>
</template>

<style scoped>
.planning-page { display: flex; flex-direction: column; gap: 12px; min-height: calc(100dvh - var(--project-shell-offset)); }
.planning-page :deep(.tool-workspace-header) { min-height: 58px; padding: 12px 18px; border: 1px solid var(--color-border); border-radius: var(--radius-card); background: var(--color-surface); }
.planning-page :deep(.tool-workspace-copy strong) { font-size: 18px; }
.planning-page :deep(.tool-workspace-copy small) { font-size: 13.5px; }
.planning-page .planning-layout { flex: 1; min-height: 420px; grid-template-columns: minmax(260px, 320px) minmax(0, 1fr); gap: 14px; align-items: stretch; }
.planning-page .planning-list-panel { border-radius: var(--radius-card); background: var(--color-surface); box-shadow: var(--shadow-card); }
.planning-page .planning-list-panel { min-width: 0; overflow: hidden; }
.planning-page .planning-panel-head { display: flex; align-items: baseline; justify-content: space-between; padding: 12px 14px; border-bottom: 1px solid var(--color-border); color: var(--color-text-secondary); font-size: 12px; }
.planning-page .planning-panel-head strong { color: var(--color-text); font-size: 13px; }
.planning-page .planning-list-item { display: grid; gap: 4px; width: 100%; padding: 12px 14px; border: 0; border-bottom: 1px solid var(--color-border); background: transparent; color: var(--color-text); text-align: left; cursor: pointer; }
.planning-page .planning-list-item:last-of-type { border-bottom: 0; }
.planning-page .planning-list-item:hover { background: var(--color-surface-raised); }
.planning-page .planning-list-item.is-active { background: var(--color-primary-soft); }
.planning-page .planning-item-title { overflow: hidden; font-size: 13.5px; font-weight: 600; text-overflow: ellipsis; white-space: nowrap; }
.planning-page .planning-item-meta { display: flex; align-items: center; gap: 6px; color: var(--color-text-secondary); font-size: 11.5px; }
.planning-page .planning-item-desc { overflow: hidden; color: var(--color-text-muted); font-size: 11.5px; line-height: 1.5; text-overflow: ellipsis; white-space: nowrap; }
.planning-page .planning-detail-empty, .planning-page .planning-detail-card { width: 100%; border: 1px solid var(--color-border); border-radius: var(--radius-card); background: var(--color-surface); box-shadow: var(--shadow-card); }
.planning-page .planning-detail-empty { display: grid; max-width: none; margin: 0; align-self: stretch; align-content: center; gap: 12px; min-height: 320px; padding: 24px; }
.planning-page .planning-detail-card { min-width: 0; padding: 18px 20px 22px; }
.planning-page .planning-detail-head { margin-top: 0; padding-bottom: 12px; border-bottom: 1px solid var(--color-border); }
.planning-page .planning-detail-head strong { flex: 1; min-width: 0; font-size: 16px; }
.planning-model-control { min-width: 0; }
.planning-outline { margin: 8px 0 14px; border-top: 1px solid var(--color-border); }
.planning-outline-block { padding: 12px 0; border-bottom: 1px solid var(--color-border); }
.planning-outline-heading { display: flex; margin-bottom: 8px; align-items: baseline; justify-content: space-between; gap: 10px; }
.planning-outline-heading h3 { margin: 0; color: var(--color-text); font-size: 13.5px; font-weight: 650; }
.planning-outline-heading small { color: var(--color-text-muted); font-size: 11.5px; }
.planning-repeat-list { display: grid; gap: 6px; }
.planning-repeat-row { display: grid; min-width: 0; grid-template-columns: 76px minmax(0, 1fr) auto; align-items: center; gap: 8px; }
.planning-repeat-row label { color: var(--color-text-secondary); font-size: 12px; }
.planning-outline-add { margin-top: 8px; }
.planning-page .planning-note { width: fit-content; max-width: 100%; padding: 8px 12px; border: 1px solid var(--color-border); border-radius: var(--radius-control); background: var(--color-surface-raised); color: var(--color-text-secondary); font-size: 12.5px; line-height: 1.6; }
.planning-page .planning-note p { margin: 3px 0 0; }
.planning-page .planning-error-bar { width: fit-content; max-width: 100%; margin: 12px 0; padding: 8px 12px; border: 1px solid var(--color-danger-border); border-radius: var(--radius-control); background: var(--color-danger-soft); color: var(--color-danger); font-size: 13px; line-height: 1.55; }
.planning-page .planning-empty-actions { display: flex; justify-content: center; gap: 8px; }
.planning-page .planning-detail { border-radius: var(--radius-surface); background: var(--color-surface-raised); }
.planning-page .milestone-section { border-radius: var(--radius-surface); background: var(--color-surface); }
.planning-page .milestone-header { border-radius: 0; }
.planning-page .task-row { border-radius: var(--radius-control); }
.planning-page .title-conflict-warning { border-radius: var(--radius-surface); }
.planning-page .blocking-hint { border-radius: var(--radius-control); }
.milestone-expand-icon { display: inline-grid; place-items: center; flex: none; }
.milestone-expand-icon .el-icon { font-size: 13px; transition: transform 180ms ease-out; }
.milestone-expand-icon.is-expanded .el-icon { transform: rotate(90deg); }

.planning-structure {
  display: grid;
  grid-template-columns: minmax(260px, 340px) minmax(0, 1fr);
  gap: 16px;
  margin-top: 16px;
  align-items: start;
}

.planning-tree {
  min-width: 0;
}

.planning-detail {
  border: 1px solid var(--color-border);
  border-radius: 8px;
  background: var(--color-surface);
  padding: 16px;
  min-width: 0;
}

.milestone-section {
  border: 1px solid var(--color-border);
  border-radius: 8px;
  margin-bottom: 16px;
  overflow: hidden;
}

.milestone-pending {
  background-color: var(--color-warning-soft);
  border-color: var(--color-warning);
}

.milestone-header {
  background: var(--color-surface-raised);
  padding: 12px 16px;
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  cursor: pointer;
  user-select: none;
  border-radius: 6px;
  transition: background-color 0.15s ease;
}

.milestone-header:focus-visible {
  outline: 2px solid var(--color-primary);
  outline-offset: 2px;
}

.milestone-pending .milestone-header {
  background: var(--color-warning-soft);
}

.milestone-expand-icon {
  width: 20px;
  text-align: center;
  color: var(--color-text-secondary);
  font-size: 12px;
}

.milestone-title-row {
  display: flex;
  align-items: center;
  gap: 12px;
  flex: 1;
}

.milestone-title {
  margin: 0;
  font-size: 16px;
  font-weight: 600;
}

.milestone-date {
  color: var(--color-text-secondary);
  font-size: 13px;
}

.milestone-stats {
  display: flex;
  gap: 12px;
  font-size: 13px;
  color: var(--color-text-secondary);
}

.stat-unassigned {
  color: var(--color-warning);
  font-weight: 500;
}

.milestone-actions {
  display: flex;
  gap: 8px;
}

.milestone-details {
  padding: 16px;
  border-top: 1px solid var(--color-border);
}

.detail-row {
  margin-bottom: 12px;
}

.detail-row label {
  display: block;
  font-size: 13px;
  color: var(--color-text-secondary);
  margin-bottom: 4px;
}

.detail-row-inline {
  display: flex;
  gap: 16px;
  margin-bottom: 12px;
}

.detail-item {
  flex: 1;
}

.detail-item label {
  display: block;
  font-size: 13px;
  color: var(--color-text-secondary);
  margin-bottom: 4px;
}

.task-list {
  padding: 0 16px 16px;
}

.task-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  width: 100%;
  border: 1px solid var(--color-border);
  border-radius: 6px;
  padding: 8px 10px;
  margin-top: 8px;
  background: var(--color-surface);
  font: inherit;
  text-align: left;
  cursor: pointer;
}

.task-row:hover {
  border-color: var(--color-border-strong);
  background: var(--color-surface-raised);
}

.task-row.is-selected {
  border-color: var(--color-primary);
  background: var(--color-primary-soft);
}

.task-unassigned {
  border-color: var(--color-warning);
}

.task-row-title {
  font-weight: 500;
  font-size: 14px;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.task-row-meta {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}

.task-row-badge {
  font-size: 12px;
  color: var(--color-warning);
  font-weight: 500;
}

.task-row-priority {
  font-size: 12px;
  color: var(--color-text-secondary);
}

.task-empty {
  margin: 8px 0 0;
  font-size: 13px;
  color: var(--color-text-muted);
}

.tree-add-milestone {
  margin-top: 8px;
  width: 100%;
}

.detail-panel-close {
  display: none;
  justify-content: flex-end;
}

.detail-heading {
  margin: 0 0 12px;
  font-size: 15px;
  font-weight: 600;
}

.task-details {
  padding: 0;
}

.task-actions {
  margin-top: 12px;
  padding-top: 12px;
  border-top: 1px solid var(--color-border);
}

/* 选择框样式 - 使其更大更长 */
:deep(.el-select) {
  width: 100%;
}

:deep(.el-select .el-input__wrapper) {
  min-height: 36px;
}

/* 里程碑详情中的选择框 */
.milestone-details :deep(.el-select) {
  width: 100%;
}

/* 任务详情中的选择框 */
.task-details :deep(.el-select) {
  width: 100%;
}

.detail-row {
  margin-bottom: 12px;
  width: 100%;
}

.actions {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  margin-top: 16px;
}

.blocking-hint {
  font-size: 13px;
  color: var(--color-danger);
  background: var(--color-danger-soft);
  padding: 4px 8px;
  border-radius: 4px;
}

.title-conflict-warning {
  flex: 1 0 100%;
  padding: 10px 12px;
  border: 1px solid var(--color-warning);
  border-radius: 6px;
  background: var(--color-warning-soft);
  color: var(--color-text);
  font-size: 13px;
}

.title-conflict-warning ul {
  margin: 6px 0 0;
  padding-left: 20px;
}

@media (max-width: 900px) {
  .planning-page { min-height: calc(100dvh - var(--project-shell-offset)); }
  .planning-page .planning-layout { grid-template-columns: minmax(0, 1fr); min-height: 0; align-items: start; }
  .planning-page .planning-list-panel { max-height: 260px; overflow-y: auto; }
  .planning-page .planning-detail-empty { min-height: 240px; }
  .planning-page .planning-detail-card { padding: 14px; }
  .planning-structure {
    grid-template-columns: 1fr;
    gap: 10px;
  }

  .planning-detail {
    position: fixed;
    inset: 0;
    z-index: 60;
    border-radius: 0;
    padding-top: 8px;
    overflow-y: auto;
    background: var(--color-page);
    transform: translateX(100%);
    transition: transform var(--transition-duration) ease;
  }

  .planning-structure.detail-open .planning-detail {
    transform: none;
  }

  .detail-panel-close {
    display: flex;
  }
}
@media (max-width: 640px) {
  .planning-page :deep(.tool-workspace-header) { align-items: flex-start; padding: 10px 12px; }
  .planning-page :deep(.tool-workspace-actions) { flex-wrap: wrap; }
  .planning-page .planning-detail-head { align-items: flex-start; }
  .planning-page .planning-detail-head strong { flex: 1 0 100%; }
  .planning-repeat-row { grid-template-columns: minmax(0, 1fr) auto; gap: 5px 8px; }
  .planning-repeat-row label { grid-column: 1 / -1; }
  .planning-page .milestone-header { gap: 8px; padding: 10px 12px; }
  .planning-page .milestone-title-row { min-width: 0; flex-wrap: wrap; gap: 5px 8px; }
  .planning-page .milestone-stats { width: 100%; margin-left: 28px; }
  .planning-page .milestone-actions { width: 100%; margin-left: 28px; }
  .planning-page .detail-row-inline { flex-direction: column; gap: 8px; }
  .planning-page .title-conflict-warning { min-width: 0; }
}
</style>
