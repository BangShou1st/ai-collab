<script setup lang="ts">
defineProps<{
  title: string
  subtitle: string
}>()
</script>

<template>
  <header class="tool-workspace-header">
    <div class="tool-workspace-copy">
      <strong>{{ title }}</strong>
      <small>{{ subtitle }}</small>
    </div>
    <div v-if="$slots.actions" class="tool-workspace-actions">
      <slot name="actions" />
    </div>
  </header>
</template>

<style scoped>
.tool-workspace-header {
  display: flex;
  min-height: 58px;
  flex: none;
  align-items: center;
  justify-content: space-between;
  gap: 20px;
  padding: 12px 18px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-card);
  background: var(--color-surface);
  color: var(--color-text);
}

.tool-workspace-copy {
  display: grid;
  min-width: 0;
  gap: 2px;
}

.tool-workspace-copy strong {
  font-size: 18px;
  font-weight: 700;
  line-height: 1.3;
}

.tool-workspace-copy small {
  overflow: hidden;
  color: var(--color-text-secondary);
  font-size: 13.5px;
  line-height: 1.4;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.tool-workspace-actions {
  display: flex;
  min-width: 0;
  align-items: center;
  justify-content: flex-end;
  gap: 8px;
}

@media (max-width: 760px) {
  .tool-workspace-header {
    gap: 12px;
    padding: 12px 16px;
  }

  .tool-workspace-copy small {
    white-space: normal;
  }

  .tool-workspace-actions {
    flex: none;
  }
}
</style>
