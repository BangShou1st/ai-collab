import { createRouter, createWebHistory } from 'vue-router'
import { useAuthStore } from './stores/auth-store'
import { useSafeSystemStatusStore } from './stores/system-status-store'
import LoginView from './modules/auth/LoginView.vue'
import RegisterView from './modules/auth/RegisterView.vue'
import ForgotPasswordView from './modules/auth/ForgotPasswordView.vue'
import ResetPasswordView from './modules/auth/ResetPasswordView.vue'
import VerifyEmailView from './modules/auth/VerifyEmailView.vue'
import AccountView from './modules/account/AccountView.vue'
import HomeView from './modules/home/HomeView.vue'
import UserAiSettingsView from './modules/ai/UserAiSettingsView.vue'
import ProjectListView from './modules/project/ProjectListView.vue'
import ProjectIntegrationsView from './modules/project/ProjectIntegrationsView.vue'
import DashboardView from './modules/dashboard/DashboardView.vue'
import TaskCenterView from './modules/work/TaskCenterView.vue'
import ProjectMembersView from './modules/project/ProjectMembersView.vue'
import InvitationAcceptView from './modules/project/InvitationAcceptView.vue'
import DocumentView from './modules/document/DocumentView.vue'
import KnowledgeView from './modules/knowledge/KnowledgeView.vue'
import KnowledgeSourceView from './modules/knowledge-source/KnowledgeSourceView.vue'
import PlanningView from './modules/planning/PlanningView.vue'
import AuditLogView from './modules/audit/AuditLogView.vue'
import ProjectActivityView from './modules/project/ProjectActivityView.vue'
import NotificationView from './modules/notification/NotificationView.vue'
import MemberLoadView from './modules/work/MemberLoadView.vue'
import WeeklyReportView from './modules/work/WeeklyReportView.vue'
import RiskAnalysisView from './modules/work/RiskAnalysisView.vue'
import PlanComparisonView from './modules/work/PlanComparisonView.vue'
import AgentView from './modules/agent/AgentView.vue'
import AdminOverviewView from './modules/admin/AdminOverviewView.vue'
import AdminUsersView from './modules/admin/AdminUsersView.vue'
import AdminAiProvidersView from './modules/admin/AdminAiProvidersView.vue'
import AdminNotificationsView from './modules/admin/AdminNotificationsView.vue'
import AdminSettingsView from './modules/admin/AdminSettingsView.vue'

export const router = createRouter({
  history: createWebHistory(),
  routes: [
    {
      path: '/',
      redirect: () => {
        const auth = useAuthStore()
        return auth.currentUser?.systemAdmin ? '/admin' : '/home'
      },
    },
    { path: '/login', component: LoginView, meta: { public: true, title: '登录' } },
    { path: '/register', component: RegisterView, meta: { public: true, title: '注册账号' } },
    { path: '/forgot-password', component: ForgotPasswordView, meta: { public: true, title: '忘记密码' } },
    { path: '/reset-password', component: ResetPasswordView, meta: { public: true, title: '重置密码' } },
    { path: '/verify-email', component: VerifyEmailView, meta: { public: true, title: '邮箱验证' } },
    { path: '/invite/:code', component: InvitationAcceptView, meta: { public: true, title: '项目邀请' } },
    { path: '/home', component: HomeView, meta: { title: '工作台' } },
    { path: '/settings/ai', component: UserAiSettingsView, meta: { title: 'AI 设置' } },
    { path: '/account', component: AccountView, meta: { title: '账号设置' } },
    { path: '/projects', component: ProjectListView, meta: { title: '我的项目' } },
    { path: '/projects/:projectId', redirect: (to) => `/projects/${to.params.projectId}/dashboard` },
    { path: '/projects/:projectId/dashboard', component: DashboardView, meta: { title: '项目概览' } },
    { path: '/projects/:projectId/tasks', component: TaskCenterView, meta: { title: '任务中心' } },
    { path: '/projects/:projectId/board', component: TaskCenterView, meta: { title: '任务看板', initialView: 'board' } },
    { path: '/projects/:projectId/gantt', component: TaskCenterView, meta: { title: '甘特图', initialView: 'gantt' } },
    { path: '/projects/:projectId/dependency-graph', component: TaskCenterView, meta: { title: '依赖图', initialView: 'dependency-graph' } },
    { path: '/projects/:projectId/calendar', component: TaskCenterView, meta: { title: '日历视图', initialView: 'calendar' } },
    { path: '/projects/:projectId/member-load', component: MemberLoadView, meta: { title: '成员负载' } },
    { path: '/projects/:projectId/weekly-report', component: WeeklyReportView, meta: { title: 'AI 周报' } },
    { path: '/projects/:projectId/risk-analysis', component: RiskAnalysisView, meta: { title: '延期风险分析' } },
    { path: '/projects/:projectId/plan-comparison', component: PlanComparisonView, meta: { title: '规划对比' } },
    {
      path: '/projects/:projectId/milestones',
      redirect: (to) => ({
        path: `/projects/${to.params.projectId}/tasks`,
        query: { view: 'milestones' },
      }),
    },
    { path: '/projects/:projectId/members', component: ProjectMembersView, meta: { title: '成员管理' } },
    { path: '/projects/:projectId/documents', component: DocumentView, meta: { title: '项目文档' } },
    { path: '/projects/:projectId/knowledge', component: KnowledgeView, meta: { title: '知识问答' } },
    { path: '/projects/:projectId/knowledge-source', component: KnowledgeSourceView, meta: { title: '飞书知识源' } },
    { path: '/projects/:projectId/ai-planning', component: PlanningView, meta: { title: 'AI 任务规划' } },
    { path: '/projects/:projectId/agent', component: AgentView, meta: { title: '项目协作 Agent' } },
    { path: '/projects/:projectId/integrations', component: ProjectIntegrationsView, meta: { title: '集成与 MCP' } },
    { path: '/projects/:projectId/audit-logs', component: AuditLogView, meta: { title: '操作日志' } },
    { path: '/projects/:projectId/activity', component: ProjectActivityView, meta: { title: '项目动态' } },
    { path: '/notifications', component: NotificationView, meta: { title: '通知中心' } },
    { path: '/admin', component: AdminOverviewView, meta: { title: '平台概览', systemAdmin: true } },
    { path: '/admin/overview', redirect: '/admin' },
    { path: '/admin/users', component: AdminUsersView, meta: { title: '账号管理', systemAdmin: true } },
    { path: '/admin/ai-providers', component: AdminAiProvidersView, meta: { title: 'AI 供应商', systemAdmin: true } },
    { path: '/admin/notifications', component: AdminNotificationsView, meta: { title: '通知中心', systemAdmin: true } },
    { path: '/admin/settings', component: AdminSettingsView, meta: { title: '系统设置', systemAdmin: true } },
    { path: '/admin/config', redirect: '/admin/settings' },
    { path: '/admin/embedding', redirect: () => ({ path: '/admin/ai-providers', query: { tab: 'embedding' } }) },
  ],
})

router.afterEach((to) => {
  const title = typeof to.meta.title === 'string' ? to.meta.title : 'AI Collab'
  document.title = `${title}｜AI 驱动的项目协作与知识管理平台`
})

router.beforeEach(async (to) => {
  const auth = useAuthStore()
  const systemStatus = useSafeSystemStatusStore()
  if (!systemStatus.loaded) {
    void systemStatus.fetchStatus()
  }
  const isInvitationRoute = to.path.startsWith('/invite/')
  if (!auth.initialized && !isInvitationRoute) {
    await auth.initialize()
  }
  if (isInvitationRoute) return true
  if (!to.meta.public && !auth.isAuthenticated) {
    return { path: '/login', query: { redirect: to.fullPath } }
  }
  if ((to.path === '/login' || to.path === '/register')
    && auth.isAuthenticated
    && !(systemStatus.maintenanceMode && !auth.currentUser?.systemAdmin)) {
    return auth.currentUser?.systemAdmin ? '/admin' : '/home'
  }
  if (to.meta.systemAdmin && !auth.currentUser?.systemAdmin) {
    return '/home'
  }
  return true
})
