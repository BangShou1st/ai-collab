<script setup lang="ts">
withDefaults(defineProps<{
  title: string
  description?: string
  actionLabel?: string
  actionTo?: string
  compact?: boolean
}>(), {
  description: '',
  actionLabel: '',
  actionTo: '',
  compact: false,
})
</script>

<template>
  <div class="empty-state" :class="{ compact }">
    <span class="empty-figure" aria-hidden="true">
      <svg viewBox="0 0 48 48" fill="none" stroke="currentColor" stroke-width="1.25">
        <rect x="7.5" y="9.5" width="33" height="29" rx="3" />
        <path d="M7.5 18.5h33M17 9.5v29" />
        <path d="M23.5 25.5h10M23.5 30.5h6.5" stroke-linecap="round" />
      </svg>
    </span>
    <p class="empty-title">{{ title }}</p>
    <p v-if="description" class="empty-desc">{{ description }}</p>
    <router-link v-if="actionLabel && actionTo" class="empty-action" :to="actionTo">
      <el-button type="primary" :size="compact ? 'small' : 'default'">{{ actionLabel }}</el-button>
    </router-link>
    <slot />
  </div>
</template>
