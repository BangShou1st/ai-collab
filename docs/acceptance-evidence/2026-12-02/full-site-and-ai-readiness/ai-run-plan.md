# Sub-AI 黑盒验收准备清单

- 日期：2026-12-02（Asia/Shanghai）
- 范围：只读预检、真实自然语言验收计划及部分执行记录；本文件不是最终验收报告。
- 浏览器：browser-skill bsk，Edge Agent Window；当前已登录账号显示为“诗途乐旅”。
- 边界：已对「书生」执行一次连接能力探针（HTTP 429、额度不足，能力仍未验证）；发布共享请求因服务端准入门禁返回 HTTP 400，当前共享模型数仍为 0。另以 ModelScope 个人云模型运行一个 Agent 只读多文档场景；最终 run 因后端引用页码类型转换错误失败，修复已提交到工作区，回归重跑待进行。尚未运行 RAG / Planning 业务场景。未触碰项目任务、文档或个人模型配置；以下预存记录均需保留并从新验收指标中排除。

## 只读预检基线

| 项目 | 观察到的事实 |
|---|---|
| 本地运行环境 | 后端 8090、前端 5173、PostgreSQL、Redis、MinIO 健康；旧 Worker 已由用户结束，新 Worker PID 15836 于 2026-12-02 21:01:57 启动，/healthz 返回 `ok`。Ollama `ps` 为空，没有聊天模型运行。Docker 主机映射端口为 PostgreSQL 5433、Redis 6380、MinIO 9002/9003、RocketMQ 9876/10911。 |
| 隔离项目 | “全站体验验收”存在；项目说明明确写明仅存放验收数据。项目概览显示 1 名成员、0 个任务。 |
| 项目文档 | 5 份文档均显示“可检索”，总计 1,156 chunks。PostgreSQL 17 PDF 767；Django transactions.txt 109；SkyWalking overview.md 24；Kubernetes pod-lifecycle.md 188；SkyWalking backend-alarm.md 68。 |
| 预存 Agent 状态 | 当前项目侧栏显示 4 个会话；可见 1 个旧会话等待用户输入，至少 1 个旧会话已完成、另有失败记录。项目记忆为 0 条、3 个待审。另一个已完成会话使用本地 Ollama qwen3.5:4b 且工具调用 0 次。它们都是基线，不纳入本次成功率/重复率，也不清理。 |
| 全站共享模型 | 管理台显示 3 个连接、3 个对话模型、0 个全站共享。 |
| “书生”模型 | 已启用，模型 deepseek-v4.1-flash-1017，200K 上下文 / 8,192 输出；Key 显示“已配置”，共享仍为“已撤销”。授权连接能力探针得到 HTTP 429（额度不足），0/4 能力验证；发布请求 HTTP 400，被服务端准入门禁拒绝。不得标记为当前可用或绕过门禁。 |
| 云端候选 | 验收临时-ModelScope 下 Qwen/Qwen3.8-Flash-Next，262K / 4,096，私有；既有界面记录显示对话、流式、Agent 工具能力已验证。首个 Agent 只读多文档场景完成 5 次模型调用和 8 次成功只读工具调用；最终收口因后端 `AgentRunFinishService.verifyCitations` 把 JSON 页码文本强转 `Number` 而失败。当前已修复，修复后重跑待进行。 |
| 本地模型 | 验收临时-Ollama 下 qwen3.5:4b，33K / 4,096，私有且 Agent 工具未启用；不用于长答、并发或 Agent 黑盒验收。 |
| 记忆架构场景（2026-12-02 初始快照） | 当时管理台可见 3 个 OpenAI 兼容连接，没有 Claude / Anthropic 连接。此场景验证项目记忆架构与 RocketMQ，不要求 Anthropic 模型；后续使用当前可用模型执行，结果见文末 2026-12-03 更新。 |

## 场景顺序与自然语言输入

Step 1 修复已加载至后端 8090 与新 Worker 9100；Worker 由 `target/local-dev/start-worker-local.ps1` 启动，该脚本移除继承的 `*_API_KEY`。Ollama 的 `qwen3-embedding:0.6b` 仅用于向量化。「书生」连接探针返回 HTTP 429 / 额度不足，发布请求因准入记录未通过返回 HTTP 400。ModelScope 候选的首个 Agent 只读场景因引用页码类型转换错误失败；现已修复并通过定向 PostgreSQL 测试，准备重跑同一自然语言需求后再决定恢复其他场景。所有业务提问须使用自然语言，不出现内部工具名或协议词。

| 顺序 | 场景 | 输入 / 操作 | 通过证据 |
|---|---|---|---|
| 1 | 项目只读分析和多文档检索 | “帮我看看这个项目里目前有什么风险或阻塞，再结合我们上传的资料给一下 PostgreSQL 时间点恢复（PITR）和 Django 事务提交回调分别需要注意的坑。” | Agent 运行、活动流与持久调用记录对应；检索拒绝数为 0、无重复调用；回答引用真实文档。 |
| 2 | 批准写操作 | “根据刚才查到的风险，帮我新建一个本周内要完成的高优先级任务，标题叫‘复核数据库 PITR 演练方案’，简述下关键步骤。”先确认仅 1 个待审批提案，再由人工批准。 | 以该次新 run 为范围，提案恰好 1 条，批准后任务恰好新增 1 条；项目动态含 Agent 来源；通知未读状态有对应新增。 |
| 3 | 拒绝写操作 | “再帮我顺手建一个下周的低优先级任务‘清理历史草稿’。”由人工拒绝。 | 本次 run 仅 1 个待审批提案；拒绝后项目任务新增 0 条。 |
| 4 | 结构化澄清 | “帮我把下周上线要做的几个任务都建一下。”收到追问后再补充明确模块、负责人和日期，继续执行。 | 先进入等待用户输入并展示澄清问题，补充后原 run 恢复并收敛；无额外重复提案。 |
| 5 | 暂停和续跑 | “帮我通读项目里全部技术文档，整理一份给新成员的后端避坑手册，再对照项目现有任务看漏了哪些项。”运行期间人工暂停；之后输入“重点补充下 K8s 和 SkyWalking 部分，继续吧”。 | 状态先暂停、再恢复并完成；续跑绑定原 run；活动流和持久事件顺序一致。 |
| 6 | RAG 长答及会话 A/B 切换 | 会话 A：“请根据项目资料写一份面向值班同学的 PostgreSQL 17 时间点恢复操作说明，涵盖恢复前检查、目标时间选择、恢复后校验和常见风险，尽量详细，约 800 字，并标出来源。”A 开始后立刻切到会话 B，提问：“请总结 Django 使用事务提交回调时应注意的执行时机和失败处理，并标出依据。”随后切回 A 观察进度。 | A、B 都完整收到结束事件并落库，均带正确来源引用；分别核对 session / message 关系，没有状态串台。记录 800 字要求是否达成，不用推测。 |
| 7 | PITR 与 Django 精准引用 | 分别问：“PostgreSQL 17 做时间点恢复时，配置归档和恢复目标需要注意什么？”以及“Django 中事务提交回调适合解决什么问题，回滚时会发生什么？” | PostgreSQL 命中官方 PDF 中正确 PITR 章节，Django 命中 transactions.txt；检查引用抽屉及原文段落。 |
| 8 | 模型切换和上下文保护 | 活跃 Agent run 期间尝试在 UI 选择器切换模型（只验证禁用表现，不发伪造请求）；空闲时选择较小窗口模型继续长会话。 | 活跃运行模型锁定；空闲新 run 显示按模型窗口重算预算或前置压缩事件；记录真实模型名、回复流和错误状态。 |
| 9 | RAG / 文档 / 任务到 Agent 的衔接 | 在文档详情使用“问此文档”，从知识问答、文档、任务和规划入口分别交给 Agent。 | 每次均打开新的本地草稿并带正确上下文；文档问答带单文档聚焦。 |
| 10 | AI 规划预览 | 在规划页选当前验收模型，输入一项真实的小范围项目改进计划，生成两阶段草稿并只检查预览。 | 记录两阶段结果与实测耗时；确认项目任务数不增加。 |
| 11 | 记忆与文档失效 | 选择已验证可用的 Agent 模型执行，不要求 Claude / Anthropic 服务商。先完成核心 RAG，再使用隔离项目内专用临时来源；观察记忆召回与 Redis 缓存，再通过 UI 修改/删除该来源并检查失效及下一轮不召回。 | 记录来源、记忆状态与 RocketMQ 消费证据；确认本次 run 使用的模型配置关联；测试来源按授权范围清理，不触碰五份基线文档。 |

## 指标与只读证据口径

- 每个实测阶段先记录项目任务数、当前 run / session、待审批提案数与已有的 4 个会话、3 个记忆待审基线。之后只按新生成的 run ID、session ID、message ID、approval ID、时间范围统计；绝不把既有失败、等待输入或 Ollama 会话计入本轮数据。
- 工具成功率和失败率以该次 run 的 agent_tool_invocation 终态统计；重复率按同一 run 内相同工具和等价参数的重复执行数核对。将 agent_run_event 持久事件与 UI 活动逐项对齐，并分别检查 SEARCH_REJECTED 事件数。
- 审批闭环通过该 run 关联的 agent_approval、project_task、project_event 与 notification 记录核实；审批拒绝只允许 proposal 状态变化，任务新增应为 0。保留首次记录中的全局待审批标记并确认项目归属，避免把已有审批归因于新测试。
- RAG 通过知识问答会话和消息、实际引用及文档来源核实。不能只按 HTTP 200 判成功；回答流必须收到终态、落库消息与 citations，且引用对应真实可见文档。
- TTFT 定义为用户提交至 UI 收到首个可见回答 token 的实测墙钟时间；provider latency 只采用后端持久事件或模型用量记录中的模型请求耗时字段。两者分别报告，不用其中一个推算另一个。
- 数据库查询使用只读连接与 SELECT，仅限隔离项目、对应新 run/session/approval ID；不得输出连接串、密钥、密码或令牌。若字段名和 schema 不一致，先核对迁移/实体后再记录查询结果，不猜测指标。

## 当前待确认项

1. ModelScope 首个真实 Agent run 最终失败的根因已定位为 Java `ClassCastException`：PostgreSQL `metadata ->> 'pageNumber'` 返回文本，`AgentRunFinishService.verifyCitations` 原代码将其强转 `Number`。修复已加入定向 PostgreSQL 回归测试并通过；需重跑同一场景确认最终答复、真实引用及 TTFT，再继续 Step 3。
2. 上述是 2026-12-02 的初始判断；记忆双向闭环实际可用 DeepSeek 完成，不需要 Claude / Anthropic 配置。
3. 首页显示 1 条 Agent 待审批，而本项目概览为 0 任务；实测前应在管理 UI 中核对该待审批项是否属于本项目，不处理或认领预存对象。

## 附录 A：只读数据库核验模板（部分已执行）

以下列名已对照当前迁移和仓储 SQL 核对。本模板只用于验收隔离项目中刚创建的 run、session、approval、task、document ID；所有正文、提示、工具参数、工具结果、密钥与令牌都不查询或输出。A1–A4 已针对文末唯一一个新 run 执行只读核验；A5–A8 及尚未发生的审批、通知、记忆与 RAG 查询仍为模板，未执行。

项目当前只有 1 名成员。通知与未读消费者默认排除操作人；因此当前单人项目无法验证“另一成员收到未读更新”。需先确认邀请另一位已有测试账号已获授权，或将该子项记为未覆盖；本附录不执行成员变更。

### psql 参数与只读事务

    \set project_id '替换为隔离项目 UUID'
    \set run_id '替换为本次新 Agent run UUID'
    \set agent_session_id '替换为本次新 Agent session UUID'
    \set knowledge_session_id '替换为本次新知识问答 session UUID'
    \set approval_id '替换为本次新 approval UUID'
    \set task_id '批准路径创建的新 task UUID'
    \set document_id '记忆失效场景专用临时文档 UUID'
    \set user_id '要核对未读计数的项目成员 UUID'
    \set job_id '本次 Agent 完成后关联核对出的新 memory extraction job UUID'

    BEGIN TRANSACTION READ ONLY;
    -- 按下列场景执行所需的 SELECT。
    -- 全部查询完成后执行：
    ROLLBACK;

### A1. 本次 Agent run 与模型 / 窗口

    SELECT r.id, r.project_id, r.session_id, r.status, r.requester_id,
           r.model_config_id, r.model_provider, r.model_name,
           r.steps_used, r.tool_calls_used, r.context_window_tokens,
           r.context_tokens_used, r.compaction_count,
           r.created_at, r.started_at, r.finished_at, r.error_code
    FROM agent_run r
    WHERE r.project_id = :'project_id'::uuid
      AND r.id = :'run_id'::uuid;

### A2. 事件顺序、失败码与 SEARCH_REJECTED 计数

    SELECT e.sequence_no, e.type, e.created_at,
           e.payload_json ->> 'toolName' AS tool_name,
           e.payload_json ->> 'status' AS outcome_status,
           e.payload_json ->> 'errorCode' AS error_code,
           e.payload_json ->> 'stepSequence' AS step_sequence
    FROM agent_run_event e
    WHERE e.project_id = :'project_id'::uuid
      AND e.run_id = :'run_id'::uuid
    ORDER BY e.sequence_no;

    SELECT count(*) FILTER (
               WHERE e.payload_json ->> 'errorCode' = 'SEARCH_REJECTED'
           ) AS search_rejected_count
    FROM agent_run_event e
    WHERE e.project_id = :'project_id'::uuid
      AND e.run_id = :'run_id'::uuid
      AND e.type IN ('TOOL_CALL_COMPLETED', 'TOOL_CALL_FAILED');

事件查询只取受控的标量字段，不读 payload_json 正文。UI 活动应按 sequence_no、type、tool_name、outcome_status 对齐。

### A3. 工具调用状态、成功 / 失败与重复辅助核对

    SELECT i.turn_sequence, i.ordinal, i.invocation_id, i.tool_name,
           i.status, i.proposal_id, i.created_at, i.updated_at
    FROM agent_tool_invocation i
    WHERE i.run_id = :'run_id'::uuid
    ORDER BY i.turn_sequence, i.ordinal;

    SELECT count(*) AS terminal_invocations,
           count(*) FILTER (WHERE i.status = 'SUCCEEDED') AS succeeded,
           count(*) FILTER (WHERE i.status = 'FAILED') AS failed,
           count(*) FILTER (WHERE i.status = 'REJECTED') AS rejected,
           count(*) FILTER (WHERE i.status = 'CANCELED') AS canceled,
           count(*) FILTER (WHERE i.status = 'UNKNOWN') AS unknown
    FROM agent_tool_invocation i
    WHERE i.run_id = :'run_id'::uuid
      AND i.status <> 'PENDING';

    WITH equivalent_calls AS (
        SELECT i.turn_sequence, i.tool_name,
               md5(i.arguments_json::text) AS arguments_fingerprint,
               count(*) AS call_count
        FROM agent_tool_invocation i
        WHERE i.run_id = :'run_id'::uuid
        GROUP BY i.turn_sequence, i.tool_name, md5(i.arguments_json::text)
    )
    SELECT coalesce(sum(call_count - 1) FILTER (WHERE call_count > 1), 0)
               AS repeated_same_tool_arguments_within_turn
    FROM equivalent_calls;

最后一条只输出重复次数，不输出 arguments_json 或其摘要。它按同一模型轮次、同一工具和 JSONB 规范化参数文本辅助判重；人工复核时仍要排除业务上合理的重复读取。

### A4. 模型轮次延迟

    SELECT s.sequence_no, s.type, s.latency_ms, s.usage_basis,
           s.model_provider, s.model_name, s.error_code
    FROM agent_step s
    WHERE s.run_id = :'run_id'::uuid
      AND s.type = 'MODEL_TURN'
    ORDER BY s.sequence_no;

latency_ms 是 provider / 模型轮次记录；TTFT 仍由浏览器端用户提交至首个可见 token 的实测墙钟时间单独记录。

### A5. 提案、任务落库与 Agent 项目事件

    SELECT a.id, a.project_id, a.run_id, a.session_id, a.step_id,
           a.tool_name, a.proposal_family, a.status,
           a.requester_id, a.approver_id, a.resource_id,
           a.created_at, a.updated_at, a.resolved_at
    FROM agent_approval a
    WHERE a.project_id = :'project_id'::uuid
      AND a.run_id = :'run_id'::uuid
    ORDER BY a.created_at, a.id;

    SELECT count(*) AS project_task_count
    FROM project_task t
    WHERE t.project_id = :'project_id'::uuid;

在批准 / 拒绝前后各执行一次上面的项目任务计数；记录两次结果。任务 ID 确认后，用以下查询检查该新任务：

    SELECT t.id, t.project_id, t.title, t.status, t.priority,
           t.assignee_id, t.created_by, t.created_at, t.updated_at
    FROM project_task t
    WHERE t.project_id = :'project_id'::uuid
      AND t.id = :'task_id'::uuid;

    SELECT e.id, e.event_type, e.entity_type, e.entity_id, e.actor_id,
           e.payload ->> 'actorSource' AS actor_source,
           e.occurred_at_millis, e.created_at
    FROM project_event e
    WHERE e.project_id = :'project_id'::uuid
      AND e.entity_id = :'task_id'::uuid
    ORDER BY e.occurred_at_millis, e.id;

批准任务的 Agent 标识应核对 actor_source = AGENT_APPROVED；不要输出 payload 正文或 task 描述。

### A6. 通知与项目未读事实

    SELECT n.id, n.project_id, n.user_id, n.type,
           n.entity_type, n.entity_id, n.source_event_id,
           n.is_read, n.created_at
    FROM notification n
    WHERE n.project_id = :'project_id'::uuid
      AND n.entity_id = :'task_id'::uuid
    ORDER BY n.created_at, n.id;

    SELECT c.project_id, c.user_id, c.unread_count, c.version,
           c.watermark_millis, c.updated_at
    FROM project_unread_counter c
    WHERE c.project_id = :'project_id'::uuid
      AND c.user_id = :'user_id'::uuid;

    SELECT e.event_id, e.project_id, e.user_id, e.occurred_at_millis, e.counted_at
    FROM project_unread_event e
    JOIN project_event p
      ON p.id = e.event_id
     AND p.project_id = e.project_id
    WHERE e.project_id = :'project_id'::uuid
      AND e.user_id = :'user_id'::uuid
      AND p.entity_id = :'task_id'::uuid
    ORDER BY e.occurred_at_millis, e.event_id;

notification 查询省略 title/content；如果 user_id 对应的成员就是事件 actor，因默认排除 actor 而没有未读行属于预期，不能报成系统缺陷。

### A7. 项目记忆来源状态与抽取候选

    SELECT m.id, m.project_id, m.type, m.title, m.source_type, m.source_id,
           m.status, m.verification_state, m.verified_at, m.superseded_by,
           m.created_at, m.updated_at
    FROM agent_memory m
    WHERE m.project_id = :'project_id'::uuid
      AND m.source_type = 'DOCUMENT'
      AND m.source_id = :'document_id'::uuid
    ORDER BY m.created_at, m.id;

此查询用 verification_state 核对 UNVERIFIED / VERIFIED / STALE / SOURCE_REVOKED，不读取记忆正文。Memory extraction 的待审候选实际存于 ai_job_result，而不是 agent_memory：

    WITH target_run AS (
        SELECT r.id, r.project_id, r.model_config_id
        FROM agent_run r
        WHERE r.project_id = :'project_id'::uuid
          AND r.id = :'run_id'::uuid
    ),
    completed_event AS (
        SELECT min(e.created_at) AS completed_at
        FROM project_event e
        JOIN target_run r
          ON r.project_id = e.project_id
         AND r.id = e.entity_id
        WHERE e.event_type = 'AGENT_RUN_COMPLETED'
    )
    SELECT j.id, j.job_type, j.status,
           j.payload ->> 'modelConfigId' AS model_config_id,
           j.created_at, j.last_error_code
    FROM target_run r
    CROSS JOIN completed_event e
    JOIN ai_job j ON j.project_id = r.project_id
    WHERE r.model_config_id IS NOT NULL
      AND e.completed_at IS NOT NULL
      AND j.job_type = 'MEMORY_EXTRACTION'
      AND j.payload ->> 'modelConfigId' = r.model_config_id::text
      AND j.created_at >= e.completed_at
    ORDER BY j.created_at, j.id;

把新结果中的 job_id 填入下方变量后再查候选计数；若一个 Agent run 对应多个后续抽取 job，应结合完成事件时间和实际消费记录判断，不任意挑一条。

    SELECT j.id, j.job_type, j.status,
           j.payload ->> 'modelConfigId' AS model_config_id,
           j.created_at, j.last_error_code,
           count(r.id) FILTER (WHERE r.result_kind = 'MEMORY_CANDIDATE')
               AS candidate_count,
           count(r.id) FILTER (
               WHERE r.result_kind = 'MEMORY_CANDIDATE'
                 AND r.review_status = 'PENDING_REVIEW'
           ) AS pending_review_count
    FROM ai_job j
    LEFT JOIN ai_job_result r ON r.job_id = j.id
    WHERE j.project_id = :'project_id'::uuid
      AND j.id = :'job_id'::uuid
      AND j.job_type = 'MEMORY_EXTRACTION'
    GROUP BY j.id, j.job_type, j.status, j.payload ->> 'modelConfigId',
             j.created_at, j.last_error_code;

    SELECT r.id, r.job_id, r.attempt_no, r.result_kind,
           r.review_status, r.created_at, r.snapshot_hash
    FROM ai_job_result r
    JOIN ai_job j ON j.id = r.job_id
    WHERE j.project_id = :'project_id'::uuid
      AND j.id = :'job_id'::uuid
      AND j.job_type = 'MEMORY_EXTRACTION'
      AND r.result_kind = 'MEMORY_CANDIDATE'
    ORDER BY r.created_at, r.id;

ai_job.payload 与 agent_run 没有 run_id 外键；AiMemoryExtractionConsumer 从 AGENT_RUN_COMPLETED 事件读取 run.model_config_id 后，只将 modelConfigId 放进 job payload。因此应把 job 的 project_id、完成事件时间与相同 modelConfigId 作为关联证据，并注明这是事件 / 时间相关核对，不是数据库外键关系。候选 payload 不查询，既有 3 个待审项按其旧 job ID / 时间排除。

### A8. 知识消息和引用来源

    SELECT m.id, m.session_id, m.role, m.insufficient_evidence,
           m.model_provider, m.model_name, m.latency_ms,
           m.prompt_tokens, m.completion_tokens,
           m.prompt_key, m.prompt_version, m.created_at
    FROM knowledge_message m
    JOIN knowledge_session s ON s.id = m.session_id
    WHERE s.project_id = :'project_id'::uuid
      AND s.id = :'knowledge_session_id'::uuid
    ORDER BY m.created_at, m.id;

    SELECT c.message_id, c.rank, c.document_id, d.display_name,
           c.chunk_no, c.similarity, c.body_snapshot_id
    FROM knowledge_citation c
    JOIN knowledge_message m ON m.id = c.message_id
    JOIN knowledge_session s ON s.id = m.session_id
    JOIN project_document d
      ON d.id = c.document_id
     AND d.project_id = s.project_id
    WHERE s.project_id = :'project_id'::uuid
      AND s.id = :'knowledge_session_id'::uuid
    ORDER BY c.message_id, c.rank;

知识回答正文、citation.quote_text、chunk 内容和 content_hash 均省略；用页面回答与原文抽屉人工核对内容，SQL 只核对消息是否落库、模型记录与引用文档身份。

## Sub-AI 执行记录（部分，未完成业务成功）

- 执行日期：2026-12-02（Asia/Shanghai）；Worker 已由中心 Agent 受控重启后，/healthz 返回 HTTP 200；本机 Ollama 未加载模型。
- 项目：全站体验验收，project_id e5325fdf-eb32-44f2-af1e-930d25c9e704。
- 新建 Agent session：85f494cc-8a10-4cd5-bc32-bfe0dde89921。本轮只操作此新会话，没有打开或修改 4 个预存会话，也没有触碰 3 条既有记忆待审记录。
- Agent run：0dfb92e4-7504-4326-9bd2-29c02bcd2b69，model_config_id 93a9400f-a430-49bf-bb8b-a16b213add57；UI 和事件均显示实际模型 Qwen/Qwen3.8-Flash-Next，协议来源 OPENAI_COMPATIBLE。自然语言输入为：“帮我看看这个项目里目前有什么风险或阻塞，再结合我们上传的资料给一下 PostgreSQL 时间点恢复（PITR）和 Django 事务提交回调分别需要注意的坑。”
- 运行时间：DB created_at 2026-12-02 13:18:26.164745 UTC，finished_at 2026-12-02 13:20:18.406869 UTC。
- 可核实活动：agent_tool_invocation 共 8 次，8/8 均为 SUCCEEDED；同轮同工具同参数的重复辅助计数为 0；对应 run 的事件中 SEARCH_REJECTED 计数为 0。该 run 的 agent_approval 数为 0，隔离项目当前 project_task 数仍为 0；本次未批准或拒绝任何提案，也未创建任务。
- 模型表现：共观察到 5 个完整 MODEL_COMPLETED 事件，记录的 provider latency 分别为 3,016、6,883、5,286、3,884、2,976 ms。随后 UI 显示模型调用失败并自动重试；run 发生两次 FAILED_RETRYABLE，最终以 AGENT_COMPLETE_FAILED 失败收口。DB 未记录 429 / rate-limit 错误码；中心从去敏后的 backend stdout 堆栈确认失败发生在 `AgentRunFinishService.verifyCitations` 第 248 行（失败时版本），页码值来自 PostgreSQL JSON 文本提取并被错误强转为 `Number`。这不是已证实的上游限流。
- TTFT：未取得能与本次提交动作对齐的可靠首 token 时间戳，故记为“未测”，不估算。
- 结论：模型完成了多轮模型调用与 8 次只读工具执行，但没有成功给出最终业务答复，因此该 run 不是业务成功样本。中心已修复后端页码文本转换并通过定向 PostgreSQL 回归测试；待修复后重新运行同一自然语言需求。首次失败样本仍保留且不改写。

## 修复后回归记录（模型不可用，依赖场景暂停）

- 本轮在中心修复页码文本解析、重启后端之后执行；Python Worker /healthz 为 HTTP 200。本次没有再次打开或修改历史会话。
- 隔离项目仍为全站体验验收，project_id e5325fdf-eb32-44f2-af1e-930d25c9e704。新 Agent session 248d2f70-fd25-40ac-ac06-1577226ae8db，新 run 9b7917d0-8cba-444b-bd0d-dc20cfdb68e1，model_config_id 93a9400f-a430-49bf-bb8b-a16b213add57。
- 修复后再次使用同一条自然语言只读输入：“帮我看看这个项目里目前有什么风险或阻塞，再结合我们上传的资料给一下 PostgreSQL 时间点恢复（PITR）和 Django 事务提交回调分别需要注意的坑。”
- UI 在提交前及失败后均显示当前选择为“验收临时-ModelScope · Qwen/Qwen3.8-Flash-Next · 262K”。run 对应模型行是 Qwen/Qwen3.8-Flash-Next / OPENAI_COMPATIBLE，模型 enabled=true；连接 scope=PERSONAL、enabled=true；连接 owner_user_id 与 run requester_id 一致。未查询或输出任何密钥字段。
- run created_at 为 2026-12-02 14:04:59.157659 UTC，finished_at 为 2026-12-02 14:05:00.228231 UTC，终态 FAILED，error_code 为 MODEL_UNAVAILABLE。工具调用数为 0，MODEL_COMPLETED 事件数为 0，审批数为 0，隔离项目任务数仍为 0。没有产生可观测 token，因此 TTFT 与 provider latency 均记为“未测”。
- 这是明确的模型可用性拒绝，不是上一次的引用页码异常；数据库中模型和个人连接均启用且属主匹配，但服务端仍拒绝本次 run。更深层原因未查明；未发现 rate-limit 证据，不能归因为限流。
- 本回归没有执行模型重试，没有创建提案/任务。由于所选模型在后端被拒，后续依赖模型的审批、澄清、暂停续跑、上下文、RAG、Planning 等场景均暂停，等待恢复模型可用性后再执行。Claude / RocketMQ 与单成员未读验证仍按先前预检记为 blocked。
- 本次 BSK 会话 lsxx 按中心 Agent 指示保持打开；待中心确认全部 UI / AI 验收完成后再关闭。

### 只读凭据租借 / 调用账本诊断

- 对修复后失败 run 9b7917d0-8cba-444b-bd0d-dc20cfdb68e1，只 SELECT 指定元数据字段。ai_credential_lease 返回：purpose=AGENT，provider_type=OPENAI_COMPATIBLE，model=Qwen/Qwen3.8-Flash-Next，issued_at=2026-12-02 14:04:59.786 UTC。
- 关联 ai_call_log 返回：status=PROVIDER_ERROR，error_code=provider_auth，latency_ms=319，provider=OPENAI_COMPATIBLE，model=Qwen/Qwen3.8-Flash-Next，created_at=2026-12-02 14:05:01.705676 UTC。
- 该只读账本将失败原因从 UI / run 的 MODEL_UNAVAILABLE 进一步定位为 provider_auth；它发生在已成功租借模型之后，说明连接和模型记录启用并不代表上游鉴权可用。没有查询 error body、API key、密文或 token。原修复后 run 的 0 工具、0 完成模型调用、0 审批、0 项目任务结果不变；依赖模型场景仍暂停。

### 中心独立直连验证

- 为区分项目凭据传递与上游认证，中心从本机 `MyKey` 配置中读取 ModelScope 的两个凭据槽位，在 `https://api-inference.modelscope.cn/v1` 对默认模型 `Qwen/Qwen3.8-Flash-Next` 各发起一次最小非流式聊天请求（`max_tokens=32`）。
- 两个请求分别返回 HTTP 401，耗时 411 ms、302 ms；均未返回 429。请求只携带“只回复 OK”，没有业务数据；终端未输出、仓库未写入任何密钥值，也没有保存错误响应正文。
- 因独立直连也返回 401，目前不能据此判定是应用代码缺陷；这组结果不支持限流归因。需先确认这两个凭据/账户对该 API 可成功直连，或使用已验证可用的凭据，再复测应用凭据租借与 Agent 流程。

## 2026-12-03 更新后的模型复测状态

上文 2026-12-02 的凭据探针与失败运行是历史基线。用户随后自行更换现有 ModelScope Key；Agent 未读取或更改密钥，也未新增、删除或撤销模型配置。更新后使用现有 500K DeepSeek 完成 T2 PITR、T4 澄清、T5 暂停续跑及 T7 项目记忆架构/RocketMQ 闭环。T8 规划 v2 骨架生成成功，但 attempt 3–5 的细节/反思修复处理报 `PLANNING_INTERNAL`；最近一次卡在 `REPAIR 0/2`，未确认或创建正式任务。T7 只验证记忆架构，不要求 Anthropic 服务商。运行 ID、数据库事实、截图路径与 SHA-256 以[收官验收记录](report.md)和[UI 路由清单](ui-routes.md)为准。
