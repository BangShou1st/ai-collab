<script setup lang="ts">
import { computed } from 'vue'

const props = withDefaults(defineProps<{
  tone?: 'info' | 'success' | 'warning' | 'danger'
  title: string
  description?: string
}>(), {
  tone: 'info',
  description: '',
})

const role = computed(() => (props.tone === 'danger' || props.tone === 'warning' ? 'alert' : 'status'))
</script>

<template>
  <div class="semantic-notice" :class="`is-${tone}`" :role="role">
    <span class="semantic-notice__mark" aria-hidden="true"></span>
    <div class="semantic-notice__copy">
      <p class="semantic-notice__title">{{ title }}</p>
      <p v-if="description" class="semantic-notice__description">{{ description }}</p>
      <slot />
    </div>
  </div>
</template>

<style scoped>
.semantic-notice {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 11px 13px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-surface);
  background: var(--color-surface-raised);
}

.semantic-notice__mark {
  width: 7px;
  height: 7px;
  flex: none;
  margin-top: 6px;
  border-radius: 2px;
  background: var(--color-border-strong);
}

.semantic-notice__copy {
  display: grid;
  gap: 3px;
  min-width: 0;
}

.semantic-notice__title,
.semantic-notice__description {
  margin: 0;
  overflow-wrap: anywhere;
}

.semantic-notice__title {
  font-size: 13px;
  font-weight: 600;
  line-height: 1.45;
  color: var(--color-text);
}

.semantic-notice__description {
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--color-text-secondary);
}

.semantic-notice.is-success {
  border-color: color-mix(in srgb, var(--color-success) 34%, var(--color-border));
  background: var(--color-success-soft);
}

.semantic-notice.is-success .semantic-notice__mark {
  background: var(--color-success);
}

.semantic-notice.is-warning {
  border-color: color-mix(in srgb, var(--color-warning) 36%, var(--color-border));
  background: var(--color-warning-soft);
}

.semantic-notice.is-warning .semantic-notice__mark {
  background: var(--color-warning);
}

.semantic-notice.is-danger {
  border-color: var(--color-danger-border);
  background: var(--color-danger-soft);
}

.semantic-notice.is-danger .semantic-notice__mark {
  background: var(--color-danger);
}
</style>
