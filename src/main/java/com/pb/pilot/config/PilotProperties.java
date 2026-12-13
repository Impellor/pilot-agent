package com.pb.pilot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 平台可调参数。阈值与权重都放在配置里，因为它们是会被回归评测反复调的对象，
 * 硬编码在代码里就无法用「跑一遍评测集」来验证调整是否有效。
 */
@ConfigurationProperties(prefix = "pilot")
public record PilotProperties(Session session, Retrieval retrieval, Llm llm, Trace trace, String disclaimer) {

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

    public record Trace(int recentLimit, Langfuse langfuse) {
    }

    /**
     * 轨迹外送配置。enabled=false 或密钥缺失时自动降级为空实现，
     * 与模型「无 key 自动降级」同一原则：本地开发不该被外部账号挡住。
     * authUser 只在自建网关用「project id 当用户名」时覆盖，默认用 public-key。
     */
    public record Langfuse(
            boolean enabled,
            String host,
            String publicKey,
            String secretKey,
            String authUser,
            int batchSize,
            Duration flushInterval,
            Duration timeout
    ) {
    }
}
