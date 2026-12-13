# 引航 Agent · 对客接入知识助手 设计方案 v0.1

> 服务对象：已签约、尚未完成接入的跨境支付 B 端客户。
> 核心命题：把「散落在文档里的接入规则」变成「按客户实际情况生成的接入方案」。

---

## 1. 定位与边界

### 一句话定位

> 客服回答「我的单子怎么了」，引航回答「我怎么才能有单子」。

### 与智能客服的硬分界

| 维度 | 智能客服 | 引航 |
|---|---|---|
| 生命周期 | 存量（已有交易） | 增量（签约未接入 / 刚接入） |
| 知识形态 | FAQ 问答对 | 接口文档 + 字段规则（条件依赖） |
| 输出 | 一段解释 | 可执行接入清单 |
| 系统耦合 | 只读知识库 | 读客户配置、额度、产品开通状态 |
| 考核 | 满意度、工单量 | 接入周期、首次联调通过率 |

**路由判据**（三条全满足才归引航）：
1. 客户处于接入前 / 接入中阶段
2. 答案依赖该客户的实际配置（必须调内部接口）
3. 输出是可执行方案而非解释

### 非目标

- 不替代客服：存量业务查询、工单进度一律分流
- 不报价：费率、商务条款归销售
- 不判合规：合规结论、争议处理归人工审核
- 不替客户操作：只给方案，不代调接口、不代提交

---

## 2. 分层架构

```
┌──────────────────────────────────────────────────────┐
│ 入口层   统一对话框（会话 ID）/ 客服工单入口 / 开放 API   │
├──────────────────────────────────────────────────────┤
│ 路由层   生命周期判定 + 意图归类 + 分流（客服/销售/人工） │
├──────────────────────────────────────────────────────┤
│ 编排层   状态机：阶段流转、条件边、中断等待、断点恢复     │
├──────────────────────────────────────────────────────┤
│ 能力层   术语归一 · 混合检索 · 工具调用 · 护栏 · 方案生成 │
├──────────────────────────────────────────────────────┤
│ 数据层   ES(文档+向量) · MySQL(术语/归档) · Redis(会话态) │
└──────────────────────────────────────────────────────┘
```

一次请求的处理顺序：

```
消息 → 路由 → 术语归一 → 状态机节点 → 工具调用 → 检索 → 护栏 → 组装回答(带引用) → 写检查点
```

---

## 3. 技术选型与理由

| 技术 | 用途 | 为什么是它 |
|---|---|---|
| Spring Boot 3 | 编排与 API | 公司现有网关、监控、发布流程都是这套，落地成本最低 |
| Spring AI / LLM 抽象 | 模型调用、工具 schema | 屏蔽厂商差异，可切换模型 |
| LangGraph | 流程原型验证（Python 侧） | 状态机边界先在小样本上验，再在 Java 侧重写，避免边写边改 |
| Elasticsearch kNN | 文档检索（向量 + BM25 混合） | 复用现有 ES 集群，不引入向量库；混合排序比纯向量准 |
| MySQL | 术语表、文档元数据、会话归档 | 需要事务与关系查询的部分 |
| Redis | 会话状态、会话互斥、热点缓存、限流 | 跨实例、跨发版存活；TTL 天然适配会话生命周期 |
| Langfuse | 链路追踪、评分回写 | 与评测中台共用一套观测 |

**双栈叙事（面试口径）**：Python + LangGraph 做流程原型，确认状态机边界后由 Java 重写编排层，原因是生产环境要接现有网关、监控与发布流程，Python 服务运维成本过高。这不是「不会用」，是「知道框架该放哪一层」。

---

## 4. 状态机设计（核心）

接入向导不是一个问答机器人，是一条有终点的流程。

```
[S0 识别客户类型]
      │ 新客户 / 已开通部分产品
      ▼
[S1 确认业务场景] ◄──┐
      │ 货物贸易 / 服务贸易 / 资本项下     │ 信息不足
      ▼                                  │
[S2 核对已开通产品] ─────────────────────┘
      │ 缺产品 → 引导开通
      ▼
[S3 生成材料清单]
      │ 依赖：场景 + 产品 + 额度状态
      ▼
[S4 接口与联调指引]
      │ 客户反馈报错 → 回 S3 修正参数
      ▼
[S5 完成，转工单/技术支持]
```

### 节点契约

| 节点 | 输入 | 产出 | 边 |
|---|---|---|---|
| S0 识别客户类型 | customerId | 客户画像（已开通产品、额度） | 恒走 S1 |
| S1 确认业务场景 | 用户表述 | 归一后的场景枚举 | 不确定 → 追问（自环，最多 2 次） |
| S2 核对产品 | 场景 + 已开通产品 | 缺口清单 | 有缺口 → S3 带开通指引；无缺口 → S3 |
| S3 生成材料清单 | 场景 + 产品 + 额度 | 材料清单 + 引用出处 | 恒走 S4 |
| S4 联调指引 | 场景 + 接口 | 接口清单 + 参数样例 | 报错 → 回 S3；正常 → S5 |
| S5 收尾 | 全部状态 | 工单 / 结束语 | 终态 |

### 为什么必须有状态持久化

三个真实场景决定了它不能是「一次请求一次回答」：

1. **客户答一半离开**：第二天回来必须从断点继续，不能重问已答过的
2. **等待客户补材料**：流程停在 S3，客户上传后再继续
3. **并发**：同一客户两个窗口，必须串行化，否则状态互相覆盖

实现：每节点结束写检查点（`sessionId → {stage, slot, history, checkpointAt}`），Redis 存热态 TTL 7 天，MySQL 归档冷态用于审计。

### 边界与保护

- 单会话最大轮次 30，超限强制转人工
- 单节点最大自环 2 次，超过转为「请描述得更具体」并降级到关键词检索
- 检查点恢复失败（过期/损坏）→ 从 S0 重启，并提示「会话已过期，我们重新开始」

---

## 5. RAG 设计

### 切片策略

| 文档类型 | 切片方式 | 理由 |
|---|---|---|
| 接口文档 | 按接口（一个 API 一片），保留 method/path/字段表 | 客户问的是「哪个接口」，不是「哪段话」 |
| 产品说明 | 按产品 × 场景二级切分 | 同一产品不同场景规则不同 |
| 材料规则 | 按贸易方式切分，附带适用条件 | 条件依赖，必须带条件字段 |
| 术语定义 | 一条术语一片 | 用于归一和解释 |

每片带元数据：`docId / docVersion / 生效日期 / 适用产品 / 适用场景 / 章节路径`。

### 检索

混合检索，两路合并：

1. **BM25 关键词**：术语命中，解决「客户用了正确术语但表述不同」
2. **kNN 向量**：语义召回，解决「客户用土话」

融合：`score = 0.4 * bm25_norm + 0.6 * cos_sim`，再按客户已开通产品过滤重排（不相关产品的要求会误导客户）。

### 引用

回答必须携带 `[docId#section]` 形式的出处，前端可点开原文。**没有引用支撑的句子不允许出现在最终回答里**，这是防幻觉的主要手段。

### 知识保鲜

| 机制 | 实现 |
|---|---|
| 单一事实源 | 文档从 Wiki 单向同步，不手工复制 |
| 变更即重索引 | 文档变更事件触发重新切片 + 重建索引 |
| 变更即回归 | 重索引后自动跑回归评测集，召回率下降超 5% 告警 |
| 未命中回流 | 未命中问题按日聚合进「文档待办」 |
| 同义词评审 | 同义词新增需评审，避免歧义膨胀 |

---

## 6. 工具契约

| 工具 | 入参 | 出参 | 权限 |
|---|---|---|---|
| `queryCustomerProfile` | customerId | 已开通产品、额度余额、结算方式 | 只读 |
| `queryProductCatalog` | scene | 该场景可用产品及条件 | 只读 |
| `buildMaterialChecklist` | scene + products + quota | 材料清单（含是否必需、示例） | 只读 |
| `queryApiSpec` | scene + product | 接口清单、参数表、报错码 | 只读 |
| `createTicket` | sessionId + 摘要 | 工单号 | **写，需用户确认** |

约束：

- 所有工具返回结构化结果，不允许返回自然语言
- 工具失败返回 `{ok:false, reason}`，由编排层决定降级路径，不允许模型自行编造
- 写操作（建工单）必须二次确认

---

## 7. 护栏与转人工

| 触发 | 处理 |
|---|---|
| 问费率 / 报价 / 折扣 | 直接转销售，不给数字 |
| 问合规判定 / 能否通过审核 | 转人工审核，说明「需人工判断」 |
| 争议 / 投诉 / 赔付 | 转人工，优先排队 |
| 问其他客户信息 | 拒绝，记录安全事件 |
| 检索最高分 < 阈值 | 不硬答，转人工并附已检索到的候选 |
| 单会话超过 30 轮 | 强制转人工 |

**所有回答带免责声明**：仅供接入参考，以合同与正式文档为准。跨境客户极易把助手说法当成承诺，这条是风控要求，不是客套。

---

## 8. 数据结构

### MySQL

```sql
CREATE TABLE term (
  term_id     BIGINT AUTO_INCREMENT PRIMARY KEY,
  standard    VARCHAR(64)  NOT NULL,   -- 标准术语
  synonyms    JSON,                    -- 口语/同义词
  definition  TEXT,
  doc_ids     JSON,                    -- 关联文档
  api_ids     JSON,                    -- 关联接口
  reviewed_by VARCHAR(64),
  version     INT DEFAULT 1
);

CREATE TABLE doc_meta (
  doc_id      VARCHAR(64) PRIMARY KEY,
  title       VARCHAR(256),
  doc_version VARCHAR(32),
  source_url  VARCHAR(512),
  effective_at DATE,
  products    JSON,
  scenes      JSON,
  checksum    VARCHAR(64),
  indexed_at  DATETIME
);

CREATE TABLE session_archive (
  session_id  VARCHAR(64) PRIMARY KEY,
  customer_id VARCHAR(64),
  stage       VARCHAR(16),
  slots_json  JSON,
  turns       INT,
  created_at  DATETIME,
  closed_at   DATETIME
);
```

### Redis

```
yh:session:{sessionId}      会话状态 JSON，TTL 7d
yh:lock:{sessionId}         会话互斥锁，TTL 30s
yh:hot:{questionHash}       热点答案，TTL 1h
yh:rate:{customerId}        限流令牌
```

---

## 9. API

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/chat` | `{sessionId, customerId, message}` → `{reply, stage, citations, transfer}` |
| GET | `/api/session/{id}` | 会话当前状态（用于恢复/调试） |
| POST | `/api/session/{id}/reset` | 重置会话 |
| GET | `/api/terms` | 术语表（运营维护用） |
| POST | `/api/eval/regression` | 跑内置回归用例，返回通过率 |
| GET | `/api/health` | 健康检查（含 llm / langfuse 当前实现） |
| GET | `/api/trace/{sessionId}` | 会话逐轮轨迹 |
| GET | `/api/trace/summary` | 汇总指标：轮次、走模型轮数、转人工、平均分、平均耗时 |
| GET | `/api/langfuse/status` | 外送状态：开关、接受/发送/丢弃、失败批次数、最后错误 |
| POST | `/api/langfuse/flush` | 立即外送缓冲（接入验证与排障） |

---

## 10. 度量与验收

| 指标 | 口径 | 首期目标 |
|---|---|---|
| 场景归一准确率 | 人工标注测试集 | ≥ 90% |
| 引用准确率 | 引用文档是否真支持结论 | ≥ 95% |
| 首问解决率 | 首轮给出可用方案的比例 | ≥ 60% |
| 转人工率 | 转人工会话 / 总会话 | ≤ 25% |
| 误答率 | 抽检中答错的比例 | ≤ 3% |
| 接入周期 | 签约到首笔成功交易天数 | 下降 20% |

误答率与转人工率必须一起看：只降转人工不看误答，等于逼系统硬答。

---

## 11. 实施路线

| 阶段 | 交付 | 验收 |
|---|---|---|
| P0（1 周） | 状态机 + 术语归一 + 内存检索 + Mock 工具 + 聊天页 | 走通一条完整接入路径 |
| P1（2 周） | ES 混合检索 + Redis 会话 + 真实文档接入 + 引用 | 20 条回归用例全过，引用可点开 |
| P2（2 周） | 护栏 + 转人工 + 工单 + 埋点接入 Langfuse | 敏感问题 100% 拦截 |
| P3（持续） | 知识保鲜自动化 + 指标看板 + 与客服路由合入口 | 文档变更 1 小时内生效 |

---

## 12. 风险

| 风险 | 应对 |
|---|---|
| 幻觉被当承诺 | 强制引用 + 免责声明 + 敏感问题转人工 |
| 知识腐化 | 变更触发重索引 + 回归评测 + 未命中回流 |
| 被当成客服吞并 | 立项即锁定 KPI 为接入周期与联调通过率，不用满意度 |
| 覆盖不足导致信任崩塌 | 宁可转人工，不硬答；转人工时附已检索候选 |
| 多语言客户 | 二期支持英文提问，术语表带英文别名 |

---

## 13. 模型接入边界与轨迹记录

### 13.1 只在 S1 兜底

规则先跑，命中即用；未命中才调模型。理由有三条，缺一条都不成立：

1. 规则命中时再调模型，是白花成本与延迟，还把确定结果变成不确定的。
2. 客户的口语说法（「给海外供应商结汇」）确实覆盖不到，这是语言问题，正该模型解决。
3. 阶段流转、条件边、转人工必须由确定性代码决定 —— 审计要答得出「在第几阶段、依据哪条规则」，
   模型不能承担这个责任。

模型输出的校验规则（任一不满足即视为未识别，回到「追问一句」）：

| 校验项 | 规则 | 不满足的处理 |
|---|---|---|
| 场景枚举 | 必须是四个枚举值之一 | 视为 UNKNOWN |
| 置信度 | ≥ `pilot.llm.min-confidence`（默认 0.6） | 不接受，回到追问 |
| 金额 | > 0 且 < 1e12；客户没说必须为 null | 丢弃金额，不清零也不猜 |
| 币种 | ISO 白名单内 | 丢弃币种，退回规则判定 |
| JSON 合法性 | 可解析（允许 ```json 包裹） | 记 `invalid-json`，回到追问 |

### 13.2 三种实现与降级

| mode | 行为 | 用途 |
|---|---|---|
| disabled | 不调用 | 默认；纯规则跑通全链路 |
| fixture | 读 `data/llm-fixtures.json` 返回预置 JSON | 无 key 环境验证「调用 → 解析 → 校验 → 降级」链路 |
| openai | POST `/chat/completions` | 真实模型，OpenAI 兼容协议 |

降级规则：`mode=openai` 且无 api-key → 自动退回 disabled 并记 `statusNote`；
调用超时 / 非 2xx / 空内容 → `LlmResult.ok=false`，本轮按规则结果继续，**不抛异常、不阻断对话**。
可用性优先于聪明程度。

### 13.3 轨迹的数据结构

每轮一条，字段与 Langfuse generation 对齐，换出口不改模型：

```json
{
  "sessionId": "s1", "turn": 2,
  "stageBefore": "S1_SCENE", "stageAfter": "S2_PRODUCT",
  "scene": "GOODS_TRADE", "sceneSource": "llm",
  "route": "PILOT", "routeReason": "接入期咨询", "guardHit": null,
  "retrievals": [{"query":"...","docId":"MAT-001","section":"1. 必交材料",
                  "score":0.619,"bm25":32.185,"vector":0.439,"accepted":true}],
  "llmCalls": [{"purpose":"intent","model":"fixture","promptVersion":"intent-v1",
                "tokensIn":21,"tokensOut":48,"latencyMs":1,"ok":true,"note":""}],
  "tools": ["customer.profile","product.catalog","material.rules"],
  "citationCount": 6, "checklistSize": 4, "criticalMiss": false, "elapsedMs": 3.42
}
```

三个字段存在的理由：

- `retrievals[].accepted`：召回但被阈值挡下的命中也要记。只记 citations 只能知道用了哪几篇，
  算不出「引用准确率」的分母。
- `sceneSource`：区分 `rule` / `llm` / `rule-miss:low-confidence` / `rule-miss:call-failed` /
  `rule-miss:model-unknown` / `rule-miss:invalid-json`。混成一个「识别失败」，运维上无法处置。
- `promptVersion`：改了提示词不改版本号，分数变化就无法归因 —— 这是评测能成立的前提。

### 13.4 轨迹外送：Langfuse

三条出口，同一份数据：单行 JSON 日志（grep / 重放）、内存环形缓冲（本地接口即时看）、
Langfuse ingestion（跨实例聚合、按客户/场景切片、按 promptVersion 对比成本与延迟）。

映射关系：

| Langfuse 实体 | 本系统 | 关键字段 |
|---|---|---|
| trace | 一轮对话 | `sessionId`=会话号、`userId`=客户号、input/output、tags=`scene:*`/`route:*`、metadata=阶段/分流/护栏 |
| span `retrieval` | 一次检索 | output=全部命中（含 `accepted=false`）、start/end 由 `elapsedMs` 反推 |
| span `tools` | 工具调用 | output=工具名列表 |
| span `guardrail` | 护栏拦截 | input=命中规则、output=分流结果 |
| generation | 一次模型调用 | model、`usageDetails{input,output,total}`、metadata.promptVersion、level=WARNING（失败时） |

四个工程决定：

1. **不阻塞业务**。`accept` 只入缓冲（容量 1024），满了丢弃并计数。观测链路不能反过来拖慢对话。
2. **缓冲必须对 flush 可见**。用「锁 + 双端队列」而不是 `BlockingQueue`：元素在被后台线程取走前一直留在队列里，
   `flush()` 可以直接接管；后台线程取走的瞬间在锁内给 `inFlight+1`，flush 因此不会提前返回
   （最初用 BlockingQueue 时实测 flush 返回 `sent=0`，看起来像推送失败）。
3. **不重试**。429/5xx 记录并丢弃。业务已答完，重试会积压内存；补数据从单行日志重放。
4. **每次模型调用都记 generation，包括被拒的**。低置信、校验不通过的调用也推一条 `level=WARNING`，
   否则「为什么这轮退回了追问」在 Langfuse 里查不到。
5. **事件 id 幂等**。`UUID.nameUUIDFromBytes(sessionId|turn|type|idx)`：重发同一轮 id 不变，
   服务端按 (id, type) 去重。

降级：`enabled=false` 或缺 host/public-key/secret-key → `noop`，`/api/langfuse/status` 写明原因。
本地开发不依赖外部账号，与模型降级同一原则。

已用本地 mock 端点（`scripts/mock_langfuse.py`）验证：Basic Auth 头、批次信封、事件字段、207 部分成功的
`errors` 解析、500 时丢弃且对话不受影响（对话 40ms 返回，`dropped=1`）。
**未对真实 Langfuse 实例验证**：没有账号，服务端 schema 的逐字兼容性（新版对 `usageDetails` 的校验）
需要拿到 key 后再跑一次。
