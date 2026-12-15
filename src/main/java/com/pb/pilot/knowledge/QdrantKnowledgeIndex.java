package com.pb.pilot.knowledge;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.pb.pilot.config.PilotProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Qdrant 检索实现：dense + sparse 单库混合，payload 过滤，REST 直连（零新增依赖，走 java.net.http）。
 *
 * <p>集合 schema（collection 名见 {@code pilot.index.qdrant.collection}）：
 * <pre>
 *   vectors.dense : size = embedding 维度（bge-m3 1024 / hash 256），distance = Cosine
 *   vectors.sparse: 应用侧 BM25F 权重（见 {@link SparseEncoder}）
 *   payload       : docId, docVersion, title, section, text, docType, apiId, effectiveAt, products[], scenes[]
 *   point id      : UUID(docId#section)，幂等 upsert，重复同步不产生重复点
 * </pre>
 *
 * <p>三条硬约束（与 embedding 通道同一套哲学）：
 * <ol>
 *   <li><b>维度不符不静默处理</b>：collection 维度与当前 embedding 不一致时抛 {@link CollectionMismatch}，
 *       要么换 collection 名重建，要么显式开 {@code recreate-on-start}；静默写入就是「服务正常、答案全错」。</li>
 *   <li><b>降级向量不落库</b>：Ollama 调用失败会静默回退到 256 维哈希向量，若与集合维度不符直接拒绝写入。</li>
 *   <li><b>删除同步优先</b>：同步时先删「索引里有、知识源已没有」的 point，再 upsert 全量——
 *       残留已下线的规则比索引滞后更危险。</li>
 * </ol>
 *
 * <p>融合仍在 Java 侧完成：两路各取候选，沿用 {@code 0.4 * sat(keyword) + 0.6 * cos}，
 * 所以阈值语义与 memory 模式尽量接近；换 embedding 后阈值仍须按模式重新标定。
 */
public class QdrantKnowledgeIndex implements KnowledgeIndex {

    private static final Logger log = LoggerFactory.getLogger(QdrantKnowledgeIndex.class);

    private static final String DENSE = "dense";
    private static final String SPARSE = "sparse";
    private static final double BM25_SATURATION = 4.0;
    private static final double VECTOR_FLOOR = 0.06;
    private static final int UPSERT_BATCH = 64;
    private static final int SCROLL_PAGE = 256;

    private final String baseUrl;
    private final String collection;
    private final String apiKey;
    private final Duration timeout;
    private final HttpClient http;
    private final ObjectMapper mapper;
    private final List<DocChunk> chunks;
    private final EmbeddingProvider embedding;
    private final SparseEncoder encoder;
    private final List<SparseEncoder.Encoded> sparseVectors;
    private final int dim;
    private final double keywordWeight;
    private final double vectorWeight;
    private final boolean recreateOnStart;

    private volatile int syncedPoints;

    public QdrantKnowledgeIndex(List<DocChunk> chunks, PilotProperties props, ObjectMapper mapper,
                                EmbeddingModel embeddingModel) {
        PilotProperties.Qdrant cfg = props.index().qdrant();
        this.chunks = chunks;
        this.mapper = mapper;
        this.encoder = new SparseEncoder(chunks);
        this.sparseVectors = encoder.encodeAll(chunks);
        EmbeddingProvider hash = new HashingEmbedding(props.retrieval().embeddingDim(), encoder::idf);
        this.embedding = props.embedding() != null && props.embedding().remote()
                ? new OllamaEmbeddingProvider(embeddingModel, props.embedding(), hash)
                : hash;
        this.dim = embedding.dim();
        this.baseUrl = trimSlash(cfg.url());
        this.collection = cfg.collection();
        this.apiKey = cfg.apiKey();
        this.timeout = cfg.timeout() == null ? Duration.ofSeconds(10) : cfg.timeout();
        this.recreateOnStart = cfg.recreateOnStart();
        this.keywordWeight = props.retrieval().bm25Weight();
        this.vectorWeight = props.retrieval().vectorWeight();
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        sync();
    }

    // ---------------------------------------------------------------- 同步（建集合 / 对账 / 幂等写入）

    /**
     * 启动同步：确保集合存在且 schema 匹配 → 删除知识源已不存在的 point → 全量幂等 upsert。
     * 不做「只增不删」，因为知识源删掉的文档若留在索引里，会被当成有效规则引用出去。
     */
    private void sync() {
        List<double[]> dense = embedding.embedAll(chunks.stream().map(DocChunk::indexText).toList());
        for (double[] v : dense) {
            if (v.length != dim) {
                throw new IllegalStateException("向量维度 " + v.length + " 与集合维度 " + dim
                        + " 不一致（embedding 通道可能已降级），拒绝写入 Qdrant");
            }
        }

        JsonNode info = call("GET", "/collections/" + collection, null);
        if (info != null) {
            int existingDim = info.path("result").path("config").path("params")
                    .path("vectors").path(DENSE).path("size").asInt(-1);
            boolean hasSparse = info.path("result").path("config").path("params")
                    .path("sparse_vectors").has(SPARSE);
            if (existingDim != dim || !hasSparse) {
                if (!recreateOnStart) {
                    throw new CollectionMismatch("collection「" + collection + "」现有 dense 维度 " + existingDim
                            + (hasSparse ? "" : "、缺少 sparse 通道") + "，当前 embedding（" + embedding.kind()
                            + "）为 " + dim + " 维。请换新 collection 名重建索引（如 " + collection + "_" + dim
                            + "），或显式开启 pilot.index.qdrant.recreate-on-start=true 后重启");
                }
                log.warn("collection「{}」schema 不匹配（现有 {} 维 / 需要 {} 维），按配置重建", collection, existingDim, dim);
                call("DELETE", "/collections/" + collection, null);
                info = null;
            }
        }
        if (info == null) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("vectors", Map.of(DENSE, Map.of("size", dim, "distance", "Cosine")));
            body.put("sparse_vectors", Map.of(SPARSE, Map.of()));
            call("PUT", "/collections/" + collection, body);
            log.info("已创建 Qdrant collection「{}」：dense {} 维 Cosine + sparse", collection, dim);
        }

        Set<String> wanted = new LinkedHashSet<>();
        for (DocChunk chunk : chunks) {
            wanted.add(pointId(chunk));
        }
        List<String> stale = scrollIds().stream().filter(id -> !wanted.contains(id)).toList();
        if (!stale.isEmpty()) {
            call("POST", "/collections/" + collection + "/points/delete?wait=true", Map.of("points", stale));
            log.info("删除索引中已下线切片 {} 条（知识源已不存在）", stale.size());
        }
        upsert(dense);
        this.syncedPoints = wanted.size();
    }

    private void upsert(List<double[]> dense) {
        for (int from = 0; from < chunks.size(); from += UPSERT_BATCH) {
            int to = Math.min(from + UPSERT_BATCH, chunks.size());
            List<Map<String, Object>> points = new ArrayList<>(to - from);
            for (int i = from; i < to; i++) {
                DocChunk chunk = chunks.get(i);
                SparseEncoder.Encoded sparse = sparseVectors.get(i);
                Map<String, Object> vector = new LinkedHashMap<>();
                vector.put(DENSE, toList(dense.get(i)));
                Map<String, Object> sparseBody = new LinkedHashMap<>();
                sparseBody.put("indices", toIntList(sparse.indices()));
                sparseBody.put("values", toDoubleList(sparse.values()));
                vector.put(SPARSE, sparseBody);
                Map<String, Object> point = new LinkedHashMap<>();
                point.put("id", pointId(chunk));
                point.put("vector", vector);
                point.put("payload", payload(chunk));
                points.add(point);
            }
            call("PUT", "/collections/" + collection + "/points?wait=true", Map.of("points", points));
        }
        log.info("Qdrant 同步完成：{} 个切片 upsert 到「{}」", chunks.size(), collection);
    }

    private Set<String> scrollIds() {
        Set<String> ids = new LinkedHashSet<>();
        JsonNode offset = null;
        while (true) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("limit", SCROLL_PAGE);
            body.put("with_payload", false);
            body.put("with_vector", false);
            if (offset != null && !offset.isNull()) {
                body.put("offset", offset.asText());
            }
            JsonNode root = call("POST", "/collections/" + collection + "/points/scroll", body);
            JsonNode result = root == null ? null : root.path("result");
            if (result == null || result.isMissingNode()) {
                break;
            }
            for (JsonNode p : result.path("points")) {
                ids.add(p.path("id").asText());
            }
            JsonNode next = result.path("next_page_offset");
            if (next.isMissingNode() || next.isNull() || next.asText().isBlank()) {
                break;
            }
            offset = next;
        }
        return ids;
    }

    // ---------------------------------------------------------------- 检索

    @Override
    public List<Scored> search(String query, Set<String> products, Set<String> scenes, int topK) {
        List<String> tokens = Tokenizer.tokenize(query);
        if (tokens.isEmpty()) {
            return List.of();
        }
        double[] qDense;
        try {
            qDense = embedding.embed(query);
        } catch (RuntimeException e) {
            throw new IllegalStateException("查询向量化失败：" + e.getMessage(), e);
        }
        if (qDense.length != dim) {
            throw new IllegalStateException("查询向量维度 " + qDense.length + " 与集合维度 " + dim
                    + " 不符（向量通道已降级为哈希），本次检索拒绝执行并交由降级路径处理");
        }

        int limit = Math.max(topK * 5, 20);
        Map<String, Object> filter = buildFilter(products, scenes);
        Map<String, Candidate> merged = new LinkedHashMap<>();

        Map<String, Object> denseBody = new LinkedHashMap<>();
        denseBody.put("query", toList(qDense));
        denseBody.put("using", DENSE);
        denseBody.put("limit", limit);
        denseBody.put("with_payload", true);
        if (filter != null) {
            denseBody.put("filter", filter);
        }
        for (JsonNode point : points(post("/collections/" + collection + "/points/query", denseBody))) {
            Candidate c = candidate(merged, point);
            if (c != null) {
                c.dense = Math.max(point.path("score").asDouble(0.0), 0.0);
            }
        }

        SparseEncoder.Encoded qSparse = encoder.encodeQuery(query);
        if (qSparse.indices().length > 0) {
            Map<String, Object> sparseQuery = new LinkedHashMap<>();
            sparseQuery.put("indices", toIntList(qSparse.indices()));
            sparseQuery.put("values", toDoubleList(qSparse.values()));
            Map<String, Object> sparseBody = new LinkedHashMap<>();
            sparseBody.put("query", sparseQuery);
            sparseBody.put("using", SPARSE);
            sparseBody.put("limit", limit);
            sparseBody.put("with_payload", true);
            if (filter != null) {
                sparseBody.put("filter", filter);
            }
            for (JsonNode point : points(post("/collections/" + collection + "/points/query", sparseBody))) {
                Candidate c = candidate(merged, point);
                if (c != null) {
                    c.sparse = Math.max(point.path("score").asDouble(0.0), 0.0);
                }
            }
        }

        List<Scored> scored = new ArrayList<>();
        for (Candidate c : merged.values()) {
            if (c.sparse <= 0 && c.dense < VECTOR_FLOOR) {
                continue;
            }
            double keywordNorm = c.sparse / (c.sparse + BM25_SATURATION);
            double fused = keywordWeight * keywordNorm + vectorWeight * c.dense;
            scored.add(new Scored(c.chunk, fused, c.sparse, c.dense));
        }
        scored.sort((a, b) -> Double.compare(b.score(), a.score()));
        return scored.size() > topK ? scored.subList(0, topK) : scored;
    }

    private static final class Candidate {
        private DocChunk chunk;
        private double dense;
        private double sparse;
    }

    private Candidate candidate(Map<String, Candidate> merged, JsonNode point) {
        JsonNode payload = point.path("payload");
        if (payload.isMissingNode() || payload.isEmpty()) {
            return null;
        }
        String id = point.path("id").asText();
        Candidate c = merged.get(id);
        if (c == null) {
            DocChunk chunk = toChunk(payload);
            if (chunk == null) {
                return null;
            }
            c = new Candidate();
            c.chunk = chunk;
            merged.put(id, c);
        }
        return c;
    }

    /**
     * 领域过滤（products / scenes）→ Qdrant Filter。
     *
     * <p>关键点：products/scenes 为空的切片是「通用切片」（如报错码对照、材料格式要求），
     * 语义与内存实现 {@code matchesProducts} 一致 —— 空集合代表不过滤、恒匹配。
     * 所以每一维是 should 组：{@code 命中集合 any} OR {@code 字段为空}。
     * 只写 match any 会把通用切片全部漏掉，导致「常见报错码」「材料格式」这类文档检索不到。
     */
    private Map<String, Object> buildFilter(Set<String> products, Set<String> scenes) {
        List<Map<String, Object>> must = new ArrayList<>();
        if (products != null && !products.isEmpty()) {
            must.add(Map.of("should", List.of(
                    Map.of("key", "products", "match", Map.of("any", new ArrayList<>(products))),
                    Map.of("is_empty", Map.of("key", "products"))
            )));
        }
        if (scenes != null && !scenes.isEmpty()) {
            must.add(Map.of("should", List.of(
                    Map.of("key", "scenes", "match", Map.of("any", new ArrayList<>(scenes))),
                    Map.of("is_empty", Map.of("key", "scenes"))
            )));
        }
        return must.isEmpty() ? null : Map.of("must", must);
    }

    private static Map<String, Object> payload(DocChunk chunk) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("ref", chunk.docId() + "#" + chunk.section());
        p.put("docId", nvl(chunk.docId()));
        p.put("docVersion", nvl(chunk.docVersion()));
        p.put("title", nvl(chunk.title()));
        p.put("section", nvl(chunk.section()));
        p.put("text", nvl(chunk.text()));
        p.put("docType", nvl(chunk.docType()));
        p.put("apiId", nvl(chunk.apiId()));
        p.put("effectiveAt", nvl(chunk.effectiveAt()));
        p.put("products", chunk.products() == null ? List.of() : new ArrayList<>(chunk.products()));
        p.put("scenes", chunk.scenes() == null ? List.of() : new ArrayList<>(chunk.scenes()));
        return p;
    }

    private static DocChunk toChunk(JsonNode p) {
        String docId = p.path("docId").asText("");
        String section = p.path("section").asText("");
        if (docId.isBlank()) {
            return null;
        }
        Set<String> products = new LinkedHashSet<>();
        p.path("products").forEach(n -> products.add(n.asText()));
        Set<String> scenes = new LinkedHashSet<>();
        p.path("scenes").forEach(n -> scenes.add(n.asText()));
        return new DocChunk(docId, p.path("docVersion").asText(""), p.path("title").asText(""), section,
                p.path("text").asText(""), p.path("docType").asText(""), p.path("apiId").asText(""),
                p.path("effectiveAt").asText(""), products, scenes);
    }

    private static String pointId(DocChunk chunk) {
        return UUID.nameUUIDFromBytes((chunk.docId() + "#" + chunk.section()).getBytes(StandardCharsets.UTF_8)).toString();
    }

    // ---------------------------------------------------------------- HTTP

    private JsonNode post(String path, Object body) {
        return call("POST", path, body);
    }

    private JsonNode call(String method, String path, Object body) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .timeout(timeout)
                    .header("Content-Type", "application/json");
            if (apiKey != null && !apiKey.isBlank()) {
                builder.header("api-key", apiKey);
            }
            HttpRequest.BodyPublisher publisher = body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body), StandardCharsets.UTF_8);
            HttpRequest request = builder.method(method, publisher).build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() == 404) {
                return null;
            }
            if (response.statusCode() >= 300) {
                throw new IllegalStateException("Qdrant " + method + " " + path + " → HTTP "
                        + response.statusCode() + " " + cut(response.body()));
            }
            return response.body() == null || response.body().isBlank() ? mapper.createObjectNode() : mapper.readTree(response.body());
        } catch (IOException e) {
            String detail = e.getMessage() == null || e.getMessage().isBlank()
                    ? e.getClass().getSimpleName()
                    : e.getClass().getSimpleName() + ": " + e.getMessage();
            throw new IllegalStateException("Qdrant 请求失败（" + baseUrl + "）：" + detail, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Qdrant 请求被中断", e);
        }
    }

    private static JsonNode points(JsonNode root) {
        if (root == null) {
            return null;
        }
        JsonNode result = root.path("result");
        if (result.isArray()) {
            return result;
        }
        return result.path("points");
    }

    // ---------------------------------------------------------------- 状态

    @Override
    public String kind() {
        return "qdrant";
    }

    @Override
    public String embeddingKind() {
        return embedding.kind();
    }

    @Override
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

    @Override
    public Map<String, Object> indexStatus() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("kind", "qdrant");
        body.put("degraded", false);
        body.put("endpoint", baseUrl);
        body.put("collection", collection);
        body.put("dim", dim);
        body.put("points", syncedPoints);
        body.put("sparseVocab", encoder.vocabulary().size());
        body.put("embedding", embedding.kind());
        body.put("fusion", "java-side: " + keywordWeight + " * sat(sparse) + " + vectorWeight + " * cos");
        body.put("note", "dense + sparse 单库混合，payload 过滤 products/scenes");
        return body;
    }

    @Override
    public int corpusSize() {
        return chunks.size();
    }

    /** 集合 schema 与当前 embedding 不匹配：属于部署错误，必须让启动失败而不是降级掩盖 */
    public static class CollectionMismatch extends RuntimeException {
        public CollectionMismatch(String message) {
            super(message);
        }
    }

    // ---------------------------------------------------------------- 小工具

    private static String trimSlash(String base) {
        return base != null && base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }

    private static String nvl(String s) {
        return s == null ? "" : s;
    }

    private static String cut(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > 200 ? s.substring(0, 200) + "..." : s;
    }

    private static List<Double> toList(double[] vec) {
        List<Double> out = new ArrayList<>(vec.length);
        for (double v : vec) {
            out.add(v);
        }
        return out;
    }

    private static List<Integer> toIntList(int[] arr) {
        List<Integer> out = new ArrayList<>(arr.length);
        for (int v : arr) {
            out.add(v);
        }
        return out;
    }

    private static List<Double> toDoubleList(double[] arr) {
        List<Double> out = new ArrayList<>(arr.length);
        for (double v : arr) {
            out.add(v);
        }
        return out;
    }
}
