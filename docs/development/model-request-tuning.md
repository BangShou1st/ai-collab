# 模型请求参数调优指南

本文档记录面向特定上游模型的可选请求参数覆盖配置。下列选项均默认关闭，启用后仅影响上游模型的扩展请求参数，不改变页面选模、人工审批或凭据租借边界。

---

## 1. OpenAI 兼容模型扩展参数（如关闭 thinking）

默认关闭（`enabled=false`）；未配置或未命中模型时，请求体保持默认不变。

```yaml
ai:
  provider-extension-params:
    enabled: true
    models:
      # 列表形式：providerType 大小写不敏感，modelName 去首尾空白后按小写匹配
      - providerType: OPENAI_COMPATIBLE
        modelName: "deepseek-ai/DeepSeek-V4.1-Flash-1017"
        enableThinking: false
        # reasoningEffort: none   # 可选：none / low / medium / high
```

说明：

- 仅对 `OPENAI_COMPATIBLE` 协议生效，Gemini 与 Anthropic 适配器行为不受影响。
- 白名单仅允许 `enableThinking`（映射为 `enable_thinking`）与 `reasoningEffort`（映射为 `reasoning_effort`，取值 `none` / `low` / `medium` / `high`）；其他字段与非法取值均会被忽略，不会进入请求体。
- `models` 采用列表结构而非 map，避免 `modelName` 中的 `/`、`.`、`|` 在 Spring 属性名绑定中产生解析歧义。
- 该配置只影响厂商扩展参数，不改变 `messages` / `response_format` / `tools` 语义。

---

## 2. Gemini Thinking 覆盖

部分 Gemini 模型在声明 `THINKING` 能力且不传 `thinkingConfig` 时会触发默认思考耗时，而直接传 `thinkingBudget=0` 可能返回 `400`。如需显式压低思考预算，可通过环境变量开启（默认关闭）：

```ini
AI_GEMINI_THINKING_ENABLED=true
AI_GEMINI_THINKING_BUDGET=1
# 或按等级控制：
# AI_GEMINI_THINKING_LEVEL=minimal
```

也可在 `application.yml` 中按单个模型覆盖全局值：

```yaml
ai:
  gemini-thinking:
    enabled: true
    budget: 1
    models:
      # key 为 modelName（去首尾空白后小写）
      "gemini-3.5-flash-lite":
        level: minimal
```

优先级与校验规则：

- 单模型覆盖优先于全局配置；同一层内同时配置 `budget` 与 `level` 时，`budget` 优先并打印告警。
- 非法 `budget`（超出 `0–32768`）或非法 `level`（不在 `minimal` / `low` / `medium` / `high`）将被忽略并告警。
- 未配置或未启用时保持默认语义（声明 `THINKING` 时不发送 `thinkingConfig`，未声明时使用 `thinkingBudget=0`）；命中覆盖时单次发送生效，不触发 `400` 回退重试。
