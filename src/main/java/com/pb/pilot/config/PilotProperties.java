package com.pb.pilot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 平台可调参数。阈值与权重都放在配置里，因为它们是会被回归评测反复调的对象，
 * 硬编码在代码里就无法用「跑一遍评测集」来验证调整是否有效。
 */
@ConfigurationProperties(prefix = "pilot")
public record PilotProperties(Session session, Retrieval retrieval, Embedding embedding,
                              Index index, Llm llm, Trace trace, String disclaimer) {

    public record Session(
            String store,
            Duration ttl,
            Duration lockSeconds,
            int maxTurns,
            int maxSceneLoops,
            Duration hotCacheTtl
    ) {
        public boolean redisEnabled() {
            return "redis".equalsIgnoreCase(store);
        }
    }

    public record Retrieval(
            int topK,
            double threshold,
            double bm25Weight,
            double vectorWeight,
            int embeddingDim
    ) {
    }

    /**
     * 向量通道。<b>dim 必须与模型输出一致</b>：换了模型不改这里，
     * 索引里的旧向量与查询向量不在同一空间，检索会整体错乱且不报错。
     * 这也是为什么接口里要能读出「当前是谁在算」。
     */
    public record Embedding(
            String mode,
            String baseUrl,
            String model,
            int dim,
            Duration timeout
    ) {
        public boolean remote() {
            return "ollama".equalsIgnoreCase(mode);
        }
    }

    /**
     * 检索底座。kind=memory 零依赖跑通全链路；kind=qdrant 用 Qdrant（dense + sparse 单库混合）。
     * collection 按 embedding 维度命名并区分版本：换模型/维度时不复用旧集合，避免「服务正常、答案全错」。
     */
    public record Index(String kind, Qdrant qdrant) {
        public boolean qdrantEnabled() {
            return "qdrant".equalsIgnoreCase(kind);
        }
    }

    public record Qdrant(String url, String apiKey, String collection, boolean recreateOnStart, Duration timeout) {
    }

    /**
     * 模型只做「理解人话」，不做业务判断。三个开关都放在配置里：
     * mode 控制用哪种实现，minConfidence 是不接受低置信判断的下限，
     * promptVersion 会随每次调用写进 trace —— 没有它，改了提示词之后的分数变化无法归因。
     */
    public record Llm(
            String mode,
            String baseUrl,
            String apiKey,
            String model,
            double temperature,
            Duration timeout,
            boolean jsonMode,
            String promptVersion,
            double minConfidence
    ) {
    }

    public record Trace(int recentLimit) {
    }
}
