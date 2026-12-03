<script setup lang="ts">
defineProps<{
  title: string
  description?: string
  context?: string
}>()
</script>

<template>
  <header class="page-header">
    <div class="page-heading">
      <h1>{{ title }}</h1>
      <p v-if="description" class="subtitle">{{ description }}</p>
      <p v-if="context" class="page-context">{{ context }}</p>
    </div>
    <div v-if="$slots.actions" class="page-actions">
      <slot name="actions" />
    </div>
  </header>
</template>
