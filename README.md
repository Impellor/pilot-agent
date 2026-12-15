# 引航 Agent · 对客接入知识助手

> 客服回答「我的单子怎么了」，引航回答「我怎么才能有单子」。

跨境支付 B 端客户接入依赖产品文档与接口手册，术语密集且规则**条件依赖**：
要不要拆单取决于金额与剩余额度，要哪些材料取决于贸易方式，走哪个接口取决于已开通产品。
客户看不懂「申报要素」「贸易方式」，于是接入周期长、重复咨询多。

本项目把这些散落的文档，变成一个**按客户实际情况生成接入方案**的向导。
它不是 FAQ 机器人：有阶段、有条件边、有断点恢复，走完就结束，输出是一份可执行的清单。

**技术栈**：Spring Boot 4.1.3 · Spring AI 2.0.3（ChatClient / EmbeddingModel / OpenAI + Ollama starter）· JDK 21 · Qdrant（dense + sparse）· Redis · MySQL

---

## 与智能客服的硬分界

| 维度 | 智能客服 | 引航 |
|---|---|---|
| 生命周期 | 存量（已有交易） | 增量（签约未接入 / 刚接入） |
| 知识形态 | FAQ 问答对 | 接口文档 + 字段规则（条件依赖） |
| 输出 | 一段解释 | 可执行接入清单 |
| 系统耦合 | 只读知识库 | 读客户配置、额度、产品开通状态 |
| 考核 | 满意度、工单量 | 接入周期、首次联调通过率 |

路由判据（三条全满足才归引航）：客户处于接入前/中阶段；答案依赖该客户实际配置；输出是可执行方案而非解释。

因此本服务**不替代客服、不报价、不判合规、不替客户操作**。费率转销售，合规结论与争议转人工审核，存量查询转客服。

---

## 架构

```
入口层   统一对话框 / 开放 API
路由层   生命周期判定 + 分流（客服 / 销售 / 人工）
编排层   状态机：阶段流转、条件边、中断等待、断点恢复
能力层   术语归一 · 混合检索 · 工具调用 · 护栏 · 方案生成
数据层   Qdrant(文档切片+向量) · MySQL(画像/术语/元数据/归档) · Redis(会话态)
```

一次请求的处理顺序：

```
消息 → 待确认动作 → 护栏 → 路由 → 术语归一 → 状态机节点 → 工具调用 → 检索 → 组装回答(带引用) → 写检查点
```

护栏排在路由之前：路由只判断业务归属，而「其他客户额度」这类越权请求既不属于接入也不属于客服，
属于安全事件，必须先被护栏拦下。

## 状态机

```
[S0 识别客户] → [S1 确认场景] ⟲(信息不足，最多 2 次) → [S2 核对产品] → [S3 材料清单] → [S4 联调指引] → [S5 完成]
                                                                                    ↑              │
                                                                                    └──── 报错回流 ──┘
```

节点契约与边界见 `DESIGN.md`。三个边界保护：

- 单会话最大 30 轮，超限强制转人工
- 单节点自环最多 2 次，超过降级为关键词检索并转人工
- 检查点过期/损坏 → 从 S0 重启并提示「会话已过期」

## 检索

**存储底座**：定稿为 Qdrant（dense + sparse 单库混合 + payload 过滤，collection 设计见 `DESIGN.md` §5.2），ES kNN 仅作备选；`pilot.index.kind=memory` 是零依赖默认实现，`qdrant` 已在本仓库落地（REST 直连 + 启动幂等同步 + 删除对账）。客户画像、术语表、元数据、归档留在 MySQL，不进向量库。RAG 维护层（源同步 / 重索引切别名 / 变更即回归 / 未命中回流 / 同义词评审）见 `DESIGN.md` §5.6。

混合检索两路合并：`score = 0.4 * bm25_norm + 0.6 * cos`，再按产品与场景过滤。

两处与常见做法不同，都是有原因的：

1. **bm25_norm 用饱和函数 `bm25/(bm25+k)`，不用 min-max。**
   min-max 会把候选里最差的一条拉成 0、最好的一条拉成 1，于是「最高分」永远是 1.0，
   「检索分数低于阈值则转人工」这条护栏永远不会触发。
2. **标题做字段提权（title ×3、section ×2），而不是给标题加魔法系数。**
   这是 BM25F 的标准做法，融合公式因此可以保持 0.4 / 0.6 不变。

引用格式 `docId#section`，回答必须带出处。没有引用支撑的结论不进最终回答 —— 这是防幻觉的主要手段。

### 向量通道的两种模式

| 模式 | 实现 | 用途 | 语义能力 |
|---|---|---|---|
| `hash`（默认） | `HashingEmbedding`：token 哈希到 256 维、idf 加权后归一 | 零依赖跑通全链路，验融合与阈值 | 无。「打钱」和「汇款」不会被拉近 |
| `ollama` | `OllamaEmbeddingProvider`：包装 Spring AI `EmbeddingModel`（Ollama starter，`/api/embed`），bge-m3 1024 维；本地缓存 512 条、维度校验、失败降级 | 真实语义召回 | 有。`给老外打钱 ↔ 境外付款` 余弦 0.724，`↔ 申报要素` 仅 0.355 |

同一套 20 条回归在两种模式下的实测差异：

| 指标 | hash | ollama（bge-m3） |
|---|---|---|
| 通过率 | 20/20 | 20/20 |
| 平均检索最高分 | 0.617 | **0.798** |
| 平均每轮耗时 | 0.83ms | 37.2ms（含一次查询向量化，命中缓存后更低） |

分数整体上移，是因为真实余弦的分布比哈希余弦更稠密。这意味着阈值 0.26 的**实际严格程度变了**：20 条回归仍全过，但「检索分低于阈值就转人工」这条护栏现在更难触发。这是换 embedding 时最容易漏的一步 —— 阈值必须随分数分布重新标定，不能跟着实现一起原样搬过去。当前状态是「通过率已验、阈值待标定」，没做就是没做。

两条硬约束写在实现里，不是注释：

1. **调用失败降级到 hash**，不阻断对话。`/api/embedding/status` 的 `degraded` / `lastError` 会写明，避免把降级当能力。
2. **维度不符直接启动失败**。模型返回 1024 而配置写 768 时抛 `DimMismatch`，宁可起不来也不静默截断 —— 静默截断就是「服务正常、答案全错」。

```bash
PILOT_EMBED_MODE=ollama PILOT_EMBED_BASE_URL=http://127.0.0.1:11434 \
PILOT_EMBED_MODEL=bge-m3 java -jar target/pilot-0.1.0.jar
```

## 模型用在哪、不用在哪

这是本项目的关键取舍：**模型只做「理解人话」，不做「决定下一步」**。

| 环节 | 谁负责 | 原因 |
|---|---|---|
| 口语 → 标准场景（S1） | 规则先跑，未命中问模型 | 客户说「给海外供应商结汇」，关键词表覆盖不到；但这是语言问题，不是业务判断 |
| 阶段流转、条件边、转人工 | 状态机（确定性代码） | 审计要能答出「在第几阶段、依据哪条规则」。模型不能做这个决定 |
| 材料清单、额度、接口 | 规则引擎 + 工具 | 条件依赖，且直接关联资金风险 |
| 费率、合规结论、争议 | 护栏拦截，转人工 | 答错是赔付级风险 |

三条硬约束：

1. **规则优先，模型兜底**。规则命中就不再调模型 —— 命中时再问一遍等于白花钱、白等延迟，还把确定结果变成不确定的。
2. **低置信不接受**。模型输出 `confidence < 0.6` 一律视为没识别出来，回到「追问一句」。宁可多问一句，不可猜错方向。
3. **金额只能来自客户原话**。规则解析不出时用模型带回的数值兜底，但提示词约束「客户没说就填 null」，不允许从上下文推测。

调用侧只有三种实现，都支持降级：

| `pilot.llm.mode` | 用途 |
|---|---|
| `disabled`（默认） | 纯规则，零依赖 |
| `fixture` | 用 `data/llm-fixtures.json` 预置桩，验证「调用 → 解析 → 校验 → 拒绝 → 降级」整条链路 |
| `openai` | 真实模型（OpenAI 兼容协议，OpenAI / DeepSeek / 内部网关都可用） |

```bash
# 真实模型
PILOT_LLM_MODE=openai PILOT_LLM_API_KEY=sk-xxx java -jar target/pilot-0.1.0.jar
# 没有 key 也能验证链路
PILOT_LLM_MODE=fixture java -jar target/pilot-0.1.0.jar
```

`mode=openai` 但没配 key 时自动退回 `disabled`，不启动失败、不报错 —— 本地起服务不该依赖外部账号。

### Spring AI 2.x 在项目里的分工

| 能力 | Spring AI 组件 | 本项目怎么用 |
|---|---|---|
| 意图归一调用 | `ChatClient` + `OpenAiChatModel`（`spring-ai-starter-model-openai`） | `SpringAiLlmClient`：`prompt().system().user().options(...)`，请求级 `OpenAiChatOptions` 控制模型 / 温度 / `ResponseFormat.JSON_OBJECT`；连接参数走 `spring.ai.openai.*`；异常统一收敛成 `LlmResult.fail`，无 key 时自动退回 `disabled` |
| 向量化 | `EmbeddingModel`（`spring-ai-starter-model-ollama`，`spring.ai.ollama.embedding.model=bge-m3`） | `OllamaEmbeddingProvider` 包装 `EmbeddingModel`，只保留工程约束：512 条 LRU 缓存、批量一次 `EmbeddingRequest`、`float[]→double[]` 后本地 L2 归一、维度校验、失败降级到哈希向量 |
| 意图归一出参 | `BeanOutputConverter`（Spring AI structured output） | `IntentNormalizer.IntentResult` record 既生成提示词里的 JSON Schema，也负责反序列化；`@Nullable` 字段由 JSpecify 标注为可选，converter 本身宽容，所以 `convert` 前再按同一 schema 做严格校验（多余字段 / 缺字段 / 类型强转一律 `invalid-schema` 拒收） |
| 检索 / 向量库 | 自研 `KnowledgeIndex` 适配 Qdrant（dense + sparse 混合） | Spring AI 2.0.3 的 `QdrantVectorStore` 只支持 dense 单路，无法表达 sparse 关键词通道与「通用切片无 products 限定」的过滤语义，所以混合检索不走 `VectorStore` 实现；`VectorStore` 的 metadata filter 思路（`products / scenes` 下推）在本项目里由 Qdrant payload filter 等价实现 |

JDK 21 + Spring Boot 4.1.3（Spring Framework 7 / Jakarta EE 11 / Tomcat 11）：`@ConfigurationProperties` 记录绑定、`ObjectMapper` 注入已切到 Jackson 3（`tools.jackson.*`），与 Spring AI 2.0.3 同源。

## 可观测：每轮一份 trace

`POST /api/chat` 每处理一轮，都会产出一份轨迹，同时**以单行 JSON 写日志**（`pilot.trace`）并留在内存环形缓冲里。

一条 trace 的数据结构：

```
sessionId → turn → {
  stageBefore / stageAfter / scene / sceneSource    哪一步、场景从哪来（rule / llm / rule-miss:原因）
  route / routeReason / guardHit                    分流与拦截
  retrievals[]  {docId, section, score, bm25, vector, accepted}   召回与是否被阈值采用
  llmCalls[]    {model, promptVersion, tokensIn, tokensOut, latencyMs, ok, note}
  tools[]                                           调了哪些工具
  citationCount / checklistSize / criticalMiss / elapsedMs
}
```

两个设计点值得说：

1. **`retrievals` 记录 `accepted=false` 的命中**。只记 citations 只能知道用了哪几篇，不知道有多少篇明明召回却被阈值挡下 —— 后者才是「引用准确率」的分母。
2. **`sceneSource` 区分失败原因**：`rule-miss:low-confidence` / `rule-miss:call-failed` / `rule-miss:model-unknown` / `rule-miss:invalid-json` / `rule-miss:invalid-schema` / `llm`。这些在运维上的处理完全不同，混成一个「识别失败」就白记了。

字段按 trace → span → generation 的通用层级设计（model / promptVersion / usage / latency），接真模型之后外送观测平台只需加一个出口实现，不用改数据结构。

---

## 运行

```bash
mvn -DskipTests package
java -jar target/pilot-0.1.0.jar
# 打开 http://localhost:8092
```

零外部账号依赖：会话存内存、检索默认内存、工具走本地 JSON、无模型 key 也能跑通全链路（Spring AI starter 已加载，`mode=disabled` 时不发起调用）。
所有能力都在接口后面，换生产实现不改上层：

| 能力 | 本地实现 | 生产实现 |
|---|---|---|
| 模型调用 | `DisabledLlmClient` / `FixtureLlmClient`（`pilot.llm.mode=disabled / fixture`） | `SpringAiLlmClient`：Spring AI `ChatClient` + `OpenAiChatModel`（`spring.ai.openai.*`，OpenAI / DeepSeek / 内部网关等 OpenAI 兼容协议） |
| 会话检查点 | `InMemoryCheckpointStore` | `RedisCheckpointStore`（`pilot.session.store=redis`） |
| 会话互斥 | `LocalSessionMutex`（JVM 内锁） | Redis `SET NX PX`（多实例必须换） |
| 文档检索 | `InMemoryKnowledgeIndex`（BM25 + 向量全量扫描，默认） | `QdrantKnowledgeIndex`（dense + sparse 单库混合 + payload 过滤，主选）；ES kNN 为备选（mapping 见 `src/main/resources/es/`） |
| 向量化 | `HashingEmbedding`（零依赖）/ `OllamaEmbeddingProvider`（Spring AI `EmbeddingModel` → Ollama bge-m3） | 公司统一模型网关（替换 `EmbeddingModel` 实现即可） |
| 客户/产品/接口 | 本地 JSON | 内部客户中心 / 产品中心 / 网关 |

### 当前阶段：模型与外部 API 全部走 Mock

演示/开发阶段不接真实模型和真实业务系统，所有外部依赖都用本地桩顶替，链路与生产一致：

| 外部依赖 | Mock 方式 | 对应配置 |
|---|---|---|
| LLM（意图归一） | `fixture` 预置桩，或 `openai` 模式指向本地模拟网关 `scripts/mock_ai_servers.py`（模拟 OpenAI `/chat/completions`，返回 JSON、usage 与鉴权头） | `PILOT_LLM_MODE=fixture` 或 `openai` + `PILOT_LLM_BASE_URL=http://127.0.0.1:11500/v1` + 任意 `PILOT_LLM_API_KEY` |
| Embedding | 默认 `hash`（零依赖哈希向量）；或 `ollama` 模式指向本地模拟 Ollama（批量返回 8 维归一向量） | `PILOT_EMBED_MODE=ollama PILOT_EMBED_DIM=8 PILOT_EMBED_BASE_URL=http://127.0.0.1:11501` |
| 客户 / 产品 / 接口目录 | `src/main/resources/data/*.json` 本地数据 | 无需配置，生产替换为内部客户中心 / 产品中心 / 网关 |
| 知识检索 | 默认内存索引；或本地 Qdrant 二进制（真实组件，数据是 `docs.json` 的 18 片切片） | `PILOT_INDEX_KIND=memory` / `qdrant` |

一键跑「Mock 模型 + 真实 Spring AI 调用链路」：

```bash
# 终端 1：起本地模拟网关（OpenAI 11500 / Ollama 11501）
python scripts/mock_ai_servers.py
# 终端 2：以 Spring AI 走 mock 网关（检索默认内存 + hash 向量）
PILOT_LLM_MODE=openai PILOT_LLM_API_KEY=mock-key PILOT_LLM_BASE_URL=http://127.0.0.1:11500/v1 \
java -jar target/pilot-0.1.0.jar
```

这条路径验证的是 Spring AI 的真实调用行为（`ChatClient` 消息结构 / `response_format` / 鉴权头 / token 统计 / `EmbeddingModel` 批量请求与维度校验），不是模型效果。后续接真实模型只需换 `PILOT_LLM_BASE_URL + API_KEY + MODEL` 与 `PILOT_EMBED_MODE=ollama`（真实 Ollama 或公司模型网关），代码不动。

实测两条组合（2026-12-15）：

| 组合 | 回归 | 说明 |
|---|---|---|
| Mock LLM + 默认 hash 向量 | **20/20** | 推荐的演示/回归配置；模糊说法会走 `rule-miss:model-unknown` 后追问场景 |
| Mock LLM + Mock Ollama 向量（8 维） | 13/20 | 只用于验证 `EmbeddingModel` 调用链（`provider=spring-ai`、18 条批量、`failures=0`）；Mock 向量是无语义的哈希，会拉低召回，**不要用于回归或演示** |

Mock 网关的意图判定是按关键词模拟的（`scripts/mock_ai_servers.py` 的 `pick_scene`），只覆盖 4 个标准场景；验收真实模型效果需要接真实模型 + 重标 `threshold`。

开 Qdrant 检索（KnowledgeIndex 适配层 REST 直连；Spring AI 的 `QdrantVectorStore` 只支持 dense，混合检索不走它）：

```bash
# 1) 起 Qdrant（本地开发单容器/单二进制即可）
docker run -p 6333:6333 qdrant/qdrant
# 2) 以 qdrant 底座启动；collection 自动创建、启动时幂等同步切片
PILOT_INDEX_KIND=qdrant PILOT_QDRANT_URL=http://127.0.0.1:6333 java -jar target/pilot-0.1.0.jar
```

契约是 `KnowledgeIndex`（`search / kind / embeddingStatus / indexStatus`）：memory、qdrant 两种实现，换底座不动编排与回归用例。几条硬规则：

- **collection schema 校验完整**：已存在集合同时校验 dense 维度、`distance=Cosine`、`sparse` 通道三项，任一不符抛 `CollectionMismatch` 直接启动失败（换 collection 名重建，或显式 `pilot.index.qdrant.recreate-on-start=true`），不静默截断
- **payload schema 启动期把关**：写入前校验知识切片必填字段（`docId/title/section/text/docType` 非空、`docVersion/apiId/effectiveAt` 非 null、`products/scenes` 为集合）；upsert 后回读 `points/count` 核对条数 + 抽样 scroll 校验 payload 字段与类型，不符抛 `SchemaViolation`（同样不降级），结果写进 `/api/index/status` 的 `lastVerification`
- **Qdrant 连不上**：降级到内存检索不阻断对话，`/api/health` 的 `index` 会显示 `memory(degraded)`，`/api/index/status` 写明 `degraded / lastError`
- **启动即对账**：删掉索引里有、知识源已没有的切片（删除同步优先），再按 `UUID(docId#section)` 幂等 upsert
- **阈值按模式标定**：hash / bge-m3 的分数分布不同，`threshold` 不能跨模式复用

开 Redis 会话：

```bash
java -jar target/pilot-0.1.0.jar --pilot.session.store=redis --spring.data.redis.host=127.0.0.1
```

## API

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/chat` | `{sessionId, customerId, message}` → `{reply, stage, citations, transfer, checklist}` |
| GET | `/api/session/{id}` | 会话当前状态（恢复/调试） |
| POST | `/api/session/{id}/reset` | 重置会话 |
| GET | `/api/terms` | 术语表（运营维护用） |
| POST | `/api/eval/regression` | 跑内置 20 条回归用例，返回通过率 |
| GET | `/api/health` | 健康检查（含 `llm`、`index`、`embedding` 当前实现与 `traces` 条数） |
| GET | `/api/index/status` | 索引底座状态：memory / qdrant、是否降级、collection、维度、点位 |
| GET | `/api/embedding/status` | 向量通道状态：hash / ollama、维度、是否降级 |
| GET | `/api/llm/status` | 模型接入方式与降级原因 |
| GET | `/api/trace/{sessionId}` | 该会话逐轮轨迹 |
| GET | `/api/trace/recent?limit=20` | 最近若干轮轨迹 |
| GET | `/api/trace/summary?limit=200` | 汇总：轮次、走模型轮数、转人工数、平均检索分、平均耗时 |
| GET | `/api/debug/search?q=` | 调试检索：看每条切片的分项分数 |

## 回归评测

```bash
curl -s -X POST http://localhost:8092/api/eval/regression
```

20 条用例覆盖：三类贸易方式主路径、口语归一、多轮续接、缺产品、KYB 未完成、
额度不足拆单、报错回流、二次确认建单、四类分流（客服/销售/人工/安全）、引用可回链。

当前 **20/20**。用例是回归资产，不是演示脚本 —— 知识库一改就跑一遍，
分数掉了就是这次改动有问题。

## 工程约定

- **工具只返回结构化结果，不返回自然语言**；自然语言由编排层组装，模型没有编造空间
- **写操作（建工单）二次确认**，先挂起再落库
- **安全不做加权平均**，命中即否决：费率、合规结论、越权查询任一触发就分流
- 每条回答附带免责声明，跨境客户极易把助手说法当成承诺

## 目录

```
src/main/java/com/pb/pilot/
  config/     参数配置（阈值、权重、TTL 都可调，便于用评测集验证调整）
  model/      领域模型
  knowledge/  术语归一 · KnowledgeIndex 契约 · 内存检索 · Qdrant 检索（dense+sparse）· sparse 编码 · 引用映射
  llm/        模型客户端（Spring AI ChatClient · disabled / fixture，均支持降级）· 场景归一
  trace/      逐轮轨迹记录（单行 JSON 日志 + 内存环形缓冲 + 汇总）
  graph/      状态机 · 检查点（内存/Redis）· 会话互斥
  tools/      客户画像 · 产品目录 · 接口清单 · 材料规则 · 工单
  route/      生命周期路由
  guard/      护栏
  service/    请求编排
  api/        REST 接口
  eval/       回归评测执行器
src/main/resources/
  data/       术语表 / 文档切片 / 客户 / 产品 / 接口
  eval/       20 条回归用例
  es/         Elasticsearch mapping（备选底座，当前不落地）
  static/     聊天页
scripts/
  mock_ai_servers.py   本地 Mock 网关：OpenAI 兼容 /chat/completions + Ollama /api/embed
```

## 已知边界

- **模型只在 S1 兜底**：场景识别由规则优先，模型仅处理口语化说法；其余环节全部确定性。
  **当前阶段模型与外部业务 API 统一 Mock**（见「运行」章节）：真实模型服务未经联调（本机无 key），`fixture` 与本地模拟网关验证的是调用、解析、校验与降级链路；`openai` 路径用本地网关验证了 Spring AI `ChatClient` 的鉴权头、system/user 消息、`response_format=json_object`、token 用量与 trace 落库；客户/产品/接口数据来自 `src/main/resources/data/*.json`，不连内部系统
- **Qdrant 只用 hash 向量验证过**：`QdrantKnowledgeIndex` 已在 Qdrant 1.20.3 上跑通（18 切片同步、20/20 回归、删除同步、维度/距离不符启动失败、payload 回读校验、Qdrant 停机降级），并随 Spring Boot 4.1.3 复测通过；真实 bge-m3（1024 维）未联调，Spring AI `EmbeddingModel` 路径仅用本地模拟 Ollama 服务验证了批量请求、维度校验与降级，`threshold` 也未对真实余弦重新标定
- **RAG 维护层只落地了「启动同步」**：幂等的全量 upsert + 删除对账已有；Wiki 源同步、新 collection 校验后切别名、变更自动回归、未命中回流聚合仍在 `DESIGN.md` §5.6 规划中
- `LocalSessionMutex` 只在单实例下成立，多实例必须换 Redis 锁
- trace 只存内存环形缓冲 + 日志，没有做持久化与按维度聚合；落 ELK / ClickHouse 或走 OTLP 外送是按设计预留的下一步
