package com.pb.pilot.knowledge;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 降级外壳：主实现（Qdrant）初始化失败或运行中报错时回落到内存实现，不阻断对话。
 *
 * <p>与 embedding 降级同一条原则：<b>可以降级，但必须让人看得出来降级了</b>。
 * 所以 {@link #kind()} 会带 {@code (degraded)}，{@link #indexStatus()} 里写明
 * {@code degraded / lastError / impl}，运营不会把「内存模式在跑」当成「向量库在工作」。
 *
 * <p>运行期失败一次后，本进程<b>固定</b>走内存实现（粘性降级），不自动切回：
 * 同一个进程里两种检索口径来回切换，分数与 trace 都没法归因；恢复靠重启并看健康检查。
 *
 * <p>两类错误不走降级、直接让启动失败（由 KnowledgeConfig 透传）：
 * collection 维度不符（{@link QdrantKnowledgeIndex.CollectionMismatch}）与
 * embedding 维度不符（{@link OllamaEmbeddingProvider.DimMismatch}）——那是部署错误，不是可用性问题。
 */
public class FallbackKnowledgeIndex implements KnowledgeIndex {

    private static final Logger log = LoggerFactory.getLogger(FallbackKnowledgeIndex.class);

    private final KnowledgeIndex primary;
    private final KnowledgeIndex fallback;
    private final String initError;
    private final AtomicLong runtimeFailures = new AtomicLong();
    private volatile String lastError;

    public FallbackKnowledgeIndex(KnowledgeIndex primary, KnowledgeIndex fallback, String initError) {
        this.primary = primary;
        this.fallback = fallback;
        this.initError = initError;
        this.lastError = initError;
    }

    private boolean degraded() {
        return primary == null || runtimeFailures.get() > 0;
    }

    private KnowledgeIndex active() {
        return degraded() ? fallback : primary;
    }

    @Override
    public List<Scored> search(String query, Set<String> products, Set<String> scenes, int topK) {
        if (degraded()) {
            return fallback.search(query, products, scenes, topK);
        }
        try {
            return primary.search(query, products, scenes, topK);
        } catch (RuntimeException e) {
            runtimeFailures.incrementAndGet();
            lastError = shortMsg(e);
            log.warn("Qdrant 检索失败，本进程降级到内存检索（重启后重试 Qdrant）：{}", lastError);
            return fallback.search(query, products, scenes, topK);
        }
    }

    @Override
    public String kind() {
        String base = primary == null ? fallback.kind() : primary.kind();
        return degraded() ? base + "(degraded)" : base;
    }

    @Override
    public String embeddingKind() {
        return active().embeddingKind();
    }

    @Override
    public Map<String, Object> embeddingStatus() {
        Map<String, Object> status = new LinkedHashMap<>(active().embeddingStatus());
        if (degraded() && primary != null && Boolean.FALSE.equals(status.get("degraded"))) {
            status.put("degraded", true);
            status.put("lastError", lastError);
        }
        return status;
    }

    @Override
    public Map<String, Object> indexStatus() {
        Map<String, Object> body = new LinkedHashMap<>();
        if (primary != null && !degraded()) {
            body.putAll(primary.indexStatus());
        } else {
            body.put("requested", primary == null ? "qdrant" : primary.kind());
            body.put("impl", fallback.kind());
            body.put("points", fallback.corpusSize());
            body.put("note", "主实现不可用，当前由内存检索提供服务");
        }
        body.put("kind", kind());
        body.put("degraded", degraded());
        body.put("initError", initError);
        body.put("runtimeFailures", runtimeFailures.get());
        body.put("lastError", lastError);
        body.put("fallback", fallback.kind());
        return body;
    }

    @Override
    public int corpusSize() {
        return active().corpusSize();
    }

    private static String shortMsg(Throwable e) {
        String m = e.getMessage();
        String s = m == null || m.isBlank() ? e.getClass().getSimpleName() : e.getClass().getSimpleName() + ": " + m;
        return s.length() > 200 ? s.substring(0, 200) + "..." : s;
    }
}
