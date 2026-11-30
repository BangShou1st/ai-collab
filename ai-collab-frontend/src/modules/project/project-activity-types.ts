export type ProjectEventType =
  | 'TASK_CREATED'
  | 'TASK_UPDATED'
  | 'TASK_DELETED'
  | 'MILESTONE_CREATED'
  | 'MILESTONE_UPDATED'
  | 'MILESTONE_DELETED'
  | 'MEMBER_JOINED'

export interface ProjectFeedItem {
  eventId: string
  projectId: string
  actorId: string | null
  actorName: string | null
  eventType: ProjectEventType
  entityType: string | null
  entityId: string | null
  title: string
  occurredAtMillis: number
}

export interface ProjectFeedPage {
  items: ProjectFeedItem[]
  nextCursor: string | null
  hasMore: boolean
}

export interface ProjectPresence {
  onlineMembers: string[]
  onlineCount: number
  dailyActive: number
  dailyActiveApproximate: boolean
}