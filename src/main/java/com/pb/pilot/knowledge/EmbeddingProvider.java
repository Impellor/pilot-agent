package com.pb.pilot.knowledge;

import java.util.ArrayList;
import java.util.List;

/**
 * 向量化通道的抽象。
 *
 * <p>接口在这里的意义：生产环境换成真实 embedding 模型（Ollama 本地 / 公司统一模型网关）时，
 * 只替换实现，检索融合逻辑与阈值策略一行都不用改。两条实现：
 * {@link HashingEmbedding}（零依赖降级）与 {@link OllamaEmbeddingProvider}（真实语义）。
 */
public interface EmbeddingProvider {

    double[] embed(String text);

    int dim();

    /**
     * 批量向量化。文档切片在启动时一次算完，逐条发 HTTP 会把启动时间拖成分钟级，
     * 所以批量是接口的一等能力，而不是调用方的循环。
     */
    default List<double[]> embedAll(List<String> texts) {
        List<double[]> out = new ArrayList<>(texts.size());
        for (String t : texts) {
            out.add(embed(t));
        }
        return out;
    }

    /** 给 /api/health 与状态接口用：这条通道现在到底是谁在算 */
    default String kind() {
        return "unknown";
    }
}
