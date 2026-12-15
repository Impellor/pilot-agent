package com.pb.pilot.knowledge;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 知识检索契约：领域输入（query + 过滤集合 + topK）→ 领域输出（切片 + 融合分 + 分项分）。
 *
 * <p>接口里不出现任何后端概念（ES Query DSL / Qdrant Filter 都在实现内部翻译），
 * 这样换底座只新增一个实现，编排层、引用映射、回归用例一行不改。
 *
 * <p>实现：
 * <ul>
 *   <li>{@link InMemoryKnowledgeIndex}：零依赖，BM25 + 向量全量扫描，默认</li>
 *   <li>{@link QdrantKnowledgeIndex}：生产底座，dense + sparse 单库混合、payload 过滤</li>
 *   <li>{@link FallbackKnowledgeIndex}：Qdrant 不可用时的降级外壳，状态里必须标明 degraded</li>
 * </ul>
 */
public interface KnowledgeIndex {

    List<Scored> search(String query, Set<String> products, Set<String> scenes, int topK);

    /** 当前实际提供服务的实现：memory / qdrant（降级时带 degraded 标记） */
    String kind();

    /** 向量通道当前是谁在算：hash / ollama:bge-m3 */
    String embeddingKind();

    /** 向量通道状态：kind / dim / degraded / lastError 等，供 /api/embedding/status */
    Map<String, Object> embeddingStatus();

    /** 索引层状态：实现、语料数、是否降级、原因，供 /api/index/status 与 /api/health */
    Map<String, Object> indexStatus();

    int corpusSize();

    /**
     * 一条命中。{@code bm25Score} 在 memory 模式下是 BM25 原始分；在 qdrant 模式下是 sparse 内积
     * （应用侧写入的 BM25F 权重与查询稀疏向量的点积）。两者都经 {@code s/(s+4)} 饱和归一后参与融合，
     * 因此融合公式 {@code 0.4 * keyword_norm + 0.6 * cos} 不变。{@code vectorScore} 都是余弦（截到 [0,1]）。
     */
    record Scored(DocChunk chunk, double score, double bm25Score, double vectorScore) {
    }
}
