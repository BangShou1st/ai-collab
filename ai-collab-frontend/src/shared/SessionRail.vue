<script lang="ts">
export interface SessionRailItem {
  id: string
  title: string
  updatedAt: string
  timeLabel?: string | null
  statusTone?: 'run' | 'wait' | 'fail' | 'done' | 'idle' | null
  statusLabel?: string | null
  canManage?: boolean
}
</script>

<script setup lang="ts">
import { computed, nextTick, ref } from 'vue'
import { Fold, MoreFilled, Plus } from '@element-plus/icons-vue'

const props = withDefaults(
  defineProps<{
    items: SessionRailItem[]
    activeId: string
    title?: string
    countLabel?: string
    createLabel?: string
    loading?: boolean
    createDisabled?: boolean
    emptyTitle?: string
    emptyDescription?: string
    loadingTestId?: string
    onRename?: (item: SessionRailItem, title: string) => Promise<boolean | void> | boolean | void
    onDelete?: (item: SessionRailItem) => void
  }>(),
  {
    title: '会话',
    countLabel: '',
    createLabel: '新建会话',
    loading: false,
    createDisabled: false,
    emptyTitle: '还没有会话',
    emptyDescription: '发送首条消息后自动创建会话',
    loadingTestId: 'session-loading',
    onRename: undefined,
    onDelete: undefined,
  },
)

const emit = defineEmits<{
  select: [id: string]
  create: []
  toggle: []
}>()

const editingId = ref('')
const editingTitle = ref('')
const renameError = ref('')
const renameInput = ref<HTMLInputElement | null>(null)

const groupedItems = computed(() => {
  const groups: Array<{ label: string; items: SessionRailItem[] }> = [
    { label: '今天', items: [] },
    { label: '7 天内', items: [] },
    { label: '更早', items: [] },
  ]
  const now = Date.now()
  for (const item of props.items) {
    const at = Date.parse(item.updatedAt)
    const days = Number.isFinite(at) ? (now - at) / 86_400_000 : Number.POSITIVE_INFINITY
    if (days < 1) groups[0].items.push(item)
    else if (days <= 7) groups[1].items.push(item)
    else groups[2].items.push(item)
  }
  return groups.filter((group) => group.items.length > 0)
})

function timeLabel(item: SessionRailItem): string {
  if (item.timeLabel) return item.timeLabel
  const date = new Date(item.updatedAt)
  if (!Number.isFinite(date.getTime())) return '时间未知'
  const now = new Date()
  return date.toDateString() === now.toDateString()
    ? date.toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit' })
    : date.toLocaleDateString('zh-CN', { month: 'numeric', day: 'numeric' })
}

function setRenameInput(element: Element | { $el?: Element } | null): void {
  const root = element && '$el' in element ? element.$el : element
  renameInput.value = root instanceof HTMLInputElement ? root : null
}

function beginRename(item: SessionRailItem): void {
  editingId.value = item.id
  editingTitle.value = item.title
  renameError.value = ''
  void nextTick(() => {
    renameInput.value?.focus()
    renameInput.value?.select()
  })
}

function cancelRename(): void {
  editingId.value = ''
  editingTitle.value = ''
  renameError.value = ''
}

async function saveRename(item: SessionRailItem): Promise<void> {
  const title = editingTitle.value.trim()
  if (!title) {
    renameError.value = '会话名称不能为空'
    renameInput.value?.focus()
    return
  }
  if (Array.from(title).length > 160) {
    renameError.value = '会话名称不能超过 160 个字符'
    renameInput.value?.focus()
    return
  }
  if (title === item.title) {
    cancelRename()
    return
  }
  try {
    const result = await props.onRename?.(item, title)
    if (result === false) {
      renameInput.value?.focus()
      return
    }
    cancelRename()
  } catch {
    renameInput.value?.focus()
  }
}
</script>

<template>
  <aside class="session-rail" aria-label="会话历史">
    <div class="rail-head">
      <div class="rail-heading">
        <strong>{{ title }}</strong>
        <small>{{ countLabel || `${items.length} 个会话` }}</small>
      </div>
      <button
        class="icon-button"
        type="button"
        aria-label="收起会话"
        title="收起会话"
        @click="emit('toggle')"
      >
        <el-icon><Fold /></el-icon>
      </button>
    </div>
    <button class="new-session" type="button" :disabled="createDisabled" @click="emit('create')">
      <el-icon><Plus /></el-icon>{{ createLabel }}
    </button>
    <div class="session-groups">
      <div
        v-if="loading && !items.length"
        class="session-skeleton"
        :data-test="loadingTestId"
        role="status"
        aria-label="正在加载会话"
      >
        <span v-for="row in 3" :key="row" />
      </div>
      <section v-for="group in groupedItems" :key="group.label" class="session-group">
        <p class="session-group-label">{{ group.label }}</p>
        <div
          v-for="item in group.items"
          :key="item.id"
          class="session-row"
          :class="{ active: item.id === activeId, editing: editingId === item.id }"
        >
          <div v-if="editingId === item.id" class="session-edit">
            <input
              :ref="setRenameInput"
              v-model="editingTitle"
              class="session-rename-input"
              aria-label="会话名称"
              @keydown.enter.prevent="saveRename(item)"
              @keydown.esc.prevent="cancelRename"
              @click.stop
            />
            <div class="session-edit-actions">
              <button type="button" @click="saveRename(item)">保存</button>
              <button type="button" @click="cancelRename">取消</button>
            </div>
            <p v-if="renameError" class="session-rename-error" role="alert">{{ renameError }}</p>
          </div>
          <template v-else>
            <button
              class="session"
              type="button"
              :class="{ active: item.id === activeId }"
              :title="item.title"
              @click="emit('select', item.id)"
            >
              <span class="session-title">{{ item.title }}</span>
              <span class="session-meta">
                <i v-if="item.statusTone" class="dot" :class="item.statusTone" aria-hidden="true" />
                <span v-if="item.statusLabel">{{ item.statusLabel }}</span>
                <span>{{ timeLabel(item) }}</span>
              </span>
            </button>
            <el-dropdown
              v-if="item.canManage !== false"
              trigger="click"
              placement="bottom-end"
              class="session-overflow"
            >
              <button
                class="overflow-trigger"
                type="button"
                :aria-label="`${item.title} 的更多操作`"
                title="更多操作"
                @click.stop
              >
                <el-icon><MoreFilled /></el-icon>
              </button>
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item data-test="session-rename" @click="beginRename(item)"
                    >重命名</el-dropdown-item
                  >
                  <el-dropdown-item
                    v-if="onDelete"
                    data-test="session-delete"
                    divided
                    class="danger-item"
                    @click="onDelete?.(item)"
                  >
                    删除
                  </el-dropdown-item>
                </el-dropdown-menu>
              </template>
            </el-dropdown>
          </template>
        </div>
      </section>
      <div v-if="!loading && !items.length" class="session-empty">
        <strong>{{ emptyTitle }}</strong>
        <p>{{ emptyDescription }}</p>
        <button type="button" class="text-action" @click="emit('create')">开始新会话</button>
      </div>
    </div>
    <slot name="footer" />
  </aside>
</template>

<style scoped>
.session-rail {
  display: flex;
  min-width: 0;
  min-height: 0;
  padding: 12px 10px;
  flex-direction: column;
  overflow: hidden;
  border-right: 1px solid var(--color-border);
  background: var(--color-surface-raised);
}
.rail-head {
  display: flex;
  min-height: 52px;
  padding: 4px 4px 10px;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.rail-heading {
  display: grid;
  min-width: 0;
  gap: 3px;
}
.rail-heading strong {
  color: var(--color-text);
  font-size: 13px;
  font-weight: 650;
}
.rail-heading small {
  color: var(--color-text-muted);
  font-size: 11.5px;
}
.icon-button {
  display: inline-grid;
  width: 30px;
  height: 30px;
  padding: 0;
  flex: none;
  place-items: center;
  border: 1px solid transparent;
  border-radius: var(--radius-control);
  background: transparent;
  color: var(--color-text-secondary);
  cursor: pointer;
  font-size: 16px;
}
.icon-button:hover {
  border-color: var(--color-border);
  background: var(--color-surface);
  color: var(--color-text);
}
.new-session {
  display: flex;
  width: 100%;
  min-height: 36px;
  padding: 6px 10px;
  align-items: center;
  justify-content: center;
  gap: 7px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-control);
  background: var(--color-surface);
  color: var(--color-text);
  cursor: pointer;
  font: inherit;
  font-size: 12.5px;
  transition:
    border-color 160ms ease-out,
    color 160ms ease-out,
    background 160ms ease-out;
}
.new-session:hover {
  border-color: var(--color-primary-soft);
  background: var(--color-surface-raised);
  color: var(--color-primary);
}
.new-session:disabled {
  cursor: not-allowed;
  opacity: 0.55;
}
.session-groups {
  min-height: 0;
  flex: 1;
  padding: 8px 0;
  overflow-y: auto;
}
.session-group + .session-group {
  margin-top: 6px;
}
.session-group-label {
  margin: 8px 8px 4px;
  color: var(--color-text-muted);
  font-size: 11px;
  letter-spacing: 0.03em;
}
.session-row {
  display: flex;
  min-width: 0;
  padding: 2px;
  align-items: center;
  gap: 2px;
  border: 1px solid transparent;
  border-radius: var(--radius-control);
  transition:
    background 150ms ease-out,
    border-color 150ms ease-out;
}
.session-row:hover,
.session-row:focus-within {
  border-color: var(--color-border);
  background: var(--color-surface);
}
.session-row.active {
  border-color: var(--color-primary-soft);
  background: var(--color-primary-soft);
}
.session {
  display: grid;
  min-width: 0;
  min-height: 42px;
  padding: 6px 8px;
  flex: 1;
  align-content: center;
  gap: 3px;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: var(--color-text);
  cursor: pointer;
  text-align: left;
}
.session-title {
  overflow: hidden;
  color: var(--color-text);
  font-size: 12.5px;
  font-weight: 550;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.session-row.active .session-title {
  color: var(--color-primary);
}
.session-meta {
  display: flex;
  min-width: 0;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  color: var(--color-text-muted);
  font-size: 11px;
}
.dot {
  display: inline-block;
  width: 7px;
  height: 7px;
  flex: none;
  border-radius: 50%;
  background: var(--color-border-strong);
}
.dot.run {
  background: var(--color-primary);
  box-shadow: 0 0 0 3px var(--color-primary-soft);
}
.dot.wait {
  background: var(--color-warning);
}
.dot.fail {
  background: var(--color-danger);
}
.dot.done {
  background: var(--color-success);
}
.dot.idle {
  background: var(--color-border-strong);
}
.session-overflow {
  flex: none;
}
.overflow-trigger {
  display: inline-grid;
  width: 28px;
  height: 28px;
  padding: 0;
  place-items: center;
  border: 1px solid transparent;
  border-radius: 8px;
  background: transparent;
  color: var(--color-text-muted);
  cursor: pointer;
  opacity: 0;
  transition:
    opacity 150ms ease-out,
    background 150ms ease-out,
    color 150ms ease-out;
}
.session-row:hover .overflow-trigger,
.session-row:focus-within .overflow-trigger {
  opacity: 1;
}
.overflow-trigger:focus-visible {
  opacity: 1;
}
.overflow-trigger:hover {
  background: var(--color-surface-raised);
  color: var(--color-text);
}
.session-edit {
  display: grid;
  min-width: 0;
  padding: 4px;
  flex: 1;
  gap: 5px;
}
.session-rename-input {
  width: 100%;
  min-height: 30px;
  padding: 5px 7px;
  border: 1px solid var(--color-primary);
  border-radius: 7px;
  outline: none;
  background: var(--color-surface);
  color: var(--color-text);
  font: inherit;
  font-size: 12.5px;
}
.session-edit-actions {
  display: flex;
  justify-content: flex-end;
  gap: 5px;
}
.session-edit-actions button {
  padding: 3px 7px;
  border: 1px solid var(--color-border);
  border-radius: 7px;
  background: var(--color-surface-raised);
  color: var(--color-text-secondary);
  cursor: pointer;
  font: inherit;
  font-size: 11px;
}
.session-edit-actions button:first-child {
  border-color: var(--color-primary-soft);
  background: var(--color-primary-soft);
  color: var(--color-primary);
}
.session-rename-error {
  margin: 0;
  color: var(--color-danger);
  font-size: 11px;
  line-height: 1.4;
}
.session-empty {
  display: grid;
  min-height: 120px;
  padding: 16px;
  align-content: center;
  justify-items: center;
  gap: 6px;
  text-align: center;
}
.session-empty strong {
  color: var(--color-text-secondary);
  font-size: 12.5px;
  font-weight: 600;
}
.session-empty p {
  margin: 0;
  color: var(--color-text-muted);
  font-size: 11.5px;
  line-height: 1.5;
}
.text-action {
  border: 0;
  background: transparent;
  color: var(--color-primary);
  cursor: pointer;
  font-size: 12px;
}
.session-skeleton {
  display: grid;
  gap: 10px;
  padding: 12px 8px;
}
.session-skeleton span {
  display: block;
  height: 14px;
  border-radius: 999px;
  background: linear-gradient(
    90deg,
    var(--color-surface-raised),
    var(--color-border),
    var(--color-surface-raised)
  );
  background-size: 200% 100%;
  animation: session-loading 1.4s ease-in-out infinite;
}
.session-skeleton span:nth-child(2) {
  width: 78%;
}
.session-skeleton span:nth-child(3) {
  width: 58%;
}
@keyframes session-loading {
  0% {
    background-position: 100% 0;
  }
  100% {
    background-position: -100% 0;
  }
}
@media (prefers-reduced-motion: reduce) {
  .session-row,
  .overflow-trigger,
  .new-session {
    transition: none;
  }
  .session-skeleton span {
    animation: none;
  }
}
</style>
