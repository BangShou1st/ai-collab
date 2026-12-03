<script setup lang="ts">
import { onMounted, ref, computed } from 'vue'
import { useRoute } from 'vue-router'
import { showApiError } from '../../api/api-result'
import { taskStatusLabel } from '../../shared/display-labels'
import EmptyState from '../../shared/EmptyState.vue'
import PageHeader from '../../shared/PageHeader.vue'
import { projectApi } from '../project/project-api'
import type { Project } from '../project/types'
import { visualizationApi, type GraphNode, type GraphEdge } from './visualization-api'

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

const nodes = ref<GraphNode[]>([])
const edges = ref<GraphEdge[]>([])
const loading = ref(false)
const hoveredEdge = ref<string | null>(null)

const project = ref<Project | null>(null)

async function load(): Promise<void> {
  loading.value = true
  try {
    const [result, projectResult] = await Promise.all([
      visualizationApi.dependencyGraph(projectId),
      projectApi.get(projectId),
    ])
    nodes.value = result.data.nodes
    edges.value = result.data.edges
    project.value = projectResult.data
  } catch (error) {
    showApiError(error, '任务依赖图加载')
  } finally {
    loading.value = false
  }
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

const graphNodes = computed(() => {
  const levels = new Map(nodes.value.map(node => [node.id, 0]))
  for (let pass = 0; pass < nodes.value.length; pass++) {
    let changed = false
    for (const edge of edges.value) {
      const source = levels.get(edge.source) ?? 0
      const target = levels.get(edge.target) ?? 0
      if (target < source + 1 && source + 1 < nodes.value.length) {
        levels.set(edge.target, source + 1)
        changed = true
      }
    }
    if (!changed) break
  }
  const levelCounts = new Map<number, number>()
  return nodes.value.map(node => {
    const level = levels.get(node.id) ?? 0
    const position = levelCounts.get(level) ?? 0
    levelCounts.set(level, position + 1)
    return {
      ...node,
      x: 130 + level * 250,
      y: 75 + position * 100,
    }
  })
})

const graphWidth = computed(() => Math.max(760, ...graphNodes.value.map(node => node.x + 130)))
const graphHeight = computed(() => Math.max(360, ...graphNodes.value.map(node => node.y + 75)))

function getEdgePath(edge: GraphEdge): string {
  const sourceNode = graphNodes.value.find(n => n.id === edge.source)
  const targetNode = graphNodes.value.find(n => n.id === edge.target)
  if (!sourceNode || !targetNode) return ''

  const x1 = sourceNode.x + 90
  const y1 = sourceNode.y
  const x2 = targetNode.x - 90
  const y2 = targetNode.y

  // Calculate control points for smooth cubic Bezier curve
  const dx = x2 - x1
  const dy = y2 - y1
  const dist = Math.sqrt(dx * dx + dy * dy)

  // Use horizontal control points for a smooth S-curve
  const cx1 = x1 + dist * 0.4
  const cy1 = y1
  const cx2 = x2 - dist * 0.4
  const cy2 = y2

  return `M ${x1} ${y1} C ${cx1} ${cy1} ${cx2} ${cy2} ${x2} ${y2}`
}

function edgeKey(edge: GraphEdge): string {
  return `${edge.source}-${edge.target}`
}

function onEdgeEnter(edge: GraphEdge): void {
  hoveredEdge.value = edgeKey(edge)
}

function onEdgeLeave(): void {
  hoveredEdge.value = null
}

onMounted(load)
</script>

<template>
  <main class="workspace-page" :class="{ 'embedded-view': embedded }">
    <PageHeader
      v-if="!embedded"
      title="任务中心"
      description="依赖视图：查看任务前后置关系，定位依赖链中的阻塞点。"
    />
    <section v-loading="loading" class="graph-container">
      <EmptyState
        v-if="!loading && nodes.length === 0"
        compact
        title="暂无任务数据"
        description="建立任务与前置依赖后，这里会展示关系图。"
      />
      <div v-else class="graph-stage">
      <div class="graph-legend">
        <span><i class="todo" />待办</span><span><i class="progress" />进行中</span>
        <span><i class="blocked" />阻塞</span><span><i class="done" />完成</span>
      </div>
      <svg
        class="dependency-graph"
        :width="graphWidth"
        :height="graphHeight"
        :viewBox="`0 0 ${graphWidth} ${graphHeight}`"
        role="img"
        aria-label="任务依赖关系图，箭头从前置任务指向后续任务"
      >
        <defs>
          <marker
            id="arrowhead"
            markerWidth="10"
            markerHeight="7"
            refX="10"
            refY="3.5"
            orient="auto"
          >
            <polygon points="0 0, 10 3.5, 0 7" fill="var(--color-text-muted)" />
          </marker>
          <marker
            id="arrowhead-hover"
            markerWidth="10"
            markerHeight="7"
            refX="10"
            refY="3.5"
            orient="auto"
          >
            <polygon points="0 0, 10 3.5, 0 7" fill="var(--color-primary)" />
          </marker>
        </defs>
        <g v-for="edge in edges" :key="edgeKey(edge)">
          <!-- Wider invisible hit area for easier hover -->
          <path
            v-if="graphNodes.find(n => n.id === edge.source) && graphNodes.find(n => n.id === edge.target)"
            :d="getEdgePath(edge)"
            stroke="transparent"
            stroke-width="16"
            fill="none"
            class="edge-hit"
            @mouseenter="onEdgeEnter(edge)"
            @mouseleave="onEdgeLeave"
          />
          <path
            v-if="graphNodes.find(n => n.id === edge.source) && graphNodes.find(n => n.id === edge.target)"
            :d="getEdgePath(edge)"
            :stroke="hoveredEdge === edgeKey(edge) ? 'var(--color-primary)' : 'var(--color-text-muted)'"
            :stroke-width="hoveredEdge === edgeKey(edge) ? 3.5 : 2"
            :opacity="hoveredEdge !== null && hoveredEdge !== edgeKey(edge) ? 0.3 : 1"
            fill="none"
            :marker-end="hoveredEdge === edgeKey(edge) ? 'url(#arrowhead-hover)' : 'url(#arrowhead)'"
            class="edge-line"
            @mouseenter="onEdgeEnter(edge)"
            @mouseleave="onEdgeLeave"
          />
        </g>
        <g
          v-for="node in graphNodes"
          :key="node.id"
          class="clickable-node"
          tabindex="0"
          role="button"
          :aria-label="`查看任务“${node.title}”详情`"
          @click="emit('select-task', node.id)"
          @keydown.enter="emit('select-task', node.id)"
          @keydown.space.prevent="emit('select-task', node.id)"
        >
          <rect
            :x="node.x - 90"
            :y="node.y - 31"
            width="180"
            height="62"
            rx="10"
            :fill="getStatusColor(node.status)"
            opacity="0.9"
          />
          <text
            :x="node.x"
            :y="node.y - 5"
            text-anchor="middle"
            fill="white"
            font-size="12"
            font-weight="500"
          >
            {{ node.title.length > 14 ? node.title.substring(0, 14) + '…' : node.title }}
          </text>
          <text
            :x="node.x"
            :y="node.y + 12"
            text-anchor="middle"
            fill="white"
            font-size="10"
            opacity="0.8"
          >
            {{ node.assigneeName || '未分配' }} · {{ taskStatusLabel(node.status) }}
          </text>
          <title>{{ node.title }} · {{ taskStatusLabel(node.status) }}</title>
        </g>
      </svg>
      </div>
    </section>
  </main>
</template>

<style scoped>
.graph-container {
  padding: 0;
  overflow: auto;
}

.graph-stage { position: relative; width: max-content; min-width: 100%; }
.graph-legend {
  position: sticky;
  z-index: 2;
  top: 10px;
  left: 12px;
  display: flex;
  width: max-content;
  gap: 12px;
  padding: 7px 10px;
  border: 1px solid var(--color-border);
  border-radius: 9px;
  background: var(--color-surface-raised);
  font-size: 12px;
}
.graph-legend span { display: flex; align-items: center; gap: 5px; }
.graph-legend i { width: 9px; height: 9px; border-radius: 50%; background: var(--color-text-muted); }
.graph-legend .progress { background: var(--color-primary); }
.graph-legend .blocked { background: var(--color-warning); }
.graph-legend .done { background: var(--color-success); }
.dependency-graph {
  display: block;
  background-color: var(--color-surface);
  border: 1px solid var(--color-border);
  border-radius: 12px;
}
.edge-hit {
  cursor: pointer;
}
.edge-line {
  pointer-events: none;
  transition: stroke 0.15s, stroke-width 0.15s, opacity 0.15s;
}
.clickable-node {
  cursor: pointer;
}
.clickable-node:focus-visible rect {
  stroke: var(--color-focus);
  stroke-width: 2.5px;
}
.clickable-node:hover rect {
  opacity: 1;
  stroke: var(--color-primary);
  stroke-width: 2px;
}
.embedded-view {
  width: 100%;
  max-width: none;
  margin: 0;
  padding: 0;
}
.embedded-view .graph-container {
  padding: 0;
}
</style>
