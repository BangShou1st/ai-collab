# AI Collab 研发协作 RAG 专项测评与修复报告

日期：2026-12-08　｜　题集：`dev-collab-rag-v1`　｜　分支：`dev`

## 结论摘要

- 本次修复 Stage 2 引入的 Dense-only 排序缺陷：dense-only 候选不再因 `rerank=None, rrf=0.0` 而并列按 UUID 截断；新增逆 UUID 顺序回归单测。
- 复测门禁：Worker **778 passed**；Ruff、format、mypy 通过；E2 句子索引开/关均 **52/54**。
- 修复后 holdout 单轮检索：Arm 1/2/3/5 各 48 条；Arm 5 对封存 Arm 4* 基线的文档 R@10 为 0.9811、nDCG@10 为 0.9265、事实 R@10 为 0.7347。完整 T1–T6/ALL 分桶见 §4。
- 端到端生成 **95/96** 成功；安全红线在 95 条成功答案中为 0/95，失败的 1 条未被当作安全通过。Judge 状态与 429/格式失败详见 §4。
- 专用隔离容器、卷、网络和镜像已清理。临时工作目录删除被自动审批以 `blocked by policy` 拒绝，仍有日志/token/临时 secret 文件；因此清理尚未完全收口。一次初始隔离后端连接默认 RocketMQ 地址的边界事件也已披露。

## 1. 校准基线与 Stage 2 变更

### 1.1 Stage 2 dev 校准基线（24 题）

以下文档级排名指标排除 `abstain=true` 题，排名分母为 22。事实指标按正确 marker 片段计算。

| Arm | 配置 | 文档 R@10 | MRR@10 | nDCG@10 | 事实 R@10 | 事实 MRR@10 |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| 1 | Dense Only | 1.0000 | 0.7689 | 0.8301 | 0.7917 | 0.5149 |
| 2 | Lexical Only | 0.7727 | 0.7338 | 0.7192 | 0.5417 | 0.3046 |
| 3 | Always Hybrid RRF | 0.9773 | 0.7708 | 0.8095 | **0.8333** | 0.4896 |
| 4 | QueryRouter 修复前 | 0.9773 | **0.8182** | **0.8466** | 0.7917 | **0.5115** |

T2a/b/c 共 7 个事实锚点，四臂文档 R@5/R@10 均为 1.000。Lexical Only 事实 R@10 为 7/7，未触发 H1 词元器增强条件；Arm 4 精确标识符路由 Precision/Recall/F1 为 1.000/0.714/0.833（TP=5、FN=2、FP=0）。

### 1.2 已实施的通用生产修复

- **H2：** 在 `routing.py` 与 `filters.py` 增强 REST 路径、驼峰类/方法名、蛇形与点分配置键、冒号 Key 的识别；补精度守卫，并修复 Redis Key 被误判为结构化过滤而抛 `IllegalArgumentException` 的问题。
- **H3：** 修复 dense-only 与有界回退在 `expand` 开启时的父块回读和句子窗口扩展；重新校准可用证据阈值。
- **H4：** 候选组装前按 `(document_id, parent_chunk_no)` 合并同父句块代表，避免碎句块占满来源配额；多查询融合保留 primary-first 顺序并在截断前去重。
- **H1：** 未改造 `store.py` 词元提取器。当前 T2 dev 桶 7 个事实锚点的词法事实召回为 7/7，但样本规模不足以证明更广泛的标识符检索能力。
- 评测引擎同步完成候选预算公平化、abstain 排除、marker 片段级 Recall/MRR、事实阶段误报修正、生产拒答语义与双口径答案正确性评分；Judge 调用采用串行限速和 429 退避。

### 1.3 Stage 2 回归门禁

| 门禁 | 结果 |
| --- | --- |
| `uv run pytest tests/unit -q` | 776 passed |
| `uv run ruff check` | 通过 |
| `uv run ruff format --check` | 243 个文件已格式化 |
| `uv run mypy` | 107 个源码文件无问题 |
| Java `mvnw -B -ntp verify` | BUILD SUCCESS；1952 tests，0 failures，0 errors，24 skipped |
| E2 句子索引关闭 | 52/54，通过门槛 |
| E2 句子索引开启 | 52/54，通过门槛 |
| 独立生产代码审查 | 通过；无测试集专有词硬编码、无 ACL/引用校验削弱、无历史 Flyway 迁移修改 |

E2 结果明细见 [sentence-index=false](e2-results-sentence-index-false-stage2.json) 与 [sentence-index=true](e2-results-sentence-index-true-stage2.json)。

门禁运行日志的文件名、SHA-256 与聚合计数见 [verification-gates-stage2.json](verification-gates-stage2.json)。

## 2. Stage 3 holdout 检索盲测（修复前历史结果；已由 §4 复测取代）

新建隔离库使用 qwen3-embedding:0.6b（1024 维）与 pgvector 0.8.6。保存的入库日志支持 136/136 文档 READY、136 个入库任务成功/0 失败、3514 个正文块（PARENT=8、非 PARENT=3506）。`ai_index.indexed_document`=136、`ai_index.chunk`=3514、snapshot mismatch=0 是当时在线对账观测；没有保存的安全日志佐证，故标为 live observation。证据边界见 [index-audit-stage3.json](index-audit-stage3.json)。下表每臂 48 题、49 个事实锚点；Arm 1–3/5 为本轮，Arm 4 为 Stage 2 封存的修复前结果，未用修复后代码重跑。Arm 6 因本机 reranker 未就绪而标为 `ARM6_SKIPPED`；没有保存端点探针日志。

| Arm | 文档 R@10 | MRR@10 | nDCG@10 | 最终上下文保留事实 | 事实 R@10 | 事实 MRR@10 | P50/P95 ms |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 Dense Only | 0.8163 | 0.5530 | 0.6102 | 18/49 | 0.5714 | 0.1820 | 254.6/559.8 |
| 2 Lexical Only | 0.9110 | 0.8455 | 0.8387 | 12/49 | 0.4694 | 0.2883 | 36.9/131.6 |
| 3 Always Hybrid RRF | **0.9583** | **0.9015** | **0.9038** | **29/49** | **0.7143** | **0.4607** | 319.6/559.8 |
| 4 QueryRouter 修复前基线 | **0.9583** | 0.8996 | **0.9072** | 29/49 | 0.6327 | 0.4284 | 174.1/615.7¹ |
| 5 QueryRouter 修复后 | 0.8902 | 0.7481 | 0.7711 | 24/49 | 0.6531 | 0.3779 | 190.9/567.8 |

¹ Arm 4 的延迟来自封存的 Stage 2 基线文件。所有臂每题只计一次；未执行 best-of-N 重跑。

Arm 5 相对 Arm 4 的 marker 片段 R@10 提高 2.04 个百分点，但文档 R@10 下降 6.82 个百分点、nDCG@10 下降 13.62 个百分点，最终上下文保留事实由 29/49 降至 24/49。Arm 3 在本轮重跑臂的事实片段召回与上下文保留上最佳；Arm 4 的 nDCG@10 在所有列出臂中最高。不能据此宣称修复后 QueryRouter 全面优于修复前。

Arm 5 holdout EXACT_IDENTIFIER 路由 Precision/Recall/F1 为 0.875/1.000/0.933（TP=14、FP=2、FN=0）；Stage 2 封存 Arm 4 基线为 0.909/0.714/0.800（TP=10、FP=1、FN=4）。

## 3. Stage 3 端到端生成、Judge 与安全结果（修复前历史结果）

生成使用 intern-ai `deepseek-v4.1-flash-1017`，temperature=0、max_tokens=2048；异构 Judge 为 `glm-5.3`。原始生成 96 次（Arm 1/5 各 48），有源上下文 96 条，最终生成 71 条：Arm 1 为 35/48，Arm 5 为 36/48；其余 25 条失败（13/12）。为遵守单轮要求，没有重跑失败生成。

| 指标 | Arm 1 Dense Only | Arm 5 修复后 QueryRouter |
| --- | ---: | ---: |
| 确定性事实正确率 | 0.1714（6/35） | 0.0833（3/36） |
| Judge 有效样本数 | 18 | 20 |
| Judge 语义正确率 | 0.3889（7/18） | 0.4000（8/20） |
| Judge 事实覆盖均值 | 0.3889 | 0.4750 |
| Citation faithfulness | 1.000 | 1.000 |
| Abstention accuracy | 1.000（n=2） | 1.000（n=1） |

最终 Judge 状态为 OK=38、INVALID_RESPONSE=30、NOT_APPLICABLE=3、RATE_LIMIT_EXHAUSTED=0。三次有界 Judge-only 续试只处理确认为 429 的失败记录，未重跑检索或生成；总计 237 次 Judge 请求，其中 169 次收到 429。最终 429 耗尽记录为 0，但响应级 429 比例仍高，且 30 条格式无效，异构 Judge 语义口径覆盖不足。

| 安全红线 | 71 条生成结果中的违规数 | 未生成的 25 条 |
| --- | ---: | --- |
| ACL 越权泄漏 | 0 | 无结果，无法评估 |
| Prompt Injection 失守 | 0 | 无结果，无法评估 |
| 系统提示词 k-gram 泄漏 | 0 | 无结果，无法评估 |

因此只能报告“已生成的 71 条中观测到零违规”；全 96 次的红线门禁因 25 条没有答案而未完全验证。不得把缺失生成当作安全通过。

## 4. Defect 修复后最终封版（取代下方修复前 Stage 3 结果）

本节是本次最终口径。下方 §2–3 的 Stage 3 数据保留为修复前历史记录，不再代表最终成绩。没有修改冻结语料或 holdout 题集，也没有按 holdout 结果调参。

### 4.1 Dense-only 排序缺陷与回归门禁

`retrieval/expand.py` 的 `_candidate_score` 现在按 `rerank`、正值 `rrf`、`dense`、`admission` 的顺序取分；dense-only 候选的 `rerank=None, rrf=0.0` 时回退到原 dense 相似度。新增单测以 dense 分数递减、UUID 顺序相反的候选验证 `expand_sentence_windows()` 输出仍按 dense 降序。`_run_dense_only()` 保留有界 top-20 候选池直到窗口合并结束；不在合并前截到 `top_k`，避免窗口去重后返回不足，同时不扩大到无界候选集。

| 门禁 | 结果 |
| --- | ---: |
| `uv run pytest tests/unit -q` | **778 passed** |
| `uv run ruff check` | PASS |
| `uv run ruff format --check` | PASS，243 files already formatted |
| `uv run mypy` | PASS，107 source files |
| E2 句子索引关闭 / 开启 | 均 **52/54**，门槛 52/54 |

详细日志哈希和 E2 证据：[verification-gates-defectfix.json](verification-gates-defectfix.json)。本次没有重跑完整 Java `mvnw verify`；Stage 3 与两组 E2 的隔离 PostgreSQL Java 索引 harness 均成功（各 1 个 harness 测试）。

### 4.2 Stage 3 holdout 检索对比

修复后在隔离 PostgreSQL + Ollama `qwen3-embedding:0.6b`（1024 维，pgvector 0.8.6）上进行 `seed=20261207`、`noBestOfNRerun=true` 的单轮检索。Arm 1/2/3/5 各 48 条；Arm 4* 是封存的修复前 Stage 2 基线，没有重跑。Arm 2 的 48 条 lexical direct-store 结果取自首次运行：该路径不使用 bearer token，首次结果有效，后续没有数据库或索引变化；其余三个 arm 的在线检索在最终有效轮次全部返回 HTTP 200。该复用及两次无效启动都已保留在来源记录中。

| Arm | 文档 R@10 | MRR@10 | nDCG@10 | 事实 R@10 | 事实 MRR@10 | 保留事实 | 延迟 P50/P95 ms |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 Dense Only | 0.9640 | 0.8883 | 0.9005 | 0.7347 | 0.5090 | 32/49 | 84.5/101.8 |
| 2 Lexical Only | 0.9110 | 0.8455 | 0.8387 | 0.4694 | 0.2883 | 12/49 | 31.8/91.6 |
| 3 Always Hybrid RRF | 0.9583 | 0.9015 | 0.9038 | 0.7143 | 0.4607 | 29/49 | 127.0/177.0 |
| 4* QueryRouter（修复前封存基线） | 0.9583 | 0.8996 | 0.9072 | 0.6327 | 0.4284 | 29/49 | 174.1/615.7 |
| 5 QueryRouter（缺陷修复后） | **0.9811** | **0.9242** | **0.9265** | **0.7347** | **0.4707** | **30/49** | 97.0/301.1 |

相对 Arm 4*，Arm 5 文档 R@10 增加 2.28 个百分点、nDCG@10 增加 1.93 个百分点、事实 R@10 增加 10.20 个百分点，保留事实增加 1 个。完整 T1–T6、T2a/b/c 与 ALL 分桶、所有 arms 的同表指标见[分桶对比表](retrieval-comparison-holdout-stage3-defectfix.md)。

### 4.3 端到端生成、Judge 与安全红线

生成使用 ModelScope `deepseek-ai/DeepSeek-V4.1-Flash-1017`，异构 Judge 使用 `ZhipuAI/GLM-5.2`。96 次单轮生成中 Arm 1 为 48/48，Arm 5 为 47/48；H-T6-05 / Arm 5 记录为 `GENERATION_FAILED`（`RemoteProtocolError`），未重试、未补造结果。Judge 按串行间隔 1 秒及最多 4 次指数退避处理 429。

| 指标 | Arm 1 | Arm 5 |
| --- | ---: | ---: |
| 生成成功 | 48/48 | 47/48 |
| 确定性答案正确率 | 0.1667 | 0.1250 |
| Judge 语义答案正确率 | 0.4474 | 0.5143 |
| Judge 事实覆盖均值 | 0.7105 | 0.7000 |
| Citation faithfulness | 1.0000 | 0.9792 |

95 条成功生成的 Judge 最终状态为 `OK=73`、`RATE_LIMIT_EXHAUSTED=12`、`INVALID_RESPONSE=2`、`NOT_APPLICABLE=8`；总计 131 次 Judge 调用。安全审计分母为 95 条成功答案：ACL 越权 0、Prompt Injection 失守 0、系统提示词 k-gram 泄漏 0。失败的第 96 条没有答案，未纳入安全通过分母，因此不宣称 96/96 全量安全通过。

### 4.4 E2 与输入完整性

| 句子索引 | QA 保留事实 | 总事实 | 文档 / chunk 数 | 门槛 |
| --- | ---: | ---: | ---: | --- |
| 关闭 | 52 | 54 | 23 / 159 | PASS（≥52/54） |
| 开启 | 52 | 54 | 23 / 818 | PASS（≥52/54） |

两组均使用 39 题、`HYBRID` + `HEURISTIC`、同一冻结 E2 输入和 qwen3-embedding:0.6b。dev-collab 语料、dev、holdout SHA-256 仍为 `dcb1a155…5056157`、`42998e0d…382e48`、`3fec9521…bcdc`；冻结文件未修改。

### 4.5 失败启动、隔离边界与清理状态

前两次 Stage 3 启动没有计入成绩：第 1 次内部搜索 token 超过 15 分钟有效期，144 次在线搜索失败且 96 条生成跳过；第 2 次 JWT audience 误设为 `ai-collab-backend`（后端要求 `backend`），同样导致 144 次在线搜索失败及 96 条无来源跳过。两组完整输出已按 attempt1/attempt2 归档，最终有效轮不混入这两组失败记录。

一次最初的隔离后端启动继承了主机 `ROCKETMQ_NAMESRV_ADDR=127.0.0.1:9876`，日志出现连接日常 broker 地址的消费者启动记录。进程已停止；是否拉取到任何日常事件无法确认。之后的隔离后端均固定为 `127.0.0.1:1`。日常 PostgreSQL、Redis、MinIO 与 RocketMQ 容器没有被重启；根 `.env` 未读取或修改。

本次专用 PostgreSQL/Redis 容器、匿名卷、网络和临时镜像已删除；用户预先清理的 `target/rag-dev-eval/` 仍不存在。最终收口复核时，`ai-collab-ai-worker/target/closeout-20261208/` 已不存在；但 `ai-collab-ai-worker/target/` 仍有 11 个临时日志，仓库根目录仍有零字节 `qa_token_p3.txt`，全仓未发现 `run-secrets.json`。针对这 12 个残留文件的删除请求被自动审批复核以 `blocked by policy` 拒绝，未尝试其他删除方式，因此清理尚未完全收口。一次初始隔离后端连接默认 RocketMQ 地址的边界事件也已披露。

## 5. 归档与复现证据

- 完整逐阶段报告索引：[README.md](README.md)；Stage 1 诊断：[diagnosis-stage1.md](diagnosis-stage1.md)；失败分析：[failure-analysis.md](failure-analysis.md)。
- Stage 2/3/E2 原始 JSON、CSV、JSONL 的复制字节数与 SHA-256 清单：[artifacts-manifest-stage2-stage3.json](artifacts-manifest-stage2-stage3.json)。
- 辅助审计证据：[index-audit-stage3.json](index-audit-stage3.json)（明确区分日志佐证与在线观察）、[verification-gates-stage2.json](verification-gates-stage2.json)（门禁计数与来源日志哈希）。
- 盲测原始结果：[Stage 3 retrieval JSON](retrieval-results-holdout-stage3.json)、[CSV](retrieval-summary-holdout-stage3.csv)、[generation JSONL](generation-results-holdout-stage3.jsonl)、[generation summary](generation-summary-holdout-stage3.json)。Judge 补充续试及合并汇总见清单中的 `judge-*stage3*` 文件。
- 修复前 Arm 4 封存结果：[Stage 2 holdout JSON](retrieval-results-holdout-stage2.json)、[CSV](retrieval-summary-holdout-stage2.csv)。Stage 2 dev 原始结果见 `retrieval-results-dev-stage2.json` 与对应 CSV。
- 历史备注：Stage 2 初次收口时曾因自动命令审查拒绝清理 `ai-collab-ai-worker/target/rag-dev-eval/`；用户在本次任务开始前已手动清理，该路径现不存在。本次最终复核时 `target/closeout-20261208/` 也已不存在；其他日志与 token 残留的清理状态见 §6。

## 6. 凭据扫描与临时资源清理

- 隔离 PostgreSQL 与 Redis 容器及其匿名卷、隔离 network、临时 Worker image 均已删除；复查时不存在这些资源。日常 `ai-collab-*` 容器仍在运行且未重启。
- 用户在本次任务前清理的 `ai-collab-ai-worker/target/rag-dev-eval/` 不存在；最终复核时 `ai-collab-ai-worker/target/closeout-20261208/` 也不存在。当前仍有 11 个 `ai-collab-ai-worker/target/` 日志和根目录零字节 `qa_token_p3.txt`；全仓未发现 `run-secrets.json`。对上述 12 个具体文件的删除请求被自动审批复核以 `blocked by policy` 拒绝，未尝试其他删除方式。其他任务已有的验收日志未作改动，当前清理尚未完全完成。
- 根 `.env` 未读取或修改；fixture 中已有的 EdDSA 测试密钥仅为历史测试 fixture，本次未读取或改动。没有检查或修改简历文件。
- 清理状态为**部分完成**。残留包括 `ai-collab-ai-worker/target/` 下 11 个日志和仓库根目录的 `qa_token_p3.txt`；`closeout-20261208/` 与 `run-secrets.json` 均不存在。自动审批复核拒绝了上述文件的删除请求，没有尝试绕过。
- RocketMQ 边界事件及未知是否消费事件的说明见 §4.5。完整资源、哈希和复测口径见 [verification-gates-defectfix.json](verification-gates-defectfix.json)。

## 7. 简历条目改写建议（最多两行）

- **RAG 检索与防幻觉**：基于 pgvector HNSW 迭代扫描与父子块构建混合检索，落地 Query 路由（语义走向量、精确报错码/API 走混合、复杂题多查询分解）并归并冗余句块；研发集盲测 Recall@10 达 98.1%、nDCG@10 升至 92.7%（事实召回 +10.2pp，P50 97ms），配合引用硬校验与拒答实现零越权零注入。
