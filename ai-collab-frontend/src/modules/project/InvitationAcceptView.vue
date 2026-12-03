<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { normalizeApiError, showApiError } from '../../api/api-result'
import { formatDateTime, roleLabel } from '../../shared/display-labels'
import { resolveSafeRedirect } from '../../shared/safe-redirect'
import { useAuthStore } from '../../stores/auth-store'
import AuthLayout from '../auth/components/AuthLayout.vue'
import AuthNotice from '../auth/components/AuthNotice.vue'
import PageHeader from '../../shared/PageHeader.vue'
import '../auth/auth-card.css'
import { projectApi } from './project-api'
import type { InvitationPreview, Project } from './types'

type InvitationPageState =
  | 'authInitializing'
  | 'previewLoading'
  | 'previewFailed'
  | 'unauthenticated'
  | 'authenticatedLoadingMembership'
  | 'authenticatedAlreadyMember'
  | 'authenticatedCanAccept'
  | 'authenticatedEmailMismatch'
  | 'acceptingCurrentUser'
  | 'registeringNewUser'
  | 'accepted'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const code = typeof route.params.code === 'string' ? route.params.code : ''
const preview = ref<InvitationPreview | null>(null)
const projects = ref<Project[]>([])
const previewLoading = ref(true)
const membershipLoading = ref(false)
const acceptingCurrentUser = ref(false)
const registeringNewUser = ref(false)
const switchingAccount = ref(false)
const navigatingToLogin = ref(false)
const enteringProject = ref(false)
const accepted = ref(false)
const registrationMode = ref(false)
const previewErrorCode = ref('')
const form = reactive({
  username: '',
  displayName: '',
  email: '',
  password: '',
  confirmPassword: '',
})

const existingProject = computed(() =>
  preview.value
    ? projects.value.find(project => project.id === preview.value?.projectId) ?? null
    : null,
)
const emailMismatch = computed(() => {
  const invitedEmail = preview.value?.invitedEmail?.trim().toLocaleLowerCase()
  if (!invitedEmail) return false
  const currentEmail = auth.currentUser?.email?.trim().toLocaleLowerCase()
  return !currentEmail || currentEmail !== invitedEmail
})
const validationMessage = computed(() => {
  if (!form.username && !form.displayName && !form.password && !form.confirmPassword) return ''
  if (!/^[A-Za-z0-9_]{3,40}$/.test(form.username)) return '用户名需为 3 至 40 位字母、数字或下划线'
  if (!form.displayName.trim()) return '显示名称不能为空'
  if (form.displayName.length > 60) return '显示名称不能超过 60 个字符'
  if (form.email.length > 120) return '邮箱不能超过 120 个字符'
  if (form.password.length < 8) return '密码至少需要 8 个字符'
  if (form.password.length > 72) return '密码不能超过 72 个字符'
  if (form.password !== form.confirmPassword) return '两次输入的密码不一致'
  return ''
})
const canRegister = computed(() =>
  Boolean(
    preview.value
    && form.username
    && form.displayName
    && form.password
    && form.confirmPassword
    && !validationMessage.value,
  ),
)
const pageState = computed<InvitationPageState>(() => {
  if (!auth.initialized) return 'authInitializing'
  if (previewLoading.value) return 'previewLoading'
  if (!preview.value) return 'previewFailed'
  if (!auth.isAuthenticated) {
    return registeringNewUser.value ? 'registeringNewUser' : 'unauthenticated'
  }
  if (membershipLoading.value) return 'authenticatedLoadingMembership'
  if (existingProject.value) return 'authenticatedAlreadyMember'
  if (emailMismatch.value) return 'authenticatedEmailMismatch'
  if (acceptingCurrentUser.value) return 'acceptingCurrentUser'
  if (accepted.value) return 'accepted'
  return 'authenticatedCanAccept'
})
const failureTitle = computed(() => {
  if (previewErrorCode.value === 'INVITATION_EXPIRED') return '邀请已过期'
  if (previewErrorCode.value === 'INVITATION_ALREADY_USED') return '邀请已被使用'
  if (previewErrorCode.value === 'INVITATION_INVALID') return '邀请无效'
  return '暂时无法读取邀请'
})

function clearPasswordFields(): void {
  form.password = ''
  form.confirmPassword = ''
}

async function loadPreview(): Promise<void> {
  previewLoading.value = true
  previewErrorCode.value = ''
  try {
    preview.value = (await projectApi.previewInvitation(code)).data
    form.email = preview.value.invitedEmail ?? ''
  } catch (error) {
    const safeError = normalizeApiError(error)
    preview.value = null
    previewErrorCode.value = safeError.code
    showApiError(error, '邀请信息加载')
  } finally {
    previewLoading.value = false
  }
}

async function loadMembership(): Promise<void> {
  if (!auth.isAuthenticated || !preview.value) return
  membershipLoading.value = true
  try {
    projects.value = (await projectApi.list()).data
  } catch (error) {
    showApiError(error, '项目成员状态加载')
  } finally {
    membershipLoading.value = false
  }
}

onMounted(async () => {
  const previewPromise = loadPreview()
  if (!auth.initialized) {
    await auth.initialize()
  }
  await previewPromise
  if (auth.isAuthenticated && preview.value) {
    await loadMembership()
  }
})

onBeforeUnmount(clearPasswordFields)

async function openLogin(): Promise<void> {
  if (navigatingToLogin.value) return
  navigatingToLogin.value = true
  const redirect = resolveSafeRedirect(router, route.fullPath)
  try {
    await router.push({ path: '/login', query: { redirect } })
  } finally {
    navigatingToLogin.value = false
  }
}

async function switchAccount(): Promise<void> {
  if (switchingAccount.value) return
  switchingAccount.value = true
  const redirect = resolveSafeRedirect(router, route.fullPath)
  try {
    await auth.logout()
  } catch (error) {
    showApiError(error, '账号切换')
    auth.clearAuth()
    auth.initialized = true
  } finally {
    auth.clearAuth()
    auth.initialized = true
    switchingAccount.value = false
    await router.replace({ path: '/login', query: { redirect } })
  }
}

async function enterProject(projectId: string): Promise<void> {
  if (enteringProject.value) return
  enteringProject.value = true
  try {
    await router.push(`/projects/${projectId}/board`)
  } finally {
    enteringProject.value = false
  }
}

async function acceptAsCurrentUser(): Promise<void> {
  if (!preview.value || acceptingCurrentUser.value || emailMismatch.value) return
  acceptingCurrentUser.value = true
  try {
    const result = (await projectApi.acceptInvitationAsCurrentUser(code)).data
    projects.value = (await projectApi.list()).data
    if (!projects.value.some(project => project.id === result.projectId)) {
      throw new Error('accepted project is missing from refreshed project list')
    }
    accepted.value = true
    ElMessage.success(result.alreadyMember ? '你已经是该项目成员' : '已加入项目')
    await router.replace(`/projects/${result.projectId}/board`)
  } catch (error) {
    const safeError = normalizeApiError(error)
    if (safeError.httpStatus === 401) {
      showApiError(error, '邀请接受')
      auth.clearAuth()
      await router.replace({
        path: '/login',
        query: { redirect: resolveSafeRedirect(router, route.fullPath) },
      })
      return
    }
    if (safeError.code === 'INVITATION_EMAIL_MISMATCH') {
      showApiError(error, '邀请接受')
      return
    }
    if (
      safeError.code === 'INVITATION_INVALID'
      || safeError.code === 'INVITATION_EXPIRED'
      || safeError.code === 'INVITATION_ALREADY_USED'
    ) {
      previewErrorCode.value = safeError.code
      preview.value = null
    }
    showApiError(error, '邀请接受', '加入项目后未能刷新项目列表')
  } finally {
    acceptingCurrentUser.value = false
  }
}

async function acceptInvitationAndRegister(): Promise<void> {
  if (!preview.value || !canRegister.value || registeringNewUser.value) return
  registeringNewUser.value = true
  try {
    const result = await projectApi.acceptInvitationAndRegister(code, {
      username: form.username,
      displayName: form.displayName.trim(),
      email: form.email.trim() || null,
      password: form.password,
    })
    auth.establishSession(result.data)
    clearPasswordFields()
    projects.value = (await projectApi.list()).data
    if (!projects.value.some(project => project.id === preview.value?.projectId)) {
      throw new Error('registered project is missing from refreshed project list')
    }
    accepted.value = true
    ElMessage.success('账号已创建并加入项目')
    await router.replace(`/projects/${preview.value.projectId}/board`)
  } catch (error) {
    showApiError(error, '邀请注册与加入')
    clearPasswordFields()
  } finally {
    registeringNewUser.value = false
  }
}
</script>

<template>
  <AuthLayout
    brand-title="加入团队项目，从邀请开始协作"
    brand-subtitle="确认项目与角色后加入，任务、文档与 AI 协作空间会同步开放"
    :show-illustration="false"
    wide
  >
    <div class="invitation-flow">
      <PageHeader
        title="加入项目协作"
        description="确认项目信息后，选择登录或注册继续加入。"
      />
      <el-card class="invitation-card auth-form-card">

      <div v-if="pageState === 'authInitializing'" class="invitation-state" role="status">
        <el-skeleton :rows="2" animated />
        <p>正在检查登录状态……</p>
      </div>
      <div v-else-if="pageState === 'previewLoading'" class="invitation-state" role="status">
        <el-skeleton :rows="4" animated />
        <p>正在读取邀请信息……</p>
      </div>
      <div v-else-if="pageState === 'previewFailed'" class="invitation-state">
        <AuthNotice
          tone="danger"
          :title="failureTitle"
          description="请联系项目管理员重新确认邀请链接。"
        />
      </div>

      <template v-else-if="preview">
        <el-descriptions :column="1" border class="invitation-summary">
          <el-descriptions-item label="项目名称">{{ preview.projectName }}</el-descriptions-item>
          <el-descriptions-item label="邀请角色">{{ roleLabel(preview.role) }}</el-descriptions-item>
          <el-descriptions-item label="邀请邮箱">{{ preview.invitedEmail || '未限定' }}</el-descriptions-item>
          <el-descriptions-item label="有效期至">{{ formatDateTime(preview.expiresAt) }}</el-descriptions-item>
        </el-descriptions>

        <template v-if="pageState === 'unauthenticated' || pageState === 'registeringNewUser'">
          <section class="invitation-choice">
            <h2>选择加入方式</h2>
            <p class="readonly-note">已有账号无需重新注册，登录后返回本页确认加入。</p>
            <div class="invitation-actions">
              <el-button
                type="primary"
                plain
                :loading="navigatingToLogin"
                :disabled="navigatingToLogin || registeringNewUser"
                @click="openLogin"
              >
                已有账号登录
              </el-button>
              <el-button
                type="primary"
                :disabled="registeringNewUser"
                @click="registrationMode = true"
              >
                创建账号并加入
              </el-button>
            </div>
          </section>

          <el-form
            v-if="registrationMode"
            class="invitation-registration"
            label-position="top"
            @submit.prevent="acceptInvitationAndRegister"
          >
            <h2>创建账号并加入</h2>
            <el-form-item label="用户名">
              <el-input v-model="form.username" autocomplete="username" :maxlength="40" />
            </el-form-item>
            <el-form-item label="显示名称">
              <el-input v-model="form.displayName" autocomplete="name" :maxlength="60" />
            </el-form-item>
            <el-form-item label="邮箱">
              <el-input v-model="form.email" type="email" autocomplete="email" :maxlength="120" />
            </el-form-item>
            <el-form-item label="密码">
              <el-input
                v-model="form.password"
                type="password"
                autocomplete="new-password"
                :maxlength="72"
                show-password
              />
            </el-form-item>
            <el-form-item label="确认密码">
              <el-input
                v-model="form.confirmPassword"
                type="password"
                autocomplete="new-password"
                :maxlength="72"
                show-password
              />
            </el-form-item>
            <AuthNotice
              v-if="validationMessage"
              tone="warning"
              :title="validationMessage"
            />
            <el-button
              class="submit-button"
              type="primary"
              native-type="submit"
              :loading="registeringNewUser"
              :disabled="!canRegister || registeringNewUser"
            >
              创建账号并加入
            </el-button>
          </el-form>
        </template>

        <div v-else-if="pageState === 'authenticatedLoadingMembership'" class="invitation-state" role="status">
          <el-skeleton :rows="2" animated />
          <p>正在检查项目成员身份……</p>
        </div>

        <template v-else-if="pageState === 'authenticatedAlreadyMember' && existingProject">
          <section class="account-summary">
            <p class="account-summary-label">当前账号</p>
            <h2>{{ auth.currentUser?.displayName }}</h2>
            <p>{{ auth.currentUser?.username }} · {{ auth.currentUser?.email || '未设置邮箱' }}</p>
          </section>
          <AuthNotice
            tone="success"
            title="你已经是该项目成员"
            :description="`当前角色：${roleLabel(existingProject.role)}。邀请不会改变你的现有角色。`"
          />
          <div class="invitation-actions">
            <el-button
              type="primary"
              :loading="enteringProject"
              :disabled="enteringProject"
              @click="enterProject(preview.projectId)"
            >
              进入项目
            </el-button>
          </div>
        </template>

        <template v-else-if="pageState === 'authenticatedEmailMismatch'">
          <section class="account-summary">
            <p class="account-summary-label">当前账号</p>
            <h2>{{ auth.currentUser?.displayName }}</h2>
            <p>用户名：{{ auth.currentUser?.username }}</p>
            <p>当前邮箱：{{ auth.currentUser?.email || '未设置邮箱' }}</p>
            <p>邀请邮箱：{{ preview.invitedEmail }}</p>
          </section>
          <AuthNotice
            tone="warning"
            title="当前账号与邀请邮箱不匹配"
            description="请切换到邀请邮箱对应的账号后再接受。"
          />
          <div class="invitation-actions">
            <el-button
              type="primary"
              plain
              :loading="switchingAccount"
              :disabled="switchingAccount"
              @click="switchAccount"
            >
              切换账号
            </el-button>
          </div>
        </template>

        <template v-else>
          <section class="account-summary">
            <p class="account-summary-label">当前账号</p>
            <h2>{{ auth.currentUser?.displayName }}</h2>
            <p>用户名：{{ auth.currentUser?.username }}</p>
            <p>邮箱：{{ auth.currentUser?.email || '未设置邮箱' }}</p>
          </section>
          <el-button
            class="submit-button"
            type="primary"
            :loading="acceptingCurrentUser"
            :disabled="acceptingCurrentUser || pageState === 'accepted'"
            @click="acceptAsCurrentUser"
          >
            接受邀请并进入项目
          </el-button>
        </template>
      </template>
      </el-card>
    </div>
  </AuthLayout>
</template>

<style scoped>
.invitation-flow {
  display: grid;
  gap: 12px;
  width: min(100%, 560px);
}

.invitation-card {
  width: 100%;
}

.invitation-card :deep(.el-card__body) {
  padding-top: 8px;
}

.invitation-state {
  display: grid;
  gap: 10px;
  padding: 8px 0 4px;
}

.invitation-state p {
  margin: 0;
  color: var(--color-text-secondary);
  font-size: 13px;
}

.invitation-summary {
  margin-bottom: 18px;
}

.invitation-summary :deep(.el-descriptions__label) {
  background: var(--color-surface);
  color: var(--color-text-secondary);
  font-weight: 550;
}

.invitation-summary :deep(.el-descriptions__content) {
  color: var(--color-text);
}

.invitation-summary :deep(.el-descriptions__cell) {
  border-color: var(--color-border);
}

.account-summary {
  margin-top: 16px;
  padding: 14px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-surface);
  background: var(--color-surface);
}

.account-summary h2 {
  margin: 0 0 6px;
  font-size: 16px;
}

.account-summary-label {
  margin-bottom: 4px;
  font-weight: 600;
}

.account-summary p {
  margin: 0;
  color: var(--color-text-secondary);
  font-size: 13px;
  line-height: 1.6;
  overflow-wrap: anywhere;
}

.invitation-choice {
  display: grid;
  gap: 6px;
  padding: 14px;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-surface);
  background: var(--color-surface);
}

.invitation-choice h2,
.invitation-registration h2 {
  margin: 0;
  font-size: 15px;
  font-weight: 650;
}

.invitation-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 6px;
}

.invitation-registration {
  display: grid;
  gap: 4px;
  margin-top: 18px;
  padding-top: 18px;
  border-top: 1px solid var(--color-border);
}

.invitation-registration h2 {
  margin-bottom: 10px;
}

.account-summary-label {
  margin: 0 0 4px;
  color: var(--color-text-secondary);
  font-size: 12px;
  font-weight: 600;
}

@media (max-width: 760px) {
  .invitation-card {
    width: 100%;
  }
  .invitation-flow {
    width: 100%;
  }
  .invitation-actions {
    flex-direction: column;
  }
  .invitation-actions :deep(.el-button) {
    width: 100%;
  }
}
</style>
