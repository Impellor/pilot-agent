package com.pb.pilot.knowledge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pb.pilot.config.PilotProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 真实语义向量通道：调 Ollama 的 {@code POST /api/embed}（默认模型 bge-m3，1024 维）。
 *
 * <p>三条约束来自实际故障模式，不是防御性编程：
 * <ol>
 *   <li><b>失败必须降级</b>：embedding 服务挂了不能连带对话挂掉。降级到哈希实现后
 *       语义能力归零，但检索仍有词面能力，比 500 强。</li>
 *   <li><b>归一化在本地做</b>：模型输出是否已归一化取决于模型，不能假设。
 *       统一走 {@link VectorMath#l2}，两条实现的口径才一致。</li>
 *   <li><b>维度必须校验</b>：模型换了而配置没改，返回维度与索引不符时直接报错暴露，
 *       不静默截断 —— 静默截断就是「服务正常、答案全错」的典型成因。</li>
 * </ol>
 */
public class OllamaEmbeddingProvider implements EmbeddingProvider {

    private static final Logger log = LoggerFactory.getLogger(OllamaEmbeddingProvider.class);
    private static final int CACHE_LIMIT = 512;

    private final HttpClient http;
    private final ObjectMapper mapper = new ObjectMapper();
    private final String url;
    private final String model;
    private final Duration timeout;
    private final int expectedDim;
    private final EmbeddingProvider fallback;

    /** 查询向量缓存：同一句话在一轮里会被多个节点复用，少发一次 HTTP 就是几十毫秒 */
    private final Map<String, double[]> cache = new LinkedHashMap<>(64, 0.75f, true);

    private final AtomicLong calls = new AtomicLong();
    private final AtomicLong failures = new AtomicLong();
    private final AtomicLong totalMs = new AtomicLong();
    private volatile String lastError;
    private volatile int dim;

    public OllamaEmbeddingProvider(PilotProperties.Embedding cfg, EmbeddingProvider fallback) {
        this.url = trimSlash(cfg.baseUrl()) + "/api/embed";
        this.model = cfg.model();
        this.timeout = cfg.timeout() == null ? Duration.ofSeconds(10) : cfg.timeout();
        this.expectedDim = cfg.dim();
        this.dim = cfg.dim();
        this.fallback = fallback;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    }

    @Override
    public String kind() {
        return "ollama:" + model;
    }

    @Override
    public int dim() {
        return dim;
    }

    @Override
    public double[] embed(String text) {
        List<double[]> one = embedAll(List.of(text));
        return one.get(0);
    }

    @Override
    public List<double[]> embedAll(List<String> texts) {
        if (texts.isEmpty()) {
            return List.of();
        }
        List<double[]> out = new ArrayList<>(texts.size());
        List<String> missing = new ArrayList<>();
        List<Integer> slots = new ArrayList<>();
        synchronized (cache) {
            for (int i = 0; i < texts.size(); i++) {
                double[] hit = cache.get(texts.get(i));
                if (hit != null) {
                    out.add(hit);
                } else {
                    out.add(null);
                    missing.add(texts.get(i));
                    slots.add(i);
                }
            }
        }
        if (missing.isEmpty()) {
            return out;
        }
        List<double[]> fetched = callModel(missing);
        synchronized (cache) {
            for (int k = 0; k < slots.size(); k++) {
                int slot = slots.get(k);
                double[] vec = fetched.get(k);
                out.set(slot, vec);
                cache.put(missing.get(k), vec);
            }
            while (cache.size() > CACHE_LIMIT) {
                String eldest = cache.keySet().iterator().next();
                cache.remove(eldest);
            }
        }
        return out;
    }

    private List<double[]> callModel(List<String> texts) {
        long started = System.nanoTime();
        calls.incrementAndGet();
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", model);
            body.put("input", texts);
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(timeout)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new IllegalStateException("HTTP " + response.statusCode() + " " + cut(response.body()));
            }
            JsonNode root = mapper.readTree(response.body());
            JsonNode arr = root.path("embeddings");
            if (!arr.isArray() || arr.size() != texts.size()) {
                throw new IllegalStateException("返回条数不符: " + arr.size() + "/" + texts.size());
            }
            List<double[]> vectors = new ArrayList<>(arr.size());
            for (JsonNode node : arr) {
                double[] vec = new double[node.size()];
                for (int i = 0; i < node.size(); i++) {
                    vec[i] = node.get(i).asDouble();
                }
                checkDim(vec.length);
                vectors.add(VectorMath.l2(vec));
            }
            totalMs.addAndGet((System.nanoTime() - started) / 1_000_000);
            return vectors;
        } catch (DimMismatch e) {
            // 维度不符不能降级：降级会把「索引与查询不在同一空间」这个致命错误伪装成正常服务
            throw e;
        } catch (Exception e) {
            failures.incrementAndGet();
            String detail = e.getMessage() != null ? e.getMessage()
                    : (e.getCause() != null ? e.getCause().toString() : "");
            lastError = cut(detail.isEmpty() ? e.getClass().getSimpleName()
                    : e.getClass().getSimpleName() + ": " + detail);
            log.warn("embedding 调用失败，本轮降级到哈希向量: {}", lastError);
            List<double[]> out = new ArrayList<>(texts.size());
            for (String t : texts) {
                out.add(fallback.embed(t));
            }
            return out;
        }
    }

    private void checkDim(int actual) {
        if (actual == dim) {
            return;
        }
        if (expectedDim > 0 && actual != expectedDim) {
            throw new DimMismatch(
                    "维度不符：模型返回 " + actual + " 维，配置写的是 " + expectedDim
                            + "。换模型必须同时改配置并重建索引，否则旧向量与新向量不在同一空间");
        }
        log.info("embedding 维度自适应为 {}", actual);
        this.dim = actual;
    }

    /** 配置与模型输出不一致：属于部署错误，必须让启动直接失败 */
    public static class DimMismatch extends RuntimeException {
        public DimMismatch(String message) {
            super(message);
        }
    }

    /** 状态要能回答「现在是真模型还是降级中」，这是把降级当能力的前置条件 */
    public Map<String, Object> status() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("kind", kind());
        body.put("dim", dim);
        body.put("endpoint", url);
        body.put("calls", calls.get());
        body.put("failures", failures.get());
        body.put("avgMs", calls.get() == 0 ? 0 : (double) totalMs.get() / calls.get());
        body.put("fallback", fallback.kind());
        body.put("degraded", failures.get() > 0);
        body.put("lastError", lastError);
        return body;
    }

    private static String trimSlash(String base) {
        return base != null && base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }

    private static String cut(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > 160 ? s.substring(0, 160) + "..." : s;
    }
}
