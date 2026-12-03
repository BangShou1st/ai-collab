<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute } from 'vue-router'
import { authApi } from '../../api/auth-api'
import { normalizeApiError } from '../../api/api-result'
import AuthLayout from './components/AuthLayout.vue'
import AuthNotice from './components/AuthNotice.vue'
import './auth-card.css'

type ViewState = 'verifying' | 'success' | 'invalid'

const route = useRoute()
const token = computed(() => {
  const value = route.query.token
  return typeof value === 'string' ? value : ''
})
const view = ref<ViewState>('verifying')

onMounted(async () => {
  if (!token.value) {
    view.value = 'invalid'
    return
  }
  try {
    await authApi.verifyEmail(token.value)
    view.value = 'success'
  } catch (error) {
    normalizeApiError(error)
    view.value = 'invalid'
  }
})
</script>

<template>
  <AuthLayout
    brand-title="验证邮箱，保持邀请与安全通知畅通"
    brand-subtitle="邮箱验证后可接收项目邀请、密码重置与账号安全提醒"
    :show-illustration="false"
  >
    <el-card class="auth-card auth-form-card">
      <template #header>
        <div class="card-header-block">
          <h1 class="card-title">验证邮箱</h1>
          <p class="subtitle card-subtitle">验证链接一次性有效，请在 24 小时内完成</p>
        </div>
      </template>
      <el-skeleton v-if="view === 'verifying'" :rows="3" animated />
      <AuthNotice
        v-else-if="view === 'success'"
        tone="success"
        title="邮箱验证成功"
        description="你的邮箱已完成验证，现在可以正常接收平台邮件。"
      />
      <template v-else>
        <AuthNotice
          tone="danger"
          title="验证链接无效或已过期"
          description="链接可能已被使用或超过 24 小时有效期。请登录后在账号设置中重新发送验证邮件。"
        />
        <div class="auth-actions-group">
          <router-link to="/login">
            <el-button type="primary" plain>前往登录</el-button>
          </router-link>
        </div>
      </template>
    </el-card>
  </AuthLayout>
</template>
