package com.pb.pilot.knowledge;

import com.pb.pilot.config.PilotProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 混合检索：BM25 关键词 + 向量语义，两路合并后按产品与场景过滤重排。
 *
 * <p>融合公式 {0.4 * bm25_norm + 0.6 * cos}，其中 bm25_norm 用饱和函数
 * {@code bm25 / (bm25 + k)} 而非 min-max 归一。原因很实际：min-max 会把候选里
 * 最差的那条拉成 0、最好的那条拉成 1，于是「最高分」永远是 1.0，
 * 设计文档里「检索最高分 < 阈值则转人工」这条护栏就永远不会触发了。
 */
@Component
public class HybridRetriever {

    /** BM25 饱和常数：单条强命中约 0.8，弱命中约 0.3 */
    private static final double BM25_SATURATION = 4.0;
    private static final double VECTOR_FLOOR = 0.06;

    private final List<DocChunk> chunks;
    private final Bm25Index bm25;
    private final EmbeddingProvider embedding;
    private final List<double[]> vectors;
    private final double bm25Weight;
    private final double vectorWeight;

    public HybridRetriever(DocStore store, PilotProperties props) {
        this.chunks = store.all();
        this.bm25 = new Bm25Index(chunks);
        EmbeddingProvider hash = new HashingEmbedding(props.retrieval().embeddingDim(), bm25::idf);
        this.embedding = props.embedding() != null && props.embedding().remote()
                ? new OllamaEmbeddingProvider(props.embedding(), hash)
                : hash;
        this.vectors = embedding.embedAll(chunks.stream().map(DocChunk::indexText).toList());
        this.bm25Weight = props.retrieval().bm25Weight();
        this.vectorWeight = props.retrieval().vectorWeight();
    }

    /** 向量通道当前是谁在算、有没有在降级 —— 与模型一样，不能把降级当能力 */
    public Map<String, Object> embeddingStatus() {
        if (embedding instanceof OllamaEmbeddingProvider remote) {
            return remote.status();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("kind", embedding.kind());
        body.put("dim", embedding.dim());
        body.put("degraded", false);
        body.put("note", "哈希向量：只验流程与融合逻辑，不具备语义泛化能力");
        return body;
    }

    public String embeddingKind() {
        return embedding.kind();
    }

    public record Scored(DocChunk chunk, double score, double bm25Score, double vectorScore) {
    }

    public List<Scored> search(String query, Set<String> products, Set<String> scenes, int topK) {
        List<String> tokens = Tokenizer.tokenize(query);
        if (tokens.isEmpty()) {
            return List.of();
        }
        double[] qVec = embedding.embed(query);

        List<Scored> scored = new ArrayList<>();
        for (int i = 0; i < chunks.size(); i++) {
            DocChunk chunk = chunks.get(i);
            if (!chunk.matchesProducts(products) || !chunk.matchesScenes(scenes)) {
                continue;
            }
            double bm25Raw = bm25.score(i, tokens);
            double vectorScore = VectorMath.cosine(vectors.get(i), qVec);
            if (bm25Raw <= 0 && vectorScore < VECTOR_FLOOR) {
                continue;
            }
            double bm25Norm = bm25Raw / (bm25Raw + BM25_SATURATION);
            double fused = bm25Weight * bm25Norm + vectorWeight * vectorScore;
            scored.add(new Scored(chunk, fused, bm25Raw, vectorScore));
        }
        scored.sort((a, b) -> Double.compare(b.score(), a.score()));
        return scored.size() > topK ? scored.subList(0, topK) : scored;
    }

    public int corpusSize() {
        return chunks.size();
    }
}
