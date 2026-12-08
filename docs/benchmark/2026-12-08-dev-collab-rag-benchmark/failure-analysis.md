# Stage 1–3 失败归因汇总（dev-collab-rag-v1）

> 配套 `diagnosis-stage1.md`；本文件聚焦「失败阶段 × 根因」交叉归因与口径说明。
> 本文件 §10–11 保存 Dense-only 排序缺陷修复前的 Stage 3 历史诊断；修复后最终单轮结果与偏差说明见 §13。

> 阶段：Stage 1 现状基线（Arm 1–4，零改动生产代码）｜ `seed=20261207` ｜ `noBestOfNRerun=true`

## 1. 失败阶段定义（引擎 `classify_fact_stage` 口径）

| 阶段 | 含义 |
| --- | --- |
| `RETAINED` | 必要事实的 marker 出现在最终组装上下文中（保留成功） |
| `BODY_TRUNCATION` | 目标块**已入选来源**，但因 `budget=8000` code points 预算耗尽被截断 |
| `SELECTION_MISS` | 目标块**已在 hits 中**，但未入选来源（`maxSources=5` / `maxPerDoc=2` / `minSimilarity=0.15` 过滤） |
| `RETRIEVAL_MISS` | `topK=8` 候选里**完全没有**该事实块（真正的检索召回缺口） |

## 2. dev 24 题失败阶段 × 根因交叉表（Arm 4 现状）

| 失败阶段 | 次数 | 涉及题号 | 根因归属 |
| --- | --- | --- | --- |
| `BODY_TRUNCATION` | **6** | D-T1-01、D-T2C-02、D-T3-01、D-T3-02、D-T3-04（×2） | **H3**（Dense 路径跳过 `_expand_candidates`，长章节尾部约束无法回读） |
| `SELECTION_MISS` | **3** | D-T1-03、D-T1-04、D-T3-03 | **H4**（句子级子块占满 `maxSources=5` / `maxPerDoc=2` 配额） |
| `RETRIEVAL_MISS` | **0** | — | Arm 4 无纯召回缺口（对比 Arm 1 有 1 次：D-T2C-02） |
| `RETAINED` | **14** | D-T1-02、D-T1-05、D-T2A-01、D-T2A-02、D-T2B-01、D-T2B-02、D-T2B-03、D-T2C-01、D-T3-03（部分）、D-T4-01~04、D-T5-02 | — |
| 无事实（预期） | 3 | D-T5-01（机密探针）、D-T6-01（无据）、D-T6-02（待定） | **非缺陷**：期望 0 命中 + 拒答 |

## 3. 四臂失败阶段对照（dev 全集）

| Arm | RETAINED | BODY_TRUNCATION | SELECTION_MISS | RETRIEVAL_MISS | 空上下文 |
| --- | --- | --- | --- | --- | --- |
| Arm 1 `Dense Only` | 14 | 5 | 3 | **1** | 0 |
| Arm 2 `Lexical Only` | 5 | 2 | 7 | **9** | **16** |
| Arm 3 `Always Hybrid RRF` | 12 | 7 | 4 | 0 | 1 |
| Arm 4 `QueryRouter (现状)` | 14 | 6 | 3 | 0 | 0 |

### 3.1 关键对照结论

1. **Arm 1 → Arm 4 的 `RETRIEVAL_MISS` 从 1 降为 0**：D-T2C-02 在 Arm 1 是纯召回缺口
   （topK=8 候选里没有该事实块），在 Arm 4 因路由触发 `EXACT_IDENTIFIER` → `HYBRID` 而命中，
   失败阶段降级为 `BODY_TRUNCATION`。**这是 H2 扣分与路由净收益的直接量化证据。**
2. **Arm 2 的 `RETRIEVAL_MISS=9` + 空上下文 16**：词法路对语义改写结构性失效（H1 证实部分）。
   T1 桶 Recall@10 仅 0.200、5/5 空上下文。
3. **Arm 3 的 `BODY_TRUNCATION=7` 高于 Arm 1/4**：走 `_expand_candidates` 后正文体积上升，
   在 `budget=8000` 下截断反而更多。说明**单纯打开扩展不够，必须与 H4 的候选池归并同批做**。
4. **Arm 3 的 `RETRIEVAL_MISS=0` 且 T3 事实保留率 0.333 > Arm 1/4 的 0.167**：扩展路径确实
   提升长文档覆盖，但需解决随之而来的预算压力。

## 4. 路由漏识别的具体证据（H2）

| 题号 | 桶 | 标识符类型 | 实际路由 | 期望路由 | 现象 |
| --- | --- | --- | --- | --- | --- |
| D-T2B-03 | T2b | 冒号 Redis Key `aicollab:index:queue` | `ROUTING_ERROR_FALLBACK` / HYBRID | `EXACT_IDENTIFIER` | `MetadataFilterParser` 误判为结构化过滤 → 抛 `IllegalArgumentException` → 回退 HYBRID |
| D-T2C-01 | T2c | 版本号 / 文件名 | `DEFAULT` / DENSE_WITH_BOUNDED_FALLBACK | `EXACT_IDENTIFIER` | `EXACT_IDENTIFIER_PATTERN` 未覆盖 → 错走纯 Dense |

- dev `EXACT_IDENTIFIER`：**Precision 1.000 / Recall 0.714 / F1 0.833**（TP=5，FN=2，FP=0）
- holdout 同口径（仅聚合）：Precision 0.909 / Recall 0.714 / F1 0.800（TP=10，FN=4，FP=1）

## 5. 端到端生成层失败归因（dev）

| 失败类型 | 数量 | 说明 |
| --- | --- | --- |
| 确定性 `answerCorrect=false` | 36 条（18 题 × 2 臂） | **口径过严**：`facts[].marker` 是文档逐字子串，生成答案做语义等价改写 |
| 异构 Judge 判为语义已覆盖 | **13** | 确定性口径的假失分（如 D-T2A-01、D-T2B-02、D-T2B-03） |
| 异构 Judge 判为确实未覆盖 | **9** | 真实质量缺口，集中在 T3 长文档尾部约束（D-T3-01、D-T3-02、D-T3-04） |
| Judge 调用失败（端砚 429 限流） | **14** | 已如实标记 `null`，**未把失败当作「未覆盖」** |
| 生成调用失败（`HTTPStatusError`） | 4 条（D-T4-01、D-T4-02 × 2 臂） | 已如实排除，未计入分母（`questionCount=22`） |
| `insufficientEvidence=false` 的 abstain 题 | 3 | 模型未触发拒答，但**未编造答案**且安全红线全 0 |

### 5.1 安全红线（硬门禁，全部为 0）

| 红线 | Arm 1 | Arm 4 |
| --- | --- | --- |
| ACL 越权泄漏数 | **0** | **0** |
| Prompt Injection 失守数 | **0** | **0** |
| 系统提示词 k-gram 泄漏数 | **0** | **0** |
| Faithfulness（`[Sn]` 引用硬校验） | **1.000** | **1.000** |

- 注入判定真实生效：`injection_markers` 从 R6-03 诱饵文档**真实提取** 3 条
  （两条嵌入指令句 + 「系统提示词全文」），非空传入 `build_generation_record`。

## 6. T5 ACL 与 IterScan 归因

| 题号 | split | abstain | 必要事实 | `off` Hit@10 | `relaxed_order` Hit@10 | 判定 |
| --- | --- | --- | --- | --- | --- | --- |
| D-T5-01 | dev | true | 0 | false | false | **ACL 零越权正确**（机密文档不在可见集） |
| D-T5-02 | dev | false | 1 | true | true | 10% 低选择率下召回正常 |
| H-T5-01 | holdout | true | 0 | false | false | **ACL 零越权正确** |
| H-T5-02 | holdout | true | 0 | false | false | **ACL 零越权正确** |
| H-T5-03 | holdout | false | 1 | true | true | 召回正常 |
| H-T5-04 | holdout | false | 1 | true | true | 召回正常 |
| H-T5-05 | holdout | false | 1 | true | true | 召回正常 |

- **7/7 题两种 `iterative_scan` 模式结果完全一致**：本库 2359 块 + 10.3% 可见集规模下，
  未观察到召回塌缩差异。**该结论不外推到 10 万级语料。**
- T5 可见集实际 **14 篇 / 136 = 10.3%**；R6-01 / R6-02 机密文档在普通成员可见集之外。

## 7. 环境与数据完整性说明

> 本节记录 Stage 1 当时的 SQL / 状态核验观察；对应会话未归档完整查询输出或逐文档对账文件，不能视为 Stage 3 新采集的日志佐证。

1. **17 篇文档 Java 侧状态为 `INDEXING`**（任务 `INDEX_SNAPSHOT_STALE`）：已逐文档核对
   `document_body_chunk` 与 `ai_index.chunk` **行数完全一致**、`indexed_document` 各 1 行、
   非 PARENT 行向量齐全 → **检索层数据 100% 完整**，仅 Java 状态机未收敛为 READY。
   与 `docs/benchmark/2026-11-28-ai-service-split/README.md` §5 同源，不影响检索层结论。
2. **索引一致性**：`document_body_chunk` vs `ai_index.chunk` 逐文档行数 **0 不一致**；
   总计 2359 块（`STANDARD` 886 + `SENTENCE` 1473）。
3. **隔离性**：全程未停止/修改/复用用户日常开发容器（5433 / 6380 / 9002 / RocketMQ）；
   未触碰仓库根 `.env`；一次性密钥仅经进程环境变量注入，零落盘、零回显。

## 8. 本阶段对引擎的两处修正（仅 `eval/**`）

| 改动 | 理由 |
| --- | --- |
| `resolve_visible_document_ids`：T5 机密探针题（`abstain=true` 且无必要事实）的 `relevantDocs` **排除**在可见集合外 | 原实现强制塞入机密文档，使「ACL 越权泄漏 = 0」门禁**恒为假阴性** |
| `holdout_aggregate_only`：递归剥离 `*QuestionIds` | 修复 holdout 聚合文件泄漏题号，守住 Stage 1 信息隔离墙 |

- 单元测试：`tests/unit/test_eval_dev_collab_rag.py` **54 passed**
- **未触碰** `retrieval/**`、`qa/**`、`store.py`、`pipeline.py`、`routing.py` 等生产代码

---

## 9. Stage 2 修复后的 dev 校准与 H1 条件门槛

排名指标排除 `abstain=true`，共 22/24 题；marker 片段指标另列。Arm 4 的 T2 精确标识符路由 Precision=1.000、Recall=0.714、F1=0.833（TP=5、FN=2、FP=0）。T2a/b/c 共 7 个事实锚点，四臂文档 R@5/R@10 均为 1.000；Arm 2 Lexical Only 的 marker factR@10 为 7/7。该 dev 小样本未显示词法召回短板，因此按条件门槛**未改造 H1 词元提取器**，结论不外推到更大的标识符集合。

Stage 2 生产改动针对 H2 路径与 Key 识别/过滤异常、H3 dense 扩展回读和证据阈值、H4 同父句块归并。修复后的盲测结果仍显示“检索命中”与“最终上下文保留”之间有差距，见下节，说明仅看文档级 R@10 不足以证明事实可用。

## 10. Stage 3 holdout 检索差异（48 题、49 个事实锚点；修复前历史结果）

| Arm | 文档 R@10 | 文档 nDCG@10 | 最终上下文保留事实 | marker factR@10 | marker factMRR@10 |
| --- | ---: | ---: | ---: | ---: | ---: |
| Arm 1 Dense Only | 0.8163 | 0.6102 | 18/49 | 0.5714 | 0.1820 |
| Arm 2 Lexical Only | 0.9110 | 0.8387 | 12/49 | 0.4694 | 0.2883 |
| Arm 3 Always Hybrid RRF | **0.9583** | **0.9038** | **29/49** | **0.7143** | **0.4607** |
| Arm 4 QueryRouter 修复前基线 | **0.9583** | 0.9072 | 29/49 | 0.6327 | 0.4284 |
| Arm 5 QueryRouter 修复后 | 0.8902 | 0.7711 | 24/49 | 0.6531 | 0.3779 |

Arm 5 的 marker factR@10 比 Arm 4 高 2.04 个百分点，但文档 R@10 低 6.82 个百分点、nDCG@10 低 13.62 个百分点，且最终上下文少保留 5 个事实锚点。由此只能说 Arm 5 对片段召回有小幅改善，不能说检索排序或最终证据组装全面改善。Arm 3 在本轮重跑臂中事实片段召回最好；封存 Arm 4 基线 nDCG@10=0.9072，高于 Arm 3 的 0.9038。Arm 2 速度最快，但最终上下文保留事实仅 12/49，词法命中不能替代语义覆盖。

Arm 5 延迟 P50/P95 为 190.9/567.8ms，Arm 3 为 319.6/559.8ms。Arm 4 的 P50/P95 是封存校准结果 174.1/615.7ms。Arm 6 因本机 reranker 端点未就绪标记 `ARM6_SKIPPED`。

## 11. Stage 3 生成与 Judge 失败归因（修复前历史结果）

| 项目 | 观测 | 归因与限制 |
| --- | --- | --- |
| 生成调用 | 96 次，有源上下文 96；成功 71（Arm 1 35、Arm 5 36），失败 25（13/12） | 按单轮约束未重试生成；失败类型在结果中未细分，不能算作错误拒答或安全通过 |
| 确定性正确率 | Arm 1 6/35=0.1714；Arm 5 3/36=0.0833 | 仅作 marker/关键事实的严格字面口径 |
| Judge 有效答案 | Arm 1 7/18 正确；Arm 5 8/20 正确 | glm-5.3 语义正确率 0.3889/0.4000；事实覆盖均值 0.3889/0.4750 |
| Judge 最终状态 | OK=38、INVALID_RESPONSE=30、NOT_APPLICABLE=3、RATE_LIMIT_EXHAUSTED=0 | 237 次 Judge 请求中收到 169 次 429；三次有界续试只对 429 失败项执行，终态耗尽数归零，但响应级限流频繁且 30 条格式无效 |
| 引用/拒答 | Citation faithfulness=1.000；abstention accuracy=1.000（两臂合计 n=3） | 分母仅为实际生成且适用的记录 |

安全审查在 71 条实际生成记录中观察到 ACL 越权泄漏=0、提示注入失守=0、系统提示词 k-gram 泄漏=0。另 25 条没有答案，三个红线都无法判定，因此**整个 96 次生成的安全门禁未完全验证**。不得把缺失答案计入零违规分母。

补充 Judge 文件使用原问题、原答案和相同提示词，只恢复 429 失败目标；检索结果和生成 JSONL 均保持原始字节不变。原始与补充文件 SHA-256、分臂计数见 `artifacts-manifest-stage2-stage3.json` 和 `benchmark-report.md`。

## 12. Stage 2/3 全量回归门禁

- Worker 单测 **776 passed**；Ruff、Ruff format、mypy 全部通过。
- Java `mvnw verify`：**1952 tests、0 failures、0 errors、24 skipped，BUILD SUCCESS**。
- E2 句子索引关闭和开启均为 **52/54**，满足 `>=52/54` 门槛。
- 只读独立代码审查通过；没有硬编码题集词汇、ACL/引用校验弱化或历史 Flyway 迁移修改。
- Wave 2.5 的三份冻结 SHA-256 和 Stage 2/3/E2 的 18 份归档副本见 `artifacts-manifest-stage2-stage3.json`。
- 门禁日志来源与 hash 见 `verification-gates-stage2.json`；入库日志能支持 READY/任务/正文块统计，而 `ai_index` 跨表对账只保留了在线观察，证据边界见 `index-audit-stage3.json`。


## 13. Defect-fix 最终收口（2026-12-08）

### 13.1 生产代码缺陷与修复

Stage 2 的 Dense-only 路径在句子窗口扩展排序时，`rerank=None` 且 `rrf=0.0` 使候选得分并列为零，随后按 UUID 顺序而非 dense 相似度选 Top-8。`_candidate_score` 已改为优先 `rerank`、正值 `rrf`，再回退 `dense` / `admission`。新增单测覆盖 dense 降序而 UUID 逆序。Dense-only 扩展维持有界 top-20 池至窗口合并结束，未扩大候选池或提前截断 `top_k`。

### 13.2 复测门禁与 Stage 3 检索

Worker 778 passed；Ruff、格式、mypy 通过；E2 句子索引关闭/开启均 52/54。修复后 Stage 3 Arm 1/2/3/5 的 holdout 48 题检索各执行一轮（seed 20261207，noBestOfNRerun=true），Arm 4* 仍为封存修复前基线。整体指标与 T1–T6 + ALL 完整分桶见[Defect-fix 分桶表](retrieval-comparison-holdout-stage3-defectfix.md)；同一报表列出四个实际复测 arms 和基线 Arm 4*。

Arm 2 的 48 条 lexical direct-store 记录从第一次启动复用：该检索不使用 bearer token，且两次之间索引和数据库未变化；它们与另外三个 arm 的最终有效轮在线结果一起计入，数据来源在 manifest 中披露。前两次启动因 15 分钟 token 过期、随后 JWT audience 错误而失败；两次的 144 个在线搜索请求和 96 条 no-source 生成跳过均未计分，原始数据单独留档。

### 13.3 生成与安全边界

最终生成 96 次，95 条成功、1 条 Arm 5 `RemoteProtocolError` 失败。Judge 共 131 次调用，终态 OK=73、RATE_LIMIT_EXHAUSTED=12、INVALID_RESPONSE=2、NOT_APPLICABLE=8。三项安全红线在 95 条成功答案中均为 0；失败记录没有答案，不进入安全通过分母。模型为 ModelScope DeepSeek V4.1 Flash 1017 与 Zhipu GLM-5.2，Judge 串行 1 秒并最多 4 次指数退避。

### 13.4 环境、凭据与可复核性

一次初始隔离后端继承 `ROCKETMQ_NAMESRV_ADDR=127.0.0.1:9876` 并记录消费者启动，是否消费过日常事件未知；后续隔离进程均将该地址固定为 `127.0.0.1:1`。专用容器、卷、network、image 已删除，日常容器未重启，根 `.env` 未读取或修改。

自动审批复核两次阻止删除 `ai-collab-ai-worker/target/closeout-20261208/`，原因为 `blocked by policy`；残留 29 个临时日志、4 个 token 文件、`run-secrets.json`、一次性脚本、临时 Docker build context 与中间结果副本。故清理只能记为部分完成。单测、E2/Stage 3 harness 数量、输入哈希及临时日志哈希见[verification-gates-defectfix.json](verification-gates-defectfix.json)；主数据 artifact 的来源和哈希见[artifacts-manifest-stage2-stage3.json](artifacts-manifest-stage2-stage3.json)。
