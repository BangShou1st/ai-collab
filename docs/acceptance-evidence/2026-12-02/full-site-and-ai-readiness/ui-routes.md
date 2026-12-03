# 全站 UI 实机路由清单

- 日期：2026-12-02（Asia/Shanghai）
- 验收方式：BrowserSkill `bsk` / Edge Agent Window；路由和二级页面只读浏览。后续按授权对「书生」触发一次连接能力探针（HTTP 429 / 额度不足），并尝试发布共享（HTTP 400 / 准入门禁拒绝）；未修改项目数据或模型配置。
- 页面口径更正：源 `router.ts` 实际有 35 个带组件的路由条目（公开/邀请 6、工作台级 5、管理台 5、项目域 19）。另有 6 个重定向/别名，以及单独记录的 `/tasks?view=milestones` 视图状态；此前把视图状态计入路由，造成“36”计数，现以源文件条目数为准。
- 桌面视口：Edge Agent Window（CSS 约 1598×841；PNG 约 2397×1262–1263，设备像素比约 1.5）。窄屏使用 390×844 CSS px、DPR 1、移动与触控模拟。
- 二进制截图目录（仓库外）：`E:\project\_archive\ai-collab-archive\2026-12-02\full-site-and-ai-readiness\screenshots`
- 2026-12-03 最新清点清单：`phase-b-2026-12-03-sub-ui-final-manifest.csv`，SHA-256 `14B41951204235AE9A17EC688A36D9776BB0355C292A2A706074F17E258DEA0C`；含 35 个组件路由、1 个里程碑视图状态、7 个窄屏状态与 8 个二级状态（共 51 行记录）。
- 当前外置截图全量散列清单：`phase-c-2026-12-03-full-screenshot-sha256.csv`，共 174 个 PNG，SHA-256 `41FA6BE2D8D53B77AC15EA4511E8C4F412875A2728DBB63924CF0ED497E87B6B`。其中含历史/探索截图；正式路由与验收证据以本文登记的条目为准。
- 初始路由证据截图：58 张（51 张桌面路由/二级状态 + 7 张 390×844 窄屏），另有 15 张早期协同阶段补充图，合计 73 张；这 73 张的 SHA-256 已在初始清点时逐张核对。2026-12-03 新增实测截图见文末增补清单。35 个组件路由与额外里程碑视图状态均有记录；重置/验证页记录缺少真实 token 的失效态，邀请页使用无效占位码。

| 页面/路由 | 最终 URL / 页面标题 | 视口 / 关键状态 | 二级交互 | 截图文件 | SHA-256 | 观察 |
|---|---|---|---|---|---|---|
| `/projects` | http://localhost:5173/projects · 我的项目 | 项目列表，单张验收项目卡片 | 新建项目入口可见，未打开 | `ui-project-list-desktop.png` | `90CFAFF85EA330753767A60039ED0197E2653C08A085C587952EEEC9ECBE8F74` | 单项目卡片位于左上，右侧留白较大；卡片完整，无明显截断/重叠。 |
| `/projects/{id}/dashboard` | http://localhost:5173/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/dashboard · 项目概览 | 项目进度、文档、动态 | 导航父菜单展开 | `ui-project-dashboard-desktop.png` | `EC22187F690901696F95C0E15555216DB53D49B50CA55F1490E25C17F3C935AF` | 暖纸面板层级清晰；列表需纵向滚动；首屏内容未重叠。 |
| `/admin` | http://localhost:5173/admin · 平台概览 | 管理员首页；共享供应商计数 0 | 配置 AI 供应商/管理账号入口可见 | `ui-admin-overview-desktop.png` | `4A0730C6DFB1692A320A2EFA9A4B53F39E029C03B0DE79391B50875D97415DE2` | 四张统计卡与双栏内容区对齐，无截断/重叠。 |
| `/admin/users` | http://localhost:5173/admin/users · 账号管理 | 5 个账号表格 | 新建账号弹窗另见二级截图；未提交 | `ui-admin-users-desktop.png` | `4D414E022A0A2EAFEF21D1FBD36BA2912ECD4EF0DA6F9B4AFBECDD41B1E635A7` | 表头与五行账号完整，未见横向溢出。 |
| `/admin/ai-providers?tab=chat` | http://localhost:5173/admin/ai-providers?tab=chat · AI 供应商 | 对话模型 Tab；3 个连接 | 对话/向量/重排 Tab；添加服务商入口可见 | `ui-admin-ai-chat-desktop.png` | `6F6ACEF782E286337172EFA5D09BBDC3746F6520523A19A15381DFD7D43D65E5` | 服务商按纵向连接卡片排列；书生显示共享已撤销，另有 ModelScope/Ollama 临时连接；首屏外可滚动。 |
| `/admin/ai-providers?tab=embedding` | http://localhost:5173/admin/ai-providers?tab=embedding · AI 供应商 | 向量模型 Tab；本地 qwen3-embedding:0.6b，索引 5/5 完成 | 刷新状态/连接测试/构建索引/保存入口可见，未触发 | `ui-admin-ai-embedding-desktop.png` | `AFDAFA8EE09857454DD202A525166185F9EB946E8035B3B82A1B79FAE9951079` | 配置表单双列对齐，卡片暖纸底色，无明显遮挡。 |
| `/admin/ai-providers?tab=reranker` | http://localhost:5173/admin/ai-providers?tab=reranker · AI 供应商 | 重排模型 Tab；无档案、未绑定全局用途 | 绑定用途入口禁用，无可点档案 | `ui-admin-ai-reranker-desktop.png` | `007935072E367C342A09430157DB8DC0A2112AE5C1E39EFFD3E6ECF496D40317` | 空状态居中，无截断/重叠。 |
| `/admin/notifications` | http://localhost:5173/admin/notifications · 系统通知中心 | 未读事件 0，全部历史 1 | 未读/历史 Tab；标为已读按钮禁用 | `ui-admin-notifications-desktop.png` | `D92398B1BB70845380273A8F8CCEEFCC90C79A4B86EEBAAC7CF4F032D9E688A8` | 空状态居中，页面层级正常。 |
| `/admin/settings` | http://localhost:5173/admin/settings · 系统设置 | 基础开关与维护模式 | 高级参数与变更历史可展开；本次未展开/修改 | `ui-admin-settings-desktop.png` | `494AE934858CFE9AB322E9B9C15CC46402D2A2DB00D681350D8810FE503CC8C2` | 开关卡片双列、下方折叠行完整，无叠层。 |
| `/home` | http://localhost:5173/home · 工作台 | 待审批 Agent 1，未读通知 1，项目 1 | 开始协作引导与任务/审批入口可见 | `ui-home-desktop.png` | `B2377E4E9441CB05F2924DA1F924A8A3DB467E17F8DD46A4641F3E5DA0CEB6F4` | 引导五卡横排且可读；首屏下方内容可纵向滚动，无明显遮挡。 |
| `/settings/ai` | http://localhost:5173/settings/ai · AI 设置 | 个人模型与连接设置 | 服务商卡片与新增入口可见，未修改 | `ui-ai-settings-desktop.png` | `8285806DB8A0C132FC59606AD31679126B9168ABB80F22FE7A10E5108DA4B68D` | 个人设置显示 2 个模型/连接、0 个全站共享；临时 ModelScope 与 Ollama 连接仍在，卡片完整。 |
| `/account` | http://localhost:5173/account · 账号设置 | 账户资料 | — | `ui-account-desktop.png` | `4E9BD3F35FC13CB8216851BD6A370F218587ED952DB67E0E975E478D6983ADC1` | 资料、邮箱、改密、会话四卡并列；字段和按钮均可见，无溢出。 |
| `/notifications` | http://localhost:5173/notifications · 通知中心 | 个人通知 | — | `ui-notifications-desktop.png` | `E5DA3A3E7F95230C5E91137690CDB348BAE5F1D073467E145B3983B2D50ED865` | 一条文档处理失败通知完整展示；说明和标记已读按钮无截断。 |
| `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/tasks` | http://localhost:5173/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/tasks · 任务中心｜AI 驱动的项目协作与知识管理平台 | 默认看板、0 条任务; PNG 2397×1262 | — | `ui-project-tasks-desktop.png` | `156DB7CE2BC18E2C04CA69994285C5433AC562DC03B704B905F43626160ED232` | 默认看板 5 列均为空；与 /board 截图相同，列表视图另见二级截图 `ui-project-task-list-desktop.png`。 |
| `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/board` | http://localhost:5173/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/board · 任务看板｜AI 驱动的项目协作与知识管理平台 | 任务看板; PNG 2397×1262 | — | `ui-project-board-desktop.png` | `156DB7CE2BC18E2C04CA69994285C5433AC562DC03B704B905F43626160ED232` | 看板 5 列均为空，列宽/空态完整；与 /tasks 默认态相同。 |
| `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/gantt` | http://localhost:5173/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/gantt · 甘特图｜AI 驱动的项目协作与知识管理平台 | 甘特图; PNG 2397×1262 | — | `ui-project-gantt-desktop.png` | `DBD52495BB8311783D32ADFB785E9AD84BCDBF0599829B1FAF412DCBBFFE3B58` | 无任务/日期时显示清楚的甘特空态，工作区没有溢出。 |
| `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/dependency-graph` | http://localhost:5173/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/dependency-graph · 依赖图｜AI 驱动的项目协作与知识管理平台 | 任务依赖图; PNG 2397×1262 | — | `ui-project-dependency-desktop.png` | `5DE1E818E20ADD52F74D12DFE06F4518AE51930A223172DFA5CB44E298541D00` | 无任务/边为空态清楚，图区域完整。 |
| `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/calendar` | http://localhost:5173/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/calendar · 日历视图｜AI 驱动的项目协作与知识管理平台 | 日历; PNG 2397×1262 | — | `ui-project-calendar-desktop.png` | `885FEB4D41248B727F80225C09602CD395A9FC066F61D3A342ABEA56A7FE8078` | 2026 年 12 月日历网格与月份控制完整，单元格边界清楚，无重叠。 |
| `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/member-load` | http://localhost:5173/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/member-load · 成员负载｜AI 驱动的项目协作与知识管理平台 | 成员负载; PNG 2397×1262 | — | `ui-project-member-load-desktop.png` | `8EB94266AFC79204F73D592B2D957C4A8AB1C7A92BF6D354C12AC0059DCDD8B1` | 一名成员统计卡靠左，右侧留白较大；卡片数据完整。 |
| `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/weekly-report` | http://localhost:5173/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/weekly-report · AI 周报｜AI 驱动的项目协作与知识管理平台 | AI 周报; PNG 2397×1262 | — | `ui-project-weekly-report-desktop.png` | `E58F64F30418B8D0C89C3116D1FA5137BFF94DBC36FF86BA34D92351023FD841` | 本周/累计统计均为 0，并显示数据说明；纵向长页正常滚动。 |
| `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/risk-analysis` | http://localhost:5173/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/risk-analysis · 延期风险分析｜AI 驱动的项目协作与知识管理平台 | 延期风险分析; PNG 2397×1262 | — | `ui-project-risk-analysis-desktop.png` | `EB609CA74F63218818AFE98F15DC4460ACB187984F793B971B481B48E286C05A` | 风险指标 0，状态说明当前无活跃任务；空态正常。 |
| `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/plan-comparison` | http://localhost:5173/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/plan-comparison · 规划对比｜AI 驱动的项目协作与知识管理平台 | 规划对比; PNG 2397×1262 | — | `ui-project-plan-comparison-desktop.png` | `04C3AA8B47AE927D7B56B0F026BDBCB2EAD92AAEF944BD98B2AE5B173C829193` | 无规划时显示明确空态，任务规划选择器完整。 |
| `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/milestones` | http://localhost:5173/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/milestones · 任务中心｜AI 驱动的项目协作与知识管理平台 | 里程碑管理（重定向）; PNG 2397×1262 | — | `ui-project-milestones-desktop.png` | `D58AA67903FBF408331BACCBAB7EA9D7931DABB88DDF5DF56132909C14A8C50C` | 进入里程碑视图；无里程碑空态与创建入口均可见。 |
| `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/members` | http://localhost:5173/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/members · 成员管理｜AI 驱动的项目协作与知识管理平台 | 成员管理; PNG 2397×1262 | — | `ui-project-members-desktop.png` | `7DC425CF9BF092D83F82D5AF0328A519FFABF8E94624F3C5376E31081B6B8C05` | 已通过 BSK DOM 只读确认唯一成员的角色文本为“所有者”，单元格未被 aria-hidden；先前缩放截图未能辨清。 |
| `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/documents` | http://localhost:5173/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/documents · 项目文档｜AI 驱动的项目协作与知识管理平台 | 项目文档; PNG 2397×1262 | — | `ui-project-documents-desktop.png` | `E325BC0EAE16D898C935140CCE809A5C89BE24DDA09140F2A44EA77B89EBB781` | 5 份文档表格完整；较长标题换行，动作仍可读，无重叠。 |
| `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/knowledge` | http://localhost:5173/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/knowledge · 知识问答｜AI 驱动的项目协作与知识管理平台 | 知识问答; PNG 2397×1262 | — | `ui-project-knowledge-desktop.png` | `6F502AEA5C5FC317EA63ECB1C6BD24B701A7193E52369D2F8951F2F3903FB70A` | 10 个会话、既有引用卡片与固定输入区可见；双引用卡片无重叠。 |
| `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/knowledge-source` | http://localhost:5173/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/knowledge-source · 飞书知识源｜AI 驱动的项目协作与知识管理平台 | 飞书知识源; PNG 2397×1262 | — | `ui-project-knowledge-source-desktop.png` | `496273C179B026696B68677259952ABBFFA47E6C356B2344D21882A561CDB6B9` | 暂无飞书知识源空态和连接区完整。 |
| `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/ai-planning` | http://localhost:5173/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/ai-planning · AI 任务规划｜AI 驱动的项目协作与知识管理平台 | AI 任务规划; PNG 2397×1262 | — | `ui-project-ai-planning-desktop.png` | `BBD739E5B53A49EC028E1B28925A7DCA22CD8FFE2284C28EA86BCB119EA01756` | 当前 0 份规划，空态与创建入口完整。 |
| `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/agent` | http://localhost:5173/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/agent · 项目协作 Agent｜AI 驱动的项目协作与知识管理平台 | 项目协作 Agent; PNG 2397×1262 | — | `ui-project-agent-desktop.png` | `BEF71B0B92EB210E7F0CB4F6BDF5478C80B57D6BE9BA280DFD1D472EA38AC569` | 历史对话/输入区/记忆入口可见；旧会话当前模型为验收临时 Ollama qwen3.5:4b。 |
| `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/integrations` | http://localhost:5173/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/integrations · 集成与 MCP｜AI 驱动的项目协作与知识管理平台 | 集成与 MCP; PNG 2397×1262 | — | `ui-project-integrations-desktop.png` | `A2798DF871DC9B7A9113D8695C78D9B0F00D40D58069AC2A1F205A30AB03CA3B` | 无 MCP 连接空态和新增入口完整。 |
| `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/audit-logs` | http://localhost:5173/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/audit-logs · 操作日志｜AI 驱动的项目协作与知识管理平台 | 操作日志; PNG 2397×1262 | — | `ui-project-audit-logs-desktop.png` | `18A8476FBBA5E1059AC92D523D30E383140C84DAC59B68B53D32AAF5EEA9ECAC` | 日志表格按时间展示，长列表可滚动，列无明显重叠。 |
| `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/activity` | http://localhost:5173/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/activity · 项目动态｜AI 驱动的项目协作与知识管理平台 | 项目动态; PNG 2397×1262 | — | `ui-project-activity-desktop.png` | `E24ACD261A461D3452ACC79F10DA6FAA3162F95A46B3BF24BF723DCCFFCF6CA7` | 时间线与在线状态完整，长列表可滚动。 |

## 二级交互与弹窗截图

| 页面 / 二级状态 | 最终 URL / 状态 | 视口 / 关键状态 | 交互边界 | 截图文件 | SHA-256 | 观察 |
|---|---|---|---|---|---|---|
| `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/tasks?view=list` | http://localhost:5173/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/tasks?view=list · 任务中心 | 列表视图；0 条任务 | 列表 Tab（由侧栏进入）；新建任务弹窗另列；未提交 | `ui-project-task-list-desktop.png` | `0D2E6E74834503E86BED813386BEB6542DFFB8603EABE0CC4676740B394C482E` | 四个筛选器横排完整；空状态和分页完整，无重叠。 |
| 任务中心 · 新建任务弹窗 | http://localhost:5173/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/tasks?view=list · 新建任务 | 桌面 PNG 2397×1263 | 弹窗只打开并关闭；未填写/提交 | `ui-task-create-dialog-desktop.png` | `2094B269B595EBB4F52B4FA8A1282A75B2E37B362D7EEC2124004D8162B430B4` | 休止后弹窗为不透明暖纸卡片，字段双列完整；空白初始态立即显示“任务标题不能为空”，创建按钮禁用。 |
| 管理台账号 · 新建账号弹窗 | http://localhost:5173/admin/users · 新建账号 | 桌面 PNG 2397×1262 | 空表单只打开并取消；未填写/提交 | `ui-admin-users-create-dialog-desktop.png` | `D37901B19BCB2251EFAD0F899F8A295FA03EEDB3F09F6305E2083E72C159F8A5` | 用户名、显示姓名、初始密码和操作区完整，弹窗居中无重叠；确认按钮在必填项为空时仍呈可点样式，未提交因此未验证校验结果；截图未含凭据。 |
| 项目文档 · 上传弹窗 | http://localhost:5173/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/documents · 上传项目文档 | 桌面 PNG 2397×1262 | 弹窗只打开并关闭；未选择文件/上传 | `ui-document-upload-dialog-desktop.png` | `536DFA98681763499CD81A41105C2F6DEA188C290FF857473A9741EDDB42A53C` | 拖放区、支持格式与空文件提示完整；上传按钮禁用。 |
| 项目文档 · PostgreSQL PDF 详情抽屉 | http://localhost:5173/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/documents · 文档详情 | 桌面 PNG 2397×1262 | 只打开详情；未点击下载/删除/交给 Agent | `ui-document-detail-drawer-desktop.png` | `F61990466A938282DEB072A0AEA0F0AE3C299DB04B21DE014FCE1EA8F1D67D16` | 右侧抽屉包含 PDF 状态、767 chunks、1024 维向量信息与跳转入口；字段完整无截断。 |
| 知识问答 · PostgreSQL/Django 引用抽屉 | http://localhost:5173/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/knowledge · 引用来源 | 桌面 PNG 2397×1262 | 只打开 S3 来源抽屉；未下载原文 | `ui-knowledge-citation-drawer-desktop.png` | `8C040272587EF6B73773D36B8779E8EA3929C73CC094CE538C113F5AFD11035C` | 显示来源编号/文件/章节/78.5% 相似度及引用内容；右侧抽屉可滚动，下载入口完整。 |
| 项目 Agent · 项目记忆抽屉（已发布） | http://localhost:5173/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/agent · 项目记忆 | 桌面 PNG 2397×1262 | 只打开抽屉；未运行提取任务 | `ui-agent-memory-drawer-desktop.png` | `7460A44CFE85AEC62CE2D773A3C9DA7D944DB5CA8FAD689519DD118DFF74F14E` | 显示 0 条已发布记忆与 3 条待审入口；空状态和 3 个 Tab 完整。 |
| 项目 Agent · 记忆待审候选 | http://localhost:5173/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/agent · 项目记忆/待审候选 | 桌面 PNG 2397×1262 | 只浏览；未批准/拒绝任何候选 | `ui-agent-memory-candidates-desktop.png` | `DA0FA70FE85CFE26B6840EA9E8BC5EFB19C9279E5554AC172051B15A91B93AF8` | 3 张候选卡片、置信度与来源可读；两条标题相同的候选均保持待审。 |
| 项目 Agent · 运行检查器 | http://localhost:5173/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/agent · 运行检查器/上下文 | 桌面 PNG 2397×1262 | 只打开右侧检查器 | `ui-agent-run-inspector-desktop.png` | `E03210D209CEFF0D573A3B847078D0A014E94B05E3473D6CDC52A5B6639BE9D9` | 运行上下文/Token/模型与记忆状态显示完整；右侧栏未遮住主对话。 |
| 项目 Agent · 历史执行过程（折叠） | http://localhost:5173/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/agent · 历史会话 | 桌面 PNG 2397×1262 | 选择已失败会话；执行过程默认折叠 | `ui-agent-history-collapsed-desktop.png` | `5E880F3EFB64854F473307152C451015D4749EAEBA914ECDF726F2F042600CB8` | 多轮历史中分别显示完成/失败/待处理摘要，旧轮次保持折叠。 |
| 项目 Agent · 历史执行过程（展开） | http://localhost:5173/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/agent · 历史会话 | 桌面 PNG 2397×1262 | 展开一轮 4 步项目读取过程 | `ui-agent-history-expanded-desktop.png` | `A7A0C4551EC50C6D7F21BEC4295BCD6F64956D495B07BB829D19861DEE62A3C0` | 摘要展开为“查阅项目资料/4 项查询”；活动卡片布局可读，长对话区域可滚动。 |
| 项目 Agent · 模型选择器展开 | http://localhost:5173/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/agent · 选择协作 Agent 模型 | 桌面 PNG 2397×1262 | 仅打开/关闭下拉；未切换模型 | `ui-agent-model-selector-desktop.png` | `79F869F8690E127931D52C20F0595C290D72487F68AC7B14589D53F42E78432E` | 列出 ModelScope 与 Ollama 两个个人模型；当前 Ollama 保持选中，弹层完整可读。 |
| AI 供应商 · 模型编辑对话框 | http://localhost:5173/admin/ai-providers?tab=chat · 编辑 qwen3.5:4b | 桌面 PNG 2397×1262 | 查看现有配置后点取消关闭；未保存 | `ui-ai-model-edit-dialog-desktop.png` | `E5473660D832F28C1FF710E3CE5C03F67325C400CCFA8FDF8050A3E4ECEE691E` | 表单字段完整、未见遮挡；没有显示 API key、token 或密码。 |
## 重定向与别名验收

下表以 BSK 导航后只读读取的最终 URL 与页面标题为准。别名复用对应落地页截图，不重复生成图片。

| 输入路径 | 实测最终路径 / 页面 | 落地页截图 | SHA-256 | 结果 |
|---|---|---|---|---|
| `/` | `/home` · 工作台 | `ui-home-desktop.png` | `B2377E4E9441CB05F2924DA1F924A8A3DB467E17F8DD46A4641F3E5DA0CEB6F4` | BSK read 确认最终 URL 为 `/home`。 |
| `/projects/:projectId` | `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/dashboard` · 项目概览 | `ui-project-dashboard-desktop.png` | `EC22187F690901696F95C0E15555216DB53D49B50CA55F1490E25C17F3C935AF` | 已验证。 |
| `/admin/overview` | `/admin` · 平台概览 | `ui-admin-overview-desktop.png` | `4A0730C6DFB1692A320A2EFA9A4B53F39E029C03B0DE79391B50875D97415DE2` | 已验证。 |
| `/admin/config` | `/admin/settings` · 系统设置 | `ui-admin-settings-desktop.png` | `494AE934858CFE9AB322E9B9C15CC46402D2A2DB00D681350D8810FE503CC8C2` | 已验证。 |
| `/admin/embedding` | `/admin/ai-providers?tab=embedding` · AI 供应商（向量模型） | `ui-admin-ai-embedding-desktop.png` | `AFDAFA8EE09857454DD202A525166185F9EB946E8035B3B82A1B79FAE9951079` | 已验证。 |
| `/projects/:projectId/milestones` | `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/tasks?view=milestones` · 里程碑管理 | `ui-project-milestones-desktop.png` | `D58AA67903FBF408331BACCBAB7EA9D7931DABB88DDF5DF56132909C14A8C50C` | 已验证并截图。 |

## 公开认证与邀请路由（6 页已检查）

用户已开启 BrowserSkill 的 Edge InPrivate 扩展访问；使用 `bsk --incognito` 的隔离窗口打开以下公开路由，登录页未被现有登录态重定向。重置/验证页未使用真实 token，邀请页以 `invalid-acceptance-check` 占位码检查无效邀请状态；没有生成账号、token 或邀请。

| 路由 | 页面标题（router.ts） | 当前状态 / 视口 | 二级交互 | 截图文件 | SHA-256 | 阻塞说明 |
|---|---|---|---|---|---|---|
| `/login` | 登录 | 空用户名/密码表单；提交按钮禁用 | 未填写或提交 | `ui-auth-login-desktop.png` | `E33E128848439C2A8050954A97B703FCEAC2609C656412183C4D39B44C84B39D` | 登录页可见，未自动跳转到已登录工作台。 |
| `/register` | 注册账号 | 空注册表单；创建账号按钮禁用 | 未填写或提交 | `ui-auth-register-desktop.png` | `7CD5AF83FE2C68745FD8925ADAC12054C13C833EDAF157CE8A79B460259776E5` | 用户名、显示名、邮箱和双密码字段均可见；无账号写入。 |
| `/forgot-password` | 忘记密码 | 邮箱输入为空；发送按钮禁用 | 未填写或发送邮件 | `ui-auth-forgot-password-desktop.png` | `BC20550E16441BBD09723621C503CB04E96FCD8388D5C7B06EB45E7381000916` | 安全提示说明重置后其他会话失效；未触发邮件。 |
| `/reset-password` | 重置密码 | 未提供 token；显示“重置链接无效或已过期” | 未申请或提交密码 | `ui-auth-reset-password-desktop.png` | `784A50D66479FA57FD070C85C1893A2AD9AC2572444ADD2AFCF3D962A7ABD9DB` | 缺少真实重置链接时的错误态清晰，提供重新申请和返回登录入口。 |
| `/verify-email` | 邮箱验证 | 未提供 token；显示“验证链接无效或已过期” | 未触发验证 | `ui-auth-verify-email-desktop.png` | `EE31939B71503B4107BFDB2741D82A134345368A9C5CA7FD01DD7B3DE90AE26C` | 缺少真实验证链接时展示失效态及登录入口。 |
| `/invite/:code` | 项目邀请 | 使用无效占位码；显示“邀请无效” | 未登录、注册或加入项目 | `ui-auth-invite-invalid-code-desktop.png` | `11DBA161CBF26394C149434FBACEE8B685D7F321199597066E0BDE01AC2FEC66` | 已验证路由与无效码提示；有效邀请的成员加入流程未实测。 |

## 核心页 390px 窄屏实机截图

视口均为 CSS 390×844，DPR 1，移动与触控模拟；7 张均在外置目录逐张计算 SHA-256。

| 路由 / 页面 | 关键状态 | 视口 | 二级交互 | 截图文件 | SHA-256 | 视觉 / 响应式观察 |
|---|---|---|---|---|---|---|
| `/home` · 工作台 | 引导卡片与待办/审批统计 | 390×844 | — | `ui-home-mobile-390.png` | `FA3433718EA431828040A8E81633EBCAC75DFBAB75D0599687F8C1EAA7B7A505` | 卡片单列、信息可读；首屏后纵向滚动，无横向溢出或重叠。 |
| `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/dashboard` · 项目概览 | 1 名成员、0 任务；进度统计网格 | 390×844 | — | `ui-project-dashboard-mobile-390.png` | `976F0806A01DD6D34FC38281031EA87A8150CC6DFF2DC05D9B9A335B2D2F3E82` | 项目信息单列，统计双列；首屏底部继续纵向滚动，无横向溢出。 |
| `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/tasks?view=list` · 任务中心 | 列表视图、0 条任务、筛选和分页 | 390×844 | — | `ui-task-list-mobile-390.png` | `FB2848B9055D8F9E294F3DD824A31E5DFBA060DC8D04938AE61DFC0B19AFDB5D` | 视图页签与按钮可读；筛选器改为纵向排列，空状态和分页完整，无横向溢出。 |
| `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/knowledge` · 知识问答 | 10 个会话，已选事务文档会话 | 390×844 | — | `ui-knowledge-mobile-390.png` | `D743A716E0CB8B78325C9595D2207E90A3F82F380991EB379039A6553046E6B8` | 会话列表与答案区域各自纵向滚动；首屏显示部分答案，需分别滚动；未见横向溢出。 |
| `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/agent` · 项目协作 Agent | 已完成会话，64 步、0 次工具调用 | 390×844 | — | `ui-agent-mobile-390.png` | `189C01B779DB42271C7AF367307650D59B9DB41C29B6556CEDF0DA17964D6A1E` | 长对话区域可纵向滚动，输入区固定在底部；控件无明显重叠或横向溢出。 |
| `/settings/ai` · AI 设置 | 2 个个人连接、2 个模型、0 个全站共享 | 390×844 | — | `ui-ai-settings-mobile-390.png` | `36147C22D44DC7AB4CDCDFE4649336CBE681CD053CBD627FE7A6626E4C1C5194` | 连接卡片单列，需纵向滚动查看后续内容；首卡动作可见，无横向溢出。 |
| `/admin/ai-providers?tab=chat` · AI 供应商 | 对话模型 Tab、3 个连接、0 个全站共享 | 390×844 | — | `ui-admin-ai-providers-mobile-390.png` | `3211E4FD89B46F44E791F96CB152A27A1C2B478F714E8FD03D0FD6AA3A3BCB89` | 供应商卡片单列；按钮与模型状态可读，页面纵向滚动，无明显横向溢出。 |

## 其他只读交互的未覆盖项

- `TaskDetailDrawer`：在初始路由截图阶段项目任务数为 0，因此该轮未打开；随后 T3 批准路径真实创建 1 个任务，补充截图已验证详情抽屉及列表行操作。
- 能力检测抽屉：已按授权打开「书生」单模型探针；打开后自动发起连接测试，实际返回 HTTP 429（模型服务额度不足），界面显示已验证 0/4。没有重试其他能力。尝试发布共享的请求返回 HTTP 400，模型仍显示“共享已撤销”，全站共享数仍为 0；未绕过服务端准入门禁。
- 任务创建、文档上传、知识引用、Agent 记忆/检查器/历史以及模型选择器与模型编辑对话框均按上方二级截图表覆盖；只开关/浏览，没有提交或保存。

## 视觉复核与数据边界

- 58 张路由主证据图（51 张桌面图、7 张窄屏图）均已登记 SHA-256；加上目录内 15 张补充图，归档目录合计 73 张 PNG。文件级 hash 清点逐张核对完成。
- 390px 核心页均能读到主要标题和操作；未见横向溢出或明显重叠。知识问答与 Agent 使用内部纵向滚动；其余较长页面通过纵向滚动查看。
- 初始路由截图时项目为 0 任务、0 里程碑；T3 批准后新增 1 个任务，相关详情和编辑证据见下方 2026-12-03 补充。初始截图中的甘特、依赖、风险和规划空态不代表流程已实测。成员角色经 DOM 只读确认文本为“所有者”。
- 管理台为 0 个全站共享模型；「书生」共享已撤销，个人设置仍显示 ModelScope 与 Ollama 临时连接。全程没有提交表单、改变模型选择或修改应用数据。

## 归档目录中其余 15 张补充截图的 SHA-256

以下文件与本路由主证据同存于用户指定的外置目录；保留原名，仅登记完整 SHA-256，不将其计作本清单新增路由截图。

| 文件 | SHA-256 |
|---|---|
| `admin-ai-providers.png` | `91619C034D62AC73C7A6714396974A1D625E435801E1698C85C25719F952F7B2` |
| `agent-model-dropdown.png` | `5017FDA19EBE0B6F806A0A94C507795220CBA2C763F34710EC130F4D8C7C989E` |
| `agent.png` | `785AA1B08B78937C54190591E839092B935879E2ACF47919B06C4F7F51A9E9FF` |
| `ai-model-form.png` | `9075B382125AC911B81C1F3DAF30CF0E0EEA803A011010B28736A49083180ECE` |
| `ai-settings.png` | `A55D62A47CBA6F77C08AFB4560D13C0D2032E7F786E746E02053335C2BD69274` |
| `knowledge.png` | `7DC8164451E9E7B0110F2DB909079B0A7ADAAA1271DCDCE03ECD4692A8CBC805` |
| `sub6-01-home.png` | `ECDCBCD0CC21B7654182141A7E02E01E086EF24A78021AA2C556913E4CB4B52A` |
| `sub6-02-settings-ai.png` | `2DDD4F71616C4880CE6BCEEBE903AF7B5532FA4E208519492DEB38ADC3F83C26` |
| `sub6-03-account.png` | `73A3FCD003A71650CDD470770458321C3CFD260E96F8F7250BCC4B2816368B97` |
| `sub6-04-notifications.png` | `F56375BFF61DD3A2465BA355478C7AA2A1BF4B86A6F87B5C716597299F2BC85D` |
| `sub6-05-projects.png` | `8A871CEDC1F45E8EE42D266096F68F6293BC784BF1BD4DABD58805E804B94546` |
| `wave2.5-baseline-agent.png` | `477E7FA91A844367A6C00D71B545D9F9E70E771067102D192B0FC7B3E83173D8` |
| `wave2.5-baseline-ai-settings.png` | `C8685C712FB133AABC7C3B4BF7A883276874C31646D89729686AD2846118C1BA` |
| `wave2.5-baseline-home.png` | `DF508CE5C35967CD4585089AFCD39F6937CD439AB1AC34E12229EC64E78AF928` |
| `weekly-report-before.png` | `F966045731697E6CCA519A59C445597EC70FB5CCCA1113EF08D6E54CE7B53180` |

## 2026-12-03 修复后补充证据

二进制截图均外置于 `E:\project\_archive\ai-collab-archive\2026-12-02\full-site-and-ai-readiness\screenshots`；此处只登记用途与 SHA-256。

| 文件 | 验收内容 | SHA-256 |
|---|---|---|
| `phase-b-2026-12-03-final-project-dashboard-desktop.png` | 项目概览在“项目信息”卡片中显示项目名称“全站体验验收” | `6C1E6D74F727F6912D6E0A29F7EB3E344897F3BC20804ACDA42E279AA2DDA38A` |
| `phase-b-2026-12-03-final-project-dashboard-mobile-390.png` | 390px 项目概览标题可见，无横向溢出 | `BB83F4E0515FF567AC7253AF1F6154859C4DDDEAEDF890E46D84D649A854B4B6` |
| `phase-c-2026-12-03-task-edit-t3-current-values.png` | T3 编辑窗显示标题、描述、负责人、里程碑空值、当前/目标状态、优先级、工时与日期；未保存 | `D8B01AE98030834F16FCF1591708E30748336E7890C2454E798DF6BCBDC67B9C` |
| `phase-c-2026-12-03-task-edit-target-in-progress.png` | 目标状态选中“进行中”后控件清晰显示所选值；取消编辑后任务仍为“待处理” | `13567EAE1439E8734E0E17BB32BA213886C16FE994A02A89CB717C03EFC7719A` |
| `phase-b-2026-12-03-secondary-task-detail-drawer-t3.png` | T3 新增任务详情抽屉实机画面 | `0261A20A363C33A9B3CAFD10E7E93B78E0E8B10B0DE6E34DE2EA33444219347E` |
| `phase-c-2026-12-03-agent-approved-card-t3-final.png` | CREATE 审批卡展示单份人类可读摘要，结构化 diff 默认折叠 | `3667D168CC9F99639871501796269767DB89940B7DA066BE580BD648047B09A5` |
| `phase-c-2026-12-03-agent-rejected-card-t3-final.png` | REJECTED 审批卡的字段摘要与技术详情展示状态 | `34FB8710AD65AFBE342621959C5C9BBFB513D9DAAB0D6C1F0F4D8EADB8B45AC4` |
| `t5-resume-rate-limited-post-fix.png` | 单次提交同目标续跑消息后，原 Agent run 重排队并显示后续限流失败 | `71C082F067406DAF71998EA41E2FA6EC9DB8DD27A7A363EE4BA16FEDE394876C` |
| `t2b-pitr-post-fix-rate-limited.png` | 修复引用收集后使用原 PITR 问句复测；上游限流导致没有最终答案/引用 | `6A7B6C3C35FC4AC303AD636A378DEB2E817C16FFD7345374407FDC27D73EFB6C` |
| `t2-pitr-deepseek-post-key.png` | ModelScope Key 更新后，DeepSeek 完成 PostgreSQL 17 PITR 回答并显示官方 PDF 引用 | `CBAB6DD4532BF58AB41021A5F3FE0ECC18899DFE563C952098AD23780D1EAF82` |
| `t4-clarification-deepseek-post-key.png` | DeepSeek 澄清后同一 run 成功，四项任务经审批创建 | `61043F16187DA97C93F38D92723637CF2A83E3BA6839918CD57F494B5F437482` |
| `t5-pause-resume-deepseek-post-key.png` | DeepSeek 暂停后同一 run 仅提交一次续跑消息并成功完成 | `F45CCD414618193D5F925EF4BFDB9B84FC25F63624262857C10DCFC41A4A96C9` |
| `t7-memory-l1-deepseek.png` | 删除来源前，DeepSeek 注入 L1 记忆并回答来源文档事实 | `4EC2A75C3F7536F737C9CA54B35B482288C653A233F28EE909AE6CB51727B6EE` |
| `t7-memory-source-revoked-no-recall.png` | 来源删除并失效后，下一轮不注入该记忆且回答未召回 | `FB80CB3304458FCB85EEA209239469A4624F45F771C79FA23CA92ABD095DDDFF` |
| `t8-planning-detail-retry-internal-error.png` | ModelScope Key 更新后重试 v2 草稿细节，仍在 `REPAIR 0/2` 阶段报内部错误；未确认规划 | `D19E5DE8E5B506C1FBB09DE9C0D3F74074596B1FF96811E839713396C455EE34` |
| `E:\project\_archive\ai-collab-archive\2026-12-03\sub-ai-acceptance\screenshots\t4-final-after-fix.png` | T4 修复后澄清结果卡片截图 | `FDD49964A1C837CDDD8162A8A452CC4AA34491C1A8165E686D29327AF32371C1` |

2026-12-03 完整外置截图清单 `phase-c-2026-12-03-full-screenshot-sha256.csv` 共 180 项，文件与 SHA-256 逐项核对为 180/180，无差异；清单自身 SHA-256：`8D5D52DF23F8ED3E458EDBBCBD979E640043273ED38DF3C4CDA5AC63DE3A70CB`。T4 单独归档截图位于上表所列的 2026-12-03 子 Agent 目录，不属于这份 180 项清单。

任务列表的 T3 行“编辑”已验证能打开并带入当前任务值；“删除”打开确认框后选择取消，任务仍保留。该验收没有保存编辑或删除任务，也没有打开 T4 待审批提案。

## 2026-12-03 T8 规划修复后复测

| 规划 | 页面结果 | 数据核对 | 外置截图 |
|---|---|---|---|
| `248d28ea-fdd7-4bbc-b97d-4bd4cd169d85` | 原 PITR / Django 规划仍为 `READY_WITH_ISSUES`，未将其标记为通过 | 未确认、未创建正式任务 | 前序失败态截图见上方 |
| `e5558ebd-9412-49a3-90aa-d0708099a5dd` | 新建告警响应规划生成骨架后，经来源修订及采纳 4 个建议负责人，保存为 `READY v4`；未分配 0 | 活动 attempt=false；confirmed=false；确认记录 0 条；唯一生成 attempt 为 `SKELETON:SUCCESS` | `E:\project\_archive\ai-collab-archive\2026-12-02\full-site-and-ai-readiness\screenshots\t8-planning-ready.png` |

T8 状态卡截图为 BSK 对规划卡片的原生截图裁切，显示标题和 `规划已就绪 · v4`，SHA-256：`ADC4E4588CCDE22EB617A9D403D0F2ECEDA9EED67437DB624CD28D2FA8CE0C3D`。全流程没有点击“确认并创建任务”。

## README 展示截图更新（2026-12-03）

以下 12 张图来自本机当前 UI，经 BSK 按路由检查并替换；PNG 位于仓库 `docs/images/`。第 09 张映射到当前实际提供的项目 MCP 集成页。

| 文件 | BSK 路由 | SHA-256 |
|---|---|---|
| `01-workbench-home.png` | `/home` | `B5B4D0E290ED2B182A4747CB5197D4EE4EE181C6984185E2CF2DA89ED71490BE` |
| `02-task-board.png` | `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/board` | `B39FFA8B538FB6E096AF03DB0D051F0202530C25E697C1C69261426F6BD7BB3C` |
| `03-tasks-gantt.png` | `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/gantt` | `F87E08221402DA65CDAFAD1A33678B24DED212E6544866EDF79BC4C8BA09F067` |
| `04-task-planning.png` | `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/ai-planning` | `7E9F5D83D8ADCA710E83B0D50042C53F910FD64E44B9BFF8B34EBB10EEF13339` |
| `05-agent-workspace.png` | `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/agent` | `11ED12C14835F1585E2BA3ED6B7D9448AD448610C7748717A96B43AB15139C1E` |
| `06-weekly-report.png` | `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/weekly-report` | `6B47F09158A97C88F65DC9B6336A18E7756D26447D636A841E1FCA9486D3E2B3` |
| `07-knowledge-rag.png` | `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/knowledge` | `8CDA58C49189178537BD2A20A2B6D195687B35BB812B4CF2AC9A2392304FC682` |
| `08-feishu-connector.png` | `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/knowledge-source` | `D3E8AFF09220E89E15D294CECA4475DA01ADE5917332FF58A2E293C80466F075` |
| `09-storage-connector.png` | `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/integrations` · 项目 MCP | `10D4BC426B0D692114DC1E1F4E1B36EFD8F74CBA9A81B0556CF096AFFCE3E8AB` |
| `10-ai-settings.png` | `/settings/ai` | `0C2AE31255A5F34FD39D0C363B793DF1083F04CD8F9797A50CDFE140A59F72AD` |
| `11-risk-analysis.png` | `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/risk-analysis` | `AAD6FA2EC80E9B05067085F98ACB9C6116C7782A3B6353140F024B59383B1314` |
| `12-document-assets.png` | `/projects/e5325fdf-eb32-44f2-af1e-930d25c9e704/documents` | `8DF0E95415258E33D483C85C06F10E843AC9AA5EB35AD70BC3A412C06BC6BF6D` |
