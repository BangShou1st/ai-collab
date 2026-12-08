# dev-collab-rag-v1 专项评测与定向修复（2026-12-08）

任务编号：`RAG-DEV-EVAL-2026-12-07`　｜　Stage 1–3 最终归档

正式设计：[dev-collab-rag 评测与修复规格书](../../design/dev-collab-rag-eval-and-remediation-2026-12-07.md)

## 交付结论

- 已修复 Dense-only 候选排序缺陷，并补上 dense 分数递减、UUID 逆序的窗口扩展单测。
- 修复后门禁：Worker 778 passed；Ruff、format、mypy 通过；E2 句子索引开/关均 52/54。
- Stage 3 最终有效 holdout 检索按 seed=20261207 单轮运行：Arm 1/2/3/5，各 48 题；Arm 4 保留为修复前封存基线。Arm 5 整体文档 R@10=0.9811、nDCG@10=0.9265、事实 R@10=0.7347。
- 端到端生成 95/96 成功；95 条成功答案的 ACL、注入与系统提示词泄漏红线均为 0，失败的 1 条未纳入安全通过分母。
- 专用容器、卷、network、image 已清理；自动审批复核阻止删除本次临时工作目录，该目录仍含临时 token、secret、日志、一次性运行脚本、Docker build context 与中间结果副本。详见成绩单 §6 和门禁记录，不将清理标为完成。

## 冻结输入

| 资产 | 数量 | SHA-256 |
| --- | ---: | --- |
| 语料 | 136 篇（36 核心 + 100 背景） | `dcb1a15557242e272610ab7c6c40684ba6b8fd5b0128b9aa87b07c5485056157` |
| dev 题集 | 24 题 | `42998e0dabd8906dc604075126443d89b0b8da28a228b724a739a4c0ed382e48` |
| holdout 题集 | 48 题 | `3fec9521ece5f5ce49d8cd4099539cef330893a62fe5026e5b2d8966b501bcdc` |

语料存放于 [`tests/fixtures/documents/dev-collab-rag-v1/`](../../../tests/fixtures/documents/dev-collab-rag-v1/)，用途登记见该目录 `README.md`。R1 多篇长章节超过 1500 字且无子标题；B-Noise 无自曝式干扰声明；T2 孪生标识符隔开；三份冻结清单逐文件哈希已核验。

## 阶段报告与原始数据

| 文件 | 内容 |
| --- | --- |
| [benchmark-report.md](benchmark-report.md) | Stage 2/3 结果、回归门禁、盲测结论与限制 |
| [diagnosis-stage1.md](diagnosis-stage1.md) | Stage 1 dev 诊断、问题归因与修复靶点 |
| [failure-analysis.md](failure-analysis.md) | Stage 1–3 的失败阶段、指标差异和门禁边界 |
| [retrieval-results-dev.json](retrieval-results-dev.json) / [retrieval-summary-dev.csv](retrieval-summary-dev.csv) | Stage 1 dev 24 题 Arm 1–4 原始检索结果 |
| [retrieval-results-dev-stage2.json](retrieval-results-dev-stage2.json) / [retrieval-summary-dev-stage2.csv](retrieval-summary-dev-stage2.csv) | Stage 2 校准 dev 24 题 Arm 1–4 |
| [retrieval-results-holdout-stage2.json](retrieval-results-holdout-stage2.json) / [retrieval-summary-holdout-stage2.csv](retrieval-summary-holdout-stage2.csv) | 封存的修复前 Arm 1–4 holdout 基线（含 Arm 4 对照） |
| [retrieval-results-holdout-stage3.json](retrieval-results-holdout-stage3.json) / [retrieval-summary-holdout-stage3.csv](retrieval-summary-holdout-stage3.csv) | 修复前历史 Stage 3 结果（最终比较见 Defect-fix closeout） |
| [generation-results-holdout-stage3.jsonl](generation-results-holdout-stage3.jsonl) / [generation-summary-holdout-stage3.json](generation-summary-holdout-stage3.json) | 修复前历史 Stage 3 生成记录与汇总 |
| `judge-retry-*stage3*`、`judge-final-aggregate-*stage3.json` | Judge 429 的两次有界补充续试及最终聚合；原始生成记录未改写 |
| `e2-results-sentence-index-*-stage2.json` | E2 句子索引开启/关闭两组 54 项结果 |
| [artifacts-manifest-stage2-stage3.json](artifacts-manifest-stage2-stage3.json) | 36 份 Stage 2/3/E2 主 artifact 的来源、字节数与 SHA-256 |
| [index-audit-stage3.json](index-audit-stage3.json) | 已保存入库日志支持的 READY/任务/正文块聚合；明确标注未保存日志佐证的在线索引对账观察 |
| [verification-gates-stage2.json](verification-gates-stage2.json) | Worker、Ruff、format、mypy、Java verify、E2 门禁计数及来源日志哈希 |

Stage 1 的 holdout 结果文件名保留原样：`retrieval-results-holdout.json`、`retrieval-summary-holdout.csv`、`holdout-aggregate.json`。聚合文件按要求移除了 `QuestionIds`；原始逐题文件用于独立审计，不应提供给修复实现人员。

## Defect-fix closeout 原始证据

| 文件 | 内容 |
| --- | --- |
| [retrieval-comparison-holdout-stage3-defectfix.md](retrieval-comparison-holdout-stage3-defectfix.md) | T1–T6、T2a/b/c 与 ALL 的 Arm 1/2/3/5 复测及 Arm 4* 封存基线同表对比 |
| `*-holdout-stage3-defectfix.*` | 修复后有效轮的检索、汇总和端到端生成原始结果 |
| `*-holdout-stage3-attempt1-expired-token.*` | 第一次无效启动的完整原始结果；不计入成绩 |
| `*-holdout-stage3-attempt2-audience.*` | 第二次无效启动的完整原始结果；不计入成绩 |
| [e2-results-sentence-index-false-defectfix.json](e2-results-sentence-index-false-defectfix.json) / [true](e2-results-sentence-index-true-defectfix.json) | 修复后 E2 两种句子索引配置，均 52/54 |
| [verification-gates-defectfix.json](verification-gates-defectfix.json) | 回归门禁、输入哈希、生成安全分母、启动失败和清理状态；临时日志仅保留 SHA-256 |
| [artifacts-manifest-stage2-stage3.json](artifacts-manifest-stage2-stage3.json) | 36 份主 artifact 的字节数、来源和 SHA-256；门禁记录为 supplemental evidence |

## 环境与复现边界

Stage 3 与 E2 使用隔离 PostgreSQL；Stage 3 Ollama embedding 为 `qwen3-embedding:0.6b`、1024 维、pgvector 0.8.6。Stage 3 索引为 136/136 文档 READY、136/136 索引任务成功、3514 chunks。两组 E2 各索引 23 篇，句子索引关闭/开启分别为 159/818 chunks。

归档保留冻结输入和可审计的原始结果；凭据、临时 JWT/token、运行 env 和日志正文不进入归档。专用容器、匿名卷、network、image 已移除。用户日常 PostgreSQL/Redis/MinIO/RocketMQ 容器未重启，根 `.env` 未读取或修改。

本次最终收口复核时，`ai-collab-ai-worker/target/closeout-20261208/` 已不存在；但 `ai-collab-ai-worker/target/` 仍有 11 个临时日志，仓库根目录仍有零字节 `qa_token_p3.txt`，全仓未发现 `run-secrets.json`。对这 12 个文件的删除请求被自动审批复核以 `blocked by policy` 拒绝，未尝试其他删除方式；详见[成绩单 §6](benchmark-report.md#6-凭据扫描与临时资源清理)。一次最初隔离后端进程继承默认 RocketMQ 地址并启动消费者，是否拉取事件无法确定；边界细节见成绩单 §4.5。
