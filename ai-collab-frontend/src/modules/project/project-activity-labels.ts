export const projectEventLabels: Record<string, string> = {
  TASK_CREATED: '新建任务',
  TASK_UPDATED: '任务变更',
  TASK_DELETED: '删除任务',
  MILESTONE_CREATED: '新建里程碑',
  MILESTONE_UPDATED: '里程碑变更',
  MILESTONE_DELETED: '删除里程碑',
  MEMBER_JOINED: '成员加入',
}

export function projectEventLabel(value: string | null | undefined): string {
  return value ? projectEventLabels[value] ?? '项目动态' : '项目动态'
}