<script setup lang="ts">
import AuthBrandSide from './AuthBrandSide.vue'

withDefaults(
  defineProps<{
    brandTitle?: string
    brandSubtitle?: string
    showIllustration?: boolean
    wide?: boolean
  }>(),
  {
    brandTitle: '人与 AI 协同，让项目从想法走向成果',
    brandSubtitle: 'AI 驱动的项目协作与知识管理平台',
    showIllustration: true,
    wide: false,
  },
)
</script>

<template>
  <main class="auth-layout-root" :class="{ 'is-wide': wide }">
    <div class="auth-container">
      <div class="auth-split-layout">
        <section class="auth-brand-section">
          <slot name="brand">
            <AuthBrandSide
              :title="brandTitle"
              :subtitle="brandSubtitle"
              :show-illustration="showIllustration"
            />
          </slot>
        </section>
        <section class="auth-form-section">
          <slot />
        </section>
      </div>
    </div>
  </main>
</template>

<style scoped>
.auth-layout-root {
  position: relative;
  min-height: 100vh;
  width: 100%;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 40px 24px;
  background: var(--color-page);
  overflow-x: hidden;
  box-sizing: border-box;
}

.auth-container {
  position: relative;
  width: 100%;
  max-width: 1080px;
  margin: 0 auto;
}

.auth-layout-root.is-wide .auth-split-layout {
  grid-template-columns: minmax(0, 1fr) minmax(0, 560px);
}

.auth-split-layout {
  display: grid;
  grid-template-columns: minmax(0, 1.12fr) minmax(0, 430px);
  gap: 64px;
  align-items: center;
  justify-content: center;
}

.auth-brand-section {
  display: flex;
  justify-content: center;
  min-width: 0;
}

.auth-form-section {
  display: flex;
  justify-content: center;
  width: 100%;
  min-width: 0;
}

@media (max-width: 1024px) {
  .auth-layout-root {
    padding: 32px 20px;
  }
  .auth-split-layout {
    grid-template-columns: minmax(0, 1fr) minmax(0, 410px);
    gap: 40px;
  }
  .auth-layout-root.is-wide .auth-split-layout {
    grid-template-columns: minmax(0, 1fr) minmax(0, 500px);
  }
  :deep(.illustration-container) {
    display: none;
  }
}

@media (max-width: 760px) {
  .auth-layout-root {
    padding: 24px 16px 32px;
    align-items: flex-start;
  }
  .auth-split-layout {
    grid-template-columns: 1fr;
    gap: 24px;
    max-width: 100%;
    margin: 0 auto;
  }
  .auth-brand-section {
    justify-content: flex-start;
  }
  :deep(.brand-statement),
  :deep(.brand-features-row) {
    display: none;
  }
  :deep(.illustration-container) {
    display: none;
  }
  .auth-form-section {
    justify-content: stretch;
  }
}

@media (max-width: 480px) {
  .auth-layout-root {
    padding: 20px 14px 28px;
  }
  .auth-split-layout {
    gap: 18px;
    max-width: 100%;
  }
  :deep(.statement-title) {
    margin-bottom: 8px;
  }
  :deep(.statement-subtitle) {
    font-size: 13px;
  }
}
</style>
