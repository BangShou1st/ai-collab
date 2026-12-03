const CAPABILITY_LABELS: Record<string, string> = {
  CHAT: '对话',
  STREAMING: '流式输出',
  STRUCTURED_OUTPUT: '结构化输出',
  NATIVE_TOOLS: 'Agent 工具调用',
  EMBEDDING: '向量化',
  RERANK: '结果重排',
  VISION: '图像理解',
  REASONING: '深度推理',
  USAGE: '用量统计',
  THINKING: '思维链',
}

export function capabilityLabel(capability: string): string {
  return CAPABILITY_LABELS[capability] ?? '未分类能力'
}

const PROVIDER_TYPE_LABELS: Record<string, string> = {
  OPENAI_COMPATIBLE: 'OpenAI 兼容',
  ANTHROPIC: 'Anthropic 协议',
  GEMINI: 'Gemini 协议',
  LOCAL_CUSTOM: '本地模型',
}

export function providerTypeLabel(providerType: string): string {
  return PROVIDER_TYPE_LABELS[providerType] ?? '其他协议'
}
