<script setup lang="ts">
import { reactive, ref } from 'vue'
import { authApi } from '../../api/auth-api'
import { showApiError } from '../../api/api-result'
import AuthLayout from './components/AuthLayout.vue'
import AuthNotice from './components/AuthNotice.vue'
import './auth-card.css'

const form = reactive({ email: '' })
const submitting = ref(false)
const submitted = ref(false)

async function submit(): Promise<void> {
  if (submitting.value || !form.email.trim()) return
  submitting.value = true
  try {
    await authApi.forgotPassword(form.email.trim())
    submitted.value = true
  } catch (error) {
    showApiError(error, '密码重置申请')
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <AuthLayout
    brand-title="找回你的工作台，快速重返团队协作"
    brand-subtitle="安全验证机制将保护你的项目与知识库资产"
    :show-illustration="true"
  >
    <el-card class="auth-card auth-form-card" shadow="always">
      <template #header>
        <div class="card-header-block">
          <h1 class="card-title">找回密码</h1>
          <p class="subtitle card-subtitle">输入账号绑定的邮箱，获取一次性安全重置链接</p>
        </div>
      </template>

      <!-- 发送成功状态 -->
      <div v-if="submitted" class="success-state-container">
        <AuthNotice
          tone="success"
          title="申请已受理"
          description="如果该邮箱已绑定账号，重置邮件将在几分钟内送达，链接 30 分钟内有效。"
        />
        <div class="auth-actions-group">
          <router-link to="/login">
            <el-button class="auth-submit-btn" type="primary">返回登录页</el-button>
          </router-link>
        </div>
      </div>

      <!-- 待输入状态 -->
      <el-form v-else label-position="top" @submit.prevent="submit">
        <AuthNotice
          tone="info"
          title="重置后所有设备需重新登录"
          description="重置密码后，所有已登录设备的会话将自动失效以保障安全。"
        />

        <el-form-item label="账号绑定邮箱">
          <el-input
            v-model="form.email"
            type="email"
            placeholder="请输入注册时绑定的邮箱"
            :maxlength="120"
            autocomplete="email"
            clearable
          />
        </el-form-item>

        <el-button
          class="submit-button auth-submit-btn"
          type="primary"
          native-type="submit"
          :loading="submitting"
          :disabled="!form.email.trim() || submitting"
        >
          {{ submitting ? '正在发送……' : '发送重置邮件' }}
        </el-button>

        <p class="auth-footer auth-footer-links">
          记起密码了？<router-link to="/login" class="auth-link">返回登录</router-link>
        </p>
      </el-form>
    </el-card>
  </AuthLayout>
</template>

<style scoped>
.success-state-container {
  padding: 4px 0 12px;
}
</style>
