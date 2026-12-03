<script setup lang="ts">
import { computed, type Component } from 'vue'
import { CircleCheck, CircleClose, Loading, MoreFilled, WarningFilled } from '@element-plus/icons-vue'
import type { AgentActivity } from './agent-activity'

const props = defineProps<{ items: AgentActivity[] }>()

interface ActivityGroupEntry { kind: 'group'; key: string; title: string; count: number; items: AgentActivity[] }
type DisplayEntry = AgentActivity | ActivityGroupEntry

const CATEGORY_TITLES: Record<string, string> = {
  tasks: '查询任务与进度',
  milestones: '检查里程碑',
  people: '查看成员与项目记忆',
  knowledge: '检索项目知识',
  overview: '读取项目概况',
  misc: '查阅项目资料',
}

/** 展示层语义归类：相邻的已完成读取/检索操作按用户可理解的操作类型合并，
 *  组内保留全部真实事件行；失败、审批、等待与在途行永远独立可见。 */
function categoryOf(activity: AgentActivity): string {
  const tool = activity.tool
  if (/task|progress|dashboard/.test(tool)) return 'tasks'
  if (/milestone/.test(tool)) return 'milestones'
  if (/member|memor/.test(tool)) return 'people'
  if (/knowledge|question|answer/.test(tool)) return 'knowledge'
  if (/overview|audit/.test(tool)) return 'overview'
  return 'misc'
}

const entries = computed<DisplayEntry[]>(() => {
  const out: DisplayEntry[] = []
  let bucket: AgentActivity[] = []
  const flush = () => {
    if (bucket.length >= 3) {
      const categories = new Set(bucket.map(categoryOf))
      const first = [...categories][0]
      const category = categories.size === 1 && first ? first : 'misc'
      const title = CATEGORY_TITLES[category] ?? CATEGORY_TITLES.misc
      out.push({ kind: 'group', key: `group:${bucket[0].key}`, title, count: bucket.length, items: bucket })
    } else out.push(...bucket)
    bucket = []
  }
  for (const item of props.items) {
    if (item.kind === 'narration') { flush(); out.push(item); continue }
    if (item.status === 'done' && (item.kind === 'read' || item.kind === 'search')) { bucket.push(item); continue }
    flush(); out.push(item)
  }
  flush()
  return out
})

const STATUS_ICON: Record<string, Component> = {
  done: CircleCheck,
  running: Loading,
  failed: CircleClose,
  waiting: WarningFilled,
}

function activityIcon(activity: AgentActivity): Component {
  return STATUS_ICON[activity.status] ?? MoreFilled
}

function activityTech(act: AgentActivity): string {
  return act.raw.map((e) => {
    const p = (e.payload ?? {}) as Record<string, unknown>
    const parts = [String(e.type)]
    if (typeof p.toolName === 'string' && p.toolName) parts.push(`tool=${p.toolName}`)
    if (typeof p.errorCode === 'string' && p.errorCode) parts.push(`errorCode=${p.errorCode}`)
    if (typeof p.durationMs === 'number' && p.durationMs > 0) parts.push(`${Math.round(p.durationMs)}ms`)
    return parts.join(' · ')
  }).join('\n')
}
</script>

<template>
  <div class="activity-list" aria-label="执行步骤列表">
    <template v-for="entry in entries" :key="entry.key">
      <div v-if="entry.kind === 'narration'" class="narration" :data-test="entry.key">
        <p>{{ entry.detail }}</p>
      </div>
      <details v-else-if="entry.kind === 'group'" class="activity-card" :data-test="entry.key">
        <summary>
          <span class="activity-glyph done" aria-hidden="true"><component :is="CircleCheck" /></span>
          <span class="activity-title">{{ entry.title }}</span>
          <span class="activity-meta">{{ entry.count }} 项查询</span>
        </summary>
        <div class="group-items">
          <div v-for="act in entry.items" :key="act.key" class="activity" :class="[act.kind, act.status]">
            <div class="activity-body">
              <div class="activity-title">{{ act.title }}</div>
              <div v-if="act.detail" class="activity-detail">{{ act.detail }}</div>
              <div v-if="act.count != null || act.durationMs != null" class="activity-meta">
                <span v-if="act.count != null">{{ act.count }} 条</span>
                <span v-if="act.durationMs != null">{{ (act.durationMs / 1000).toFixed(1) }}s</span>
              </div>
            </div>
          </div>
        </div>
      </details>
      <details
        v-else
        class="activity"
        :class="[entry.kind, entry.status]"
        :open="entry.kind === 'waiting'"
        :data-test="entry.key"
      >
        <summary>
          <span class="activity-glyph" :class="entry.status" :aria-label="entry.status">
            <component :is="activityIcon(entry)" />
          </span>
          <span class="activity-body-inline">
            <span class="activity-title">{{ entry.title }}</span>
            <span v-if="entry.status === 'failed'" class="activity-badge failed">失败</span>
            <span v-else-if="entry.status === 'waiting'" class="activity-badge waiting">待处理</span>
          </span>
          <span v-if="entry.count != null || entry.durationMs != null" class="activity-meta">
            <span v-if="entry.count != null">{{ entry.count }} 条</span>
            <span v-if="entry.durationMs != null">{{ (entry.durationMs / 1000).toFixed(1) }}s</span>
          </span>
        </summary>
        <div v-if="entry.detail" class="activity-detail">{{ entry.detail }}</div>
        <details v-if="activityTech(entry)" class="tech-details"><summary>技术详情</summary><pre>{{ activityTech(entry) }}</pre></details>
      </details>
    </template>
  </div>
</template>

<style scoped>
.activity-list { position: relative; display: grid; gap: 2px; padding: 2px 0 2px 8px; }
.activity-list::before { position: absolute; top: 14px; bottom: 14px; left: 17px; width: 1px; background: var(--color-border); content: ""; }
.activity,.activity-card { position: relative; border: 0; border-radius: 0; background: transparent; }
.activity>summary,.activity-card>summary { display: flex; align-items: center; gap: 9px; min-height: 34px; padding: 5px 8px; cursor: pointer; list-style: none; border-radius: var(--radius-control); }
.activity>summary::-webkit-details-marker,.activity-card>summary::-webkit-details-marker { display: none; }
.activity>summary:hover,.activity-card>summary:hover { background: var(--color-surface); }
.activity-glyph { z-index: 1; display: inline-grid; flex: none; width: 20px; height: 20px; place-items: center; border: 1px solid var(--color-border); border-radius: 50%; background: var(--color-surface-raised); color: var(--color-success); }
.activity-glyph svg { width: 12px; height: 12px; }
.activity.running .activity-glyph { border-color: var(--color-primary); color: var(--color-primary); animation: pulse 1.2s infinite; }
.activity.failed .activity-glyph,.activity.failure .activity-glyph { border-color: var(--color-danger); color: var(--color-danger); }
.activity.waiting .activity-glyph,.activity.approval .activity-glyph { border-color: var(--color-warning); color: var(--color-warning); }
.activity-title { flex: 1; min-width: 0; overflow: hidden; color: var(--color-text); font-size: 12.5px; font-weight: 550; text-overflow: ellipsis; white-space: nowrap; }
.activity-body-inline { display: flex; flex: 1; min-width: 0; align-items: center; gap: 8px; }
.activity-badge { flex: none; padding: 1px 8px; border: 1px solid var(--color-border); border-radius: 999px; font-size: 10.5px; }
.activity-badge.failed { border-color: var(--color-danger); background: var(--color-danger-soft); color: var(--color-danger); }
.activity-badge.waiting { border-color: var(--color-warning); background: var(--color-warning-soft); color: var(--color-warning); }
.activity-card>summary .activity-title { flex: 1; }
.activity-card>summary::after { width: 7px; height: 7px; margin-left: auto; border: solid var(--color-text-muted); border-width: 0 1.5px 1.5px 0; content: ""; transform: rotate(45deg); transition: transform 160ms ease; }
.activity-card[open]>summary::after { transform: rotate(225deg); }
.activity-card>.group-items { display: grid; gap: 1px; margin-left: 27px; padding: 2px 0 6px 7px; border-left: 1px solid var(--color-border); }
.activity-detail { padding: 0 10px 8px 38px; color: var(--color-text-secondary); font-size: 12px; line-height: 1.55; }
.activity-meta { display: flex; flex: none; gap: 8px; color: var(--color-text-muted); font-size: 11px; }
.activity.proposal { border-radius: var(--radius-control); background: var(--color-primary-soft); }
.activity.approval { border-radius: var(--radius-control); background: var(--color-warning-soft); }
.activity.failure,.activity.failed { border-radius: var(--radius-control); background: var(--color-danger-soft); }
.narration { display: flex; max-width: 76ch; align-items: flex-start; gap: 8px; margin: 6px 0; padding-left: 28px; }
.narration p { margin: 0; color: var(--color-text-secondary); font-size: 12.5px; line-height: 1.6; }
.tech-details { margin: 0 0 8px 38px; }
.tech-details pre { overflow-x: auto; margin: 6px 0; padding: 10px; border: 1px solid var(--color-border); border-radius: var(--radius-control); background: var(--color-surface-raised); color: var(--color-text-secondary); font-size: 11.5px; }
.tech-details summary { color: var(--color-text-muted); cursor: pointer; font-size: 11.5px; }
@keyframes pulse { 0% { opacity: 1; } 50% { opacity: .35; } 100% { opacity: 1; } }
</style>
