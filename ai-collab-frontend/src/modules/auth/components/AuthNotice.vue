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
  <div class="auth-notice" :class="`is-${tone}`" :role="role">
    <span class="auth-notice__mark" aria-hidden="true"></span>
    <div class="auth-notice__copy">
      <p class="auth-notice__title">{{ title }}</p>
      <p v-if="description" class="auth-notice__description">{{ description }}</p>
    </div>
  </div>
</template>

<style scoped>
.auth-notice {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  margin-bottom: 16px;
  padding: 11px 13px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-surface);
  background: var(--color-surface-raised);
}

.auth-notice__mark {
  width: 7px;
  height: 7px;
  flex: none;
  margin-top: 6px;
  border-radius: 2px;
  background: var(--color-border-strong);
}

.auth-notice__copy {
  display: grid;
  gap: 3px;
  min-width: 0;
}

.auth-notice__title,
.auth-notice__description {
  margin: 0;
  overflow-wrap: anywhere;
}

.auth-notice__title {
  font-size: 13px;
  font-weight: 600;
  line-height: 1.45;
  color: var(--color-text);
}

.auth-notice__description {
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--color-text-secondary);
}

.auth-notice.is-success {
  border-color: color-mix(in srgb, var(--color-success) 34%, var(--color-border));
  background: var(--color-success-soft);
}

.auth-notice.is-success .auth-notice__mark {
  background: var(--color-success);
}

.auth-notice.is-warning {
  border-color: color-mix(in srgb, var(--color-warning) 36%, var(--color-border));
  background: var(--color-warning-soft);
}

.auth-notice.is-warning .auth-notice__mark {
  background: var(--color-warning);
}

.auth-notice.is-danger {
  border-color: var(--color-danger-border);
  background: var(--color-danger-soft);
}

.auth-notice.is-danger .auth-notice__mark {
  background: var(--color-danger);
}
</style>
