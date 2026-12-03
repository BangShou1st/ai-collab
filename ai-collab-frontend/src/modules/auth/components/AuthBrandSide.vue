<script setup lang="ts">
import { computed } from 'vue'
import AuthIllustration from './AuthIllustration.vue'

const props = withDefaults(
  defineProps<{
    title?: string
    subtitle?: string
    showIllustration?: boolean
  }>(),
  {
    title: '人与 AI 协同，让项目从想法走向成果',
    subtitle: 'AI 驱动的项目协作与知识管理平台',
    showIllustration: true,
  },
)

const titleLines = computed(() =>
  props.title.split('，').map(line => line.trim()).filter(Boolean),
)
</script>

<template>
  <aside class="auth-brand-side">
    <!-- 顶部品牌标识区 -->
    <div class="brand-header">
      <div class="brand-logo-badge">
        <svg class="brand-logo-icon" viewBox="0 0 32 32" fill="none" xmlns="http://www.w3.org/2000/svg">
          <rect width="32" height="32" rx="8" fill="var(--color-primary)" />
          <path d="M9 11h14M9 16h9M9 21h11" stroke="var(--color-surface-raised)" stroke-width="1.8" stroke-linecap="round" />
          <circle cx="23" cy="21" r="2.5" fill="var(--color-warning)" />
        </svg>
      </div>
      <div class="brand-titles">
        <div class="brand-name-row">
          <span class="brand-name">AI Collab</span>
        </div>
        <p class="brand-eyebrow">项目、文档与 AI 协作空间</p>
      </div>
    </div>

    <!-- 品牌主张大标题与说明 -->
    <div class="brand-statement">
      <h1 class="statement-title">
        <span v-for="(line, index) in titleLines" :key="line" class="statement-line">
          {{ line }}{{ index < titleLines.length - 1 ? '，' : '' }}
        </span>
      </h1>
      <p class="statement-subtitle">{{ subtitle }}</p>
    </div>

    <div v-if="showIllustration" class="illustration-container">
      <AuthIllustration />
    </div>

    <div class="brand-features-row">
      <span class="feature-item">多人看板与甘特推进</span>
      <span class="feature-item">知识库问答与引用溯源</span>
      <span class="feature-item">AI 规划与写操作审批</span>
    </div>
  </aside>
</template>

<style scoped>
.auth-brand-side {
  display: flex;
  flex-direction: column;
  justify-content: center;
  max-width: 560px;
  min-width: 0;
  width: 100%;
}

/* 顶部 Logo 栏 */
.brand-header {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 20px;
}

.brand-logo-badge {
  width: 42px;
  height: 42px;
  border-radius: 10px;
  background: transparent;
  display: grid;
  place-items: center;
  flex-shrink: 0;
}

.brand-logo-icon {
  width: 40px;
  height: 40px;
  display: block;
}

.brand-titles {
  display: flex;
  flex-direction: column;
}

.brand-name-row {
  display: flex;
  align-items: center;
  gap: 8px;
}

.brand-name {
  font-size: 20px;
  font-weight: 700;
  letter-spacing: -0.025em;
  color: var(--color-text);
}

.brand-eyebrow {
  margin: 2px 0 0;
  font-size: 12px;
  color: var(--color-text-secondary);
  letter-spacing: 0.02em;
}

/* 品牌文案区 */
.brand-statement {
  margin: 12px 0 8px;
}

.statement-title {
  margin: 0 0 10px;
  max-width: 15ch;
  font-size: 34px;
  font-weight: 700;
  line-height: 1.22;
  letter-spacing: -0.03em;
  color: var(--color-text);
  text-wrap: balance;
}

.statement-line {
  display: block;
}

.statement-subtitle {
  margin: 0;
  max-width: 40ch;
  font-size: 15px;
  line-height: 1.6;
  color: var(--color-text-secondary);
}

/* 插画容器 */
.illustration-container {
  margin: 12px 0 20px;
  width: 100%;
}

.brand-features-row {
  display: flex;
  flex-wrap: wrap;
  gap: 8px 20px;
  margin-top: 10px;
  padding-top: 14px;
  border-top: 1px solid var(--color-border);
}

.feature-item {
  position: relative;
  display: inline-flex;
  align-items: center;
  padding-left: 12px;
  font-size: 12px;
  color: var(--color-text-secondary);
}

.feature-item::before {
  content: "";
  position: absolute;
  left: 0;
  top: 50%;
  width: 4px;
  height: 4px;
  border-radius: 1px;
  background: var(--color-primary);
  transform: translateY(-50%);
}

@media (max-width: 1024px) {
  .statement-title {
    font-size: 29px;
  }
  .statement-subtitle {
    font-size: 14px;
  }
}

@media (max-width: 760px) {
  .brand-header {
    margin-bottom: 14px;
  }
  .brand-statement {
    margin: 8px 0 10px;
  }
  .statement-title {
    max-width: 22ch;
    font-size: 26px;
  }
  .brand-features-row {
    gap: 6px 16px;
  }
}

@media (max-width: 480px) {
  .brand-header {
    margin-bottom: 8px;
    gap: 10px;
  }
  .brand-logo-badge {
    width: 36px;
    height: 36px;
  }
  .brand-logo-icon {
    width: 34px;
    height: 34px;
  }
  .brand-name {
    font-size: 17px;
  }
  .brand-eyebrow {
    font-size: 11px;
  }
  .brand-statement {
    margin-bottom: 8px;
  }
  .statement-title {
    font-size: 23px;
    margin-bottom: 6px;
    line-height: 1.28;
  }
  .statement-subtitle {
    font-size: 12.5px;
    line-height: 1.5;
  }
}
</style>
