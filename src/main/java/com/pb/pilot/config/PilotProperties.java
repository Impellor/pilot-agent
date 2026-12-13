package com.pb.pilot.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 平台可调参数。阈值与权重都放在配置里，因为它们是会被回归评测反复调的对象，
 * 硬编码在代码里就无法用「跑一遍评测集」来验证调整是否有效。
 */
@ConfigurationProperties(prefix = "pilot")
public record PilotProperties(Session session, Retrieval retrieval, String disclaimer) {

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
}
