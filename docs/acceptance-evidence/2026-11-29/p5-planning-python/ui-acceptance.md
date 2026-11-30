# P5 页面验收（bsk，2026-11-29）

## 入口与步骤

- 入口：`项目 → P5 UI 验收项目 → AI 任务规划 → 创建规划`
- 页面地址：本地隔离前端 `http://localhost:5173`（代理到 P5 Java `18082`）
- 账号：`p5ui`（隔离栈临时账号；密码不落库/不写入仓库）
- 项目：`P5 UI 验收项目`，`projectId=6a69d37b-e469-4b1a-9b66-c0cf5746caf4`

实际页面操作：

1. 填写标题「P5 页面验收规划」、目标、约束、`2026-11-30` 至 `2026-12-19`、最大任务数 20，
   点击「创建并生成」。
2. 页面由轮询展示 `v2 AI 完整生成`、`规划已就绪`，无需手工刷新。
3. 将规划摘要改为 `P5 发布准备计划（页面编辑）`，保存新版本（修改说明：
   `页面验收：修改规划摘要`），页面显示 `v3 用户修改`。
4. 勾选「我已检查规划」，点击「确认并创建任务」。
5. 页面跳转任务看板，显示「已高亮显示该 AI 规划创建的任务」，待处理 2 个任务。

## 数据库终态（隔离栈 `p5-postgres` @26432）

```text
plan_id=055bfd1e-58f6-4b2e-837c-76874ab9ca86 status=CONFIRMED
latest_version_no=3 generation_seq=1 active_attempt_id=NULL
confirmed_version_id=cc9425c6-22e7-4f11-a227-9a430d3c07bc

version 1 AI_SKELETON  summary=P5 发布准备计划
version 2 AI_COMPLETE  summary=P5 发布准备计划
version 3 MANUAL_EDIT  summary=P5 发布准备计划（页面编辑）

project_task: 任务一 TODO 2026-12-01..2026-12-03
             任务二 TODO 2026-12-04..2026-12-06
```

## 截图（仓库外受控归档）

- 路径：
  `E:\project\_archive\ai-collab-archive\2026-11-29\p5-planning-python\screenshots\p5-ui-confirm-task-board.png`
- 内容：确认后任务看板，顶部绿色提示「已高亮显示该 AI 规划创建的任务」，待处理列 2 个任务。
- 字节数：`116172`
- SHA-256：`FC4CF36A12DB4BF0A3B8695EDA035FA97F9456A8B66991378C6F39A599DE84A1`

截图按仓库规范不提交 Git。
