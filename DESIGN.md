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
│ 数据层   Qdrant(文档切片+向量) · MySQL(画像/术语/元数据/归档) · Redis(会话态) │
└──────────────────────────────────────────────────────┘
```

**数据归属**（哪些进向量库、哪些不进，划清楚 RAG 与业务才不会互相污染）：

| 数据 | 存放 | 说明 |
|---|---|---|
| 知识文档切片（接口文档 / 材料规则 / 产品说明 / 术语定义） | **Qdrant**（dense + sparse + payload） | 唯一进入向量库的数据；payload 只有文档属性，不含任何客户字段 |
| 客户画像（已开通产品、额度、KYB 状态、结算方式） | **MySQL / 客户中心** | 工具精确查询后把 products 集合传给检索作为过滤条件；**不 JOIN、不进索引** |
| 术语表、`doc_meta`、`session_archive` | **MySQL** | 关系型数据：评审、审计、运营查询 |
| 会话状态、检查点 | Redis / 内存 | 热态 TTL 7 天 |

一次请求的处理顺序：

```
消息 → 路由 → 术语归一 → 状态机节点 → 工具调用 → 检索 → 护栏 → 组装回答(带引用) → 写检查点
```

---

## 3. 技术选型与理由

| 技术 | 用途 | 为什么是它 |
|---|---|---|
| Spring Boot 4.1 | 编排与 API | Spring Framework 7 / Jakarta EE 11 / Tomcat 11，最低 JDK 17（项目用 JDK 21）；与 Spring AI 2.0 同源，公司现有网关、监控、发布流程可平滑承接 |
| Spring AI 2.0（ChatClient / EmbeddingModel） | 模型调用、向量化 | `spring-ai-starter-model-openai` 提供 `OpenAiChatModel` + `ChatClient`（OpenAI 兼容协议，用于 S1 意图归一，请求级 options 控制模型/温度/JSON 模式）；`spring-ai-starter-model-ollama` 提供 `EmbeddingModel`（bge-m3）。BOM 统一版本，屏蔽厂商差异，可切换模型与模型网关 |
| 自研 `KnowledgeIndex` 适配 Qdrant（混合检索层） | dense + sparse 混合检索 + payload 过滤 | Spring AI 2.0.3 的 `QdrantVectorStore` 只支持 dense 单路，无法表达 sparse 关键词通道与「通用切片不限定 products」的过滤语义；因此混合检索保留窄接口自研适配层（REST 直连），换底座不动编排 |
| LangGraph | 流程原型验证（Python 侧） | 状态机边界先在小样本上验，再在 Java 侧重写，避免边写边改 |
| Qdrant | 知识检索底座（dense + sparse 混合 + payload 过滤） | **主选。** 一个库同时承担向量与关键词两路，原生同查询融合；payload 过滤强，正好匹配 products/scenes 过滤；单二进制/单容器，部署比 ES/Milvus 轻；中文分词复用项目自写的「单字+二元组」`Tokenizer`，不依赖 ES 的 IK 插件 |
| Elasticsearch kNN（备选） | 文档检索（BM25 + 向量混合） | 公司已有 ES 集群时复用，不新增存储；mapping 保留在 `src/main/resources/es/`，当前不落地 |
| bge-m3（Ollama） | 文本向量化，1024 维 | 本地可跑、数据不出内网，符合合规要求；接口可换模型网关 |
| MySQL | 术语表、文档元数据、会话归档 | 需要事务与关系查询的部分 |
| Redis | 会话状态、会话互斥、热点缓存、限流 | 跨实例、跨发版存活；TTL 天然适配会话生命周期 |
| OpenTelemetry（GenAI 语义） | 链路追踪、指标外送（预留） | 采集层用通用语义约定，后端在 ELK / ClickHouse / 商业 APM 之间可换，不绑定单一 SaaS |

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

**定稿选型**：Qdrant 作为知识检索底座（dense + sparse 单库混合）；客户画像、术语表、元数据、会话归档留在 MySQL；ES kNN 仅作「公司已有集群」时的备选，不落地。数据归属见 §2。

### 5.1 切片策略

| 文档类型 | 切片方式 | 理由 |
|---|---|---|
| 接口文档 | 按接口（一个 API 一片），保留 method/path/字段表 | 客户问的是「哪个接口」，不是「哪段话」 |
| 产品说明 | 按产品 × 场景二级切分 | 同一产品不同场景规则不同 |
| 材料规则 | 按贸易方式切分，附带适用条件 | 条件依赖，必须带条件字段 |
| 术语定义 | 一条术语一片 | 用于归一和解释 |

每片的 payload：`docId / docVersion / title / section / text / docType / apiId / effectiveAt / products / scenes`。**payload 只有文档属性，不含任何客户字段**（客户隔离靠过滤集合，不靠把画像塞进向量库）。

### 5.2 Qdrant collection 设计

```
collection: pilot_doc_v1          别名: pilot_doc（上层只认别名）
  vectors:
    dense : size=1024  distance=Cosine     # bge-m3；hash 降级模式为 256 维
    sparse: {}                              # TF-IDF 权重由应用侧写入
  payload: docId, docVersion, title, section, text, docType, apiId, effectiveAt, products[], scenes[]
  payload 索引: docId / products / scenes / docType（keyword）
  point id: UUIDv5(docId#section)           # 幂等 upsert，重复写入不产生重复点
```

**启动期 schema 三层校验**：① 已存在集合校验 dense 维度、`distance=Cosine`、`sparse` 通道，任一不符抛 `CollectionMismatch` 直接启动失败（仅 `recreate-on-start=true` 才删重建）；② 写入前校验知识切片必填字段与集合类型；③ upsert 后回读 `points/count` 核对条数，并抽样 `scroll` 校验 payload 字段/类型/多余字段，不符抛 `SchemaViolation`（同样不降级），校验结果写入 `/api/index/status` 的 `lastVerification`。

**sparse 通道由应用侧生成**（不依赖 Qdrant 内置 BM25，中文支持弱）：

- 分词复用 `Tokenizer`（单字 + 二元组，无词典依赖），与内存实现同一套口径；
- 权重按 BM25F 口径：title ×3、section ×2、tf 饱和、乘 idf；
- term 哈希为 uint32 下标写入 `indices`，权重写入 `values`；查询侧同法生成，内积即关键词得分。

**过滤**：`products` / `scenes` 为空则不加条件；非空时每一维是 Qdrant `should` 组：`match any(集合)` **或** `is_empty(字段)`。后半句不能省——products/scenes 为空的切片是通用切片（报错码对照、材料格式要求），语义与内存实现的 `matchesProducts/matchesScenes` 一致（空集合 = 恒匹配）；只写 `match any` 会把通用切片全部漏掉（实测 R10/R14 两条回归因此失败）。过滤集合由画像工具先算出（本场景相关产品的并集），再作为参数传入，**不与 MySQL 做 JOIN**。

**写入与同步**（启动时执行，幂等）：对账 `scroll` 现有 point → 先删「索引里有、知识源已没有」的地址（删除同步优先）→ 全量 upsert（point id 为 UUID(docId#section)，重复同步不产生重复点）。collection 维度与当前 embedding 不符时：默认抛 `CollectionMismatch` 直接启动失败（换 collection 名重建）；显式 `recreate-on-start=true` 才删集合重建。Qdrant 连接不可用时降级到内存实现并把 `index` 标为 `memory(degraded)`，`/api/index/status` 给出 `degraded / initError / runtimeFailures / lastError`。

**数据所有权**：MySQL 仍是画像、术语表、`doc_meta`、`session_archive` 的事实源；Qdrant 只是 `doc_meta` + 文档源派生出来的索引，可随时重建。

### 5.3 检索与融合

两路召回：dense 余弦（语义，「客户用土话」）+ sparse 点积（关键词，「术语对但表述不同」）。

融合实现二选一，**当前落地为 B（Java 侧融合）**：

| 方式 | 做法 | 代价 |
|---|---|---|
| A. Qdrant 内融合 | Query API `prefetch(dense, sparse)` → RRF / DBSF | 融合口径换成排名制，与现有加权公式不同，阈值重标 |
| B. Java 侧融合（当前） | 两路各查 Qdrant 取候选（每路 `max(topK*5, 20)`）回 Java，沿用 `0.4 * sat(keyword) + 0.6 * cos`，`sat(s)=s/(s+4)` | sparse 分需做饱和归一，常数要标定；但公式与 memory 实现一致，trace 里 `bm25/vector` 两列语义对齐，回归 20 条在 hash 维度下与 memory 同为 20/20 |

**分数口径**：不同后端、不同 embedding 的分数不可横向比较——阈值必须按模式分别标定（`memory+hash` / `qdrant+bge-m3` 各一套），当前 `0.26` 只对 memory 模式有效。

### 5.4 向量通道（Embedding）

| 实现 | 维度 | 什么时候用 | 失败时 |
|---|---|---|---|
| `HashingEmbedding` | 256 | 默认。零依赖，验融合公式与阈值 | — |
| `OllamaEmbeddingProvider` | 1024（bge-m3） | 需要真实语义召回（Qdrant 模式的向量来源） | 降级到 hash，并在状态接口里标 `degraded` |

两条实现共用 `VectorMath` 的归一化与余弦口径，避免「两边各算一套、融合权重失去意义」。维度与配置不符时抛 `DimMismatch` 让启动失败，因为旧索引向量与新查询向量不在同一空间时，系统会正常工作但答案全错。

**换 embedding 必须同步做三件事**：重建索引（新 collection → 切别名）、重跑回归、重新标定阈值。第三步最容易被跳过 —— 真实余弦分布更稠密，同一阈值下护栏的触发率会明显下降。

### 5.5 引用

回答必须携带 `[docId#section]` 形式的出处，前端可点开原文。**没有引用支撑的句子不允许出现在最终回答里**，这是防幻觉的主要手段。

### 5.6 RAG 维护层（知识保鲜）

索引是知识源的派生物，不手工维护第二份文档。维护层负责让 `pilot_doc` 与知识源保持一致：

| 环节 | 职责 | 触发 | 现状 |
|---|---|---|---|
| 源同步 | Wiki 单向同步为单一事实源，记录 `checksum` 判断变更 | 定时 + 文档变更事件 | 规划（`doc_meta.checksum` 已留字段） |
| 解析与切片 | 按 §5.1 规则切分，生成 payload；PDF/表格解析器按需接入 | 同步后 | `docs.json` 手工维护 |
| 向量化与写入 | 批量 embed → upsert 到 `pilot_doc_vN`；tag 切片版本 | 变更 / 换模型 | 内存实现，启动时构建 |
| 校验与切流 | 校验切片数、抽查引用、跑回归；通过后把别名 `pilot_doc` 从旧版切到 `vN`，旧版延迟删除 | 新索引就绪 | 规划（本地启动重建） |
| 变更即回归 | 每次重建后自动跑 20 条回归；通过率或引用命中下降超 5% 阻断切流并告警 | 重建后 | 20 条回归已有，自动触发待接 |
| 过期与下线 | 按 `effectiveAt/docVersion` 做生效校验；源端删除同步 `deleteByDocId`，防止残留已下线规则 | 同步事件 | 规划 |
| 未命中回流 | `trace.retrievals[].accepted=false` 与 `criticalMiss` 的 query 按日聚合进「文档待办」 | 日报 | trace 已记 `accepted`，聚合待做 |
| 同义词评审 | 同义词新增走评审（`reviewedBy`），防止歧义膨胀 | 运营流程 | `terms.json` 已带 `reviewedBy` |
| 评测资产 | 回归集 + 指标：引用准确率、首问解决率、转人工率、误答率 | 每次改切片/模型/权重 | 20 条回归 + 指标口径 §10 已有 |

失效模型：**宁可索引滞后并被回归/未命中发现，也不允许索引里存在知识源已删除的规则**——所以删除同步优先于新增同步，切流前必须过回归。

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
| GET | `/api/health` | 健康检查 |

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
| P1（2 周） | Qdrant 混合检索（dense + sparse + payload 过滤）+ 切片同步管道 + Redis 会话 + 引用 | qdrant 模式下 20 条回归全过，引用可点开，换 embedding 可重建并切别名 |
| P2（2 周） | 护栏 + 转人工 + 工单 + 轨迹外送 ELK | 敏感问题 100% 拦截 |
| P3（持续） | 知识保鲜自动化 + 指标看板 + 与客服路由合入口 | 文档变更 1 小时内生效 |

---

## 12. 风险

| 风险 | 应对 |
|---|---|
| 幻觉被当承诺 | 强制引用 + 免责声明 + 敏感问题转人工 |
| 知识腐化 | 变更触发重索引 + 回归评测 + 未命中回流 |
| 索引与知识源不同步 | 单一事实源 + 删除同步优先 + 新 collection 校验后切别名 + 回归不过阻断切流（§5.6） |
| 阈值随后端/模型漂移 | 阈值按 `index 模式 × embedding` 分别标定并记入评测记录，禁止跨模式复用 |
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
| JSON 合法性 | 可解析（允许 ```json 包裹） | 记 `invalid-json`，回到追问 |
| Schema 格式 | 由 `IntentResult` record 经 `BeanOutputConverter` 生成：必填 `scene/confidence/reason`（非空/数字/非空串）、`amount` 为数字或 null、`currency` 为字符串或 null、`confidence∈[0,1]`、禁止多余字段 | 记 `invalid-schema:<原因>`，回到追问 |
| 场景枚举 | 必须是四个枚举值之一 | 视为 UNKNOWN |
| 置信度 | ≥ `pilot.llm.min-confidence`（默认 0.6） | 不接受，回到追问 |
| 金额 | > 0 且 < 1e12；客户没说必须缺省或 null | 丢弃金额，不清零也不猜 |
| 币种 | ISO 白名单内 | 丢弃币种，退回规则判定 |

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

每轮一条，字段按 trace → span → generation 的通用层级设计，外送时不用重写模型：

```json
{
  "sessionId": "s1", "turn": 2,
  "stageBefore": "S1_SCENE", "stageAfter": "S2_PRODUCT",
  "scene": "GOODS_TRADE", "sceneSource": "llm",
  "route": "PILOT", "routeReason": "接入期咨询", "guardHit": null,
  "retrievals": [{"query":"...","docId":"MAT-001","section":"1. 必交材料",
                  "score":0.619,"bm25":32.185,"vector":0.439,"accepted":true}],
  "llmCalls": [{"purpose":"intent","model":"fixture","promptVersion":"intent-v2",
                "tokensIn":21,"tokensOut":48,"latencyMs":1,"ok":true,"note":""}],
  "tools": ["customer.profile","product.catalog","material.rules"],
  "citationCount": 6, "checklistSize": 4, "criticalMiss": false, "elapsedMs": 3.42
}
```

三个字段存在的理由：

- `retrievals[].accepted`：召回但被阈值挡下的命中也要记。只记 citations 只能知道用了哪几篇，
  算不出「引用准确率」的分母。
- `sceneSource`：区分 `rule` / `llm` / `rule-miss:low-confidence` / `rule-miss:call-failed` /
  `rule-miss:model-unknown` / `rule-miss:invalid-json` / `rule-miss:invalid-schema`。混成一个「识别失败」，运维上无法处置。
- `promptVersion`：改了提示词不改版本号，分数变化就无法归因 —— 这是评测能成立的前提。

### 13.4 到观测平台的距离

当前 trace 写在日志与内存环形缓冲里。外送需要的只是把 `record()` 的出口从日志换成一个
写入实现：落 ELK / ClickHouse 直接复用现成集群，或按 OpenTelemetry GenAI 语义约定转成
OTLP 发到 Collector。数据结构已经按 trace → span → generation 对齐，属于替换出口而非重新设计。

先不接的理由：没有 token 消耗的系统上 trace 与成本聚合没有意义，
而自建一套观测栈（存储 + 查询 + 面板）要额外 2–4 GB 内存和一个人维护，成本与收益不匹配。
顺序必须是「先接模型 → 再接观测平台」，反过来是给自己装一个没有刻度的仪表。
