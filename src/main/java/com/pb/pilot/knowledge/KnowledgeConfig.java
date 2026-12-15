package com.pb.pilot.knowledge;

import com.pb.pilot.config.PilotProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

/**
 * 检索底座装配：按 {@code pilot.index.kind} 选择 memory / qdrant。
 *
 * <p>装配规则：
 * <ul>
 *   <li>memory（默认）：零依赖，直接跑</li>
 *   <li>qdrant：可用则用 Qdrant；连接失败/初始化失败 → 降级到内存并标记 degraded</li>
 *   <li>维度/schema 不符（collection 或 embedding）→ 直接启动失败，不降级：
 *       降级会把「索引与查询不在同一空间」这种部署错误伪装成正常服务</li>
 *   <li>知识切片/回读 payload 不符合 schema → 同样直接启动失败（{@code SchemaViolation}）</li>
 * </ul>
 *
 * <p>向量模型统一来自 Spring AI 的 {@link EmbeddingModel}（Ollama starter 自动配置），
 * {@code pilot.embedding.mode=hash} 时不调用它，只用零依赖的哈希向量。
 */
@Configuration
public class KnowledgeConfig {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeConfig.class);

    @Bean
    public KnowledgeIndex knowledgeIndex(DocStore store, PilotProperties props, ObjectMapper mapper,
                                         EmbeddingModel embeddingModel) {
        InMemoryKnowledgeIndex memory = new InMemoryKnowledgeIndex(store.all(), props, embeddingModel);
        PilotProperties.Index index = props.index();
        if (index == null || !index.qdrantEnabled()) {
            log.info("检索底座：memory（BM25 + 向量全量扫描）");
            return memory;
        }
        try {
            QdrantKnowledgeIndex qdrant = new QdrantKnowledgeIndex(store.all(), props, mapper, embeddingModel);
            log.info("检索底座：qdrant collection={} embedding={}", index.qdrant().collection(), qdrant.embeddingKind());
            return new FallbackKnowledgeIndex(qdrant, memory, null);
        } catch (QdrantKnowledgeIndex.CollectionMismatch | QdrantKnowledgeIndex.SchemaViolation
                 | OllamaEmbeddingProvider.DimMismatch e) {
            throw e;
        } catch (RuntimeException e) {
            log.warn("Qdrant 初始化失败，降级为内存检索：{}", e.getMessage());
            return new FallbackKnowledgeIndex(null, memory, e.getMessage());
        }
    }
}
