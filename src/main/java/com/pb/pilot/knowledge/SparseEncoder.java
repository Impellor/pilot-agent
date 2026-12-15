package com.pb.pilot.knowledge;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 应用侧 sparse 编码器：把切片文本编成 Qdrant sparse 向量（indices + values）。
 *
 * <p>为什么不用 Qdrant 内置 BM25：中文支持弱，且项目本来就有自写的「单字 + 二元组」分词，
 * 复用同一套 Tokenizer 才能让 memory 与 qdrant 两种模式的词面口径一致。
 *
 * <p>权重按 BM25F 口径折进文档侧向量：
 * <ul>
 *   <li>字段提权：title ×3、section ×2、text ×1（与 {@link DocChunk#indexText()} 同源）</li>
 *   <li>tfW 为加权词频，长度取加权总词数；按 BM25 的 tf 饱和与长度归一算单 term 权重并乘 idf</li>
 *   <li>查询侧只写 term 下标、值恒为 1.0；内积 = Σ 查询词在文档里的 BM25 贡献 ≈ BM25 原始分</li>
 * </ul>
 * 因此 Qdrant 模式下仍可沿用 {@code s/(s+4)} 饱和与 0.4 / 0.6 融合公式。
 */
public class SparseEncoder {

    private static final double K1 = 1.2;
    private static final double B = 0.75;
    private static final int TITLE_BOOST = 3;
    private static final int SECTION_BOOST = 2;

    public record Encoded(int[] indices, double[] values) {
    }

    private final int docCount;
    private final double avgWeightedLength;
    private final Map<String, Integer> docFreq = new LinkedHashMap<>();

    public SparseEncoder(List<DocChunk> chunks) {
        this.docCount = chunks.size();
        double totalLen = 0.0;
        for (DocChunk chunk : chunks) {
            Map<String, Double> tf = weightedTf(chunk);
            totalLen += tf.values().stream().mapToDouble(Double::doubleValue).sum();
            for (String term : tf.keySet()) {
                docFreq.merge(term, 1, Integer::sum);
            }
        }
        this.avgWeightedLength = docCount == 0 ? 1.0 : Math.max(totalLen / docCount, 1e-9);
    }

    /** 与 {@link Bm25Index#idf(String)} 同一公式，保证两套实现口径一致 */
    public double idf(String term) {
        int df = docFreq.getOrDefault(term, 0);
        return Math.log(1.0 + (docCount - df + 0.5) / (df + 0.5));
    }

    /** 文档侧 sparse 向量：下标为 term 哈希，值为 BM25F 权重；哈希冲突的 term 权重相加 */
    public Encoded encodeDocument(DocChunk chunk) {
        Map<String, Double> tfW = weightedTf(chunk);
        double len = Math.max(tfW.values().stream().mapToDouble(Double::doubleValue).sum(), 1e-9);
        Map<Integer, Double> merged = new LinkedHashMap<>();
        for (Map.Entry<String, Double> e : tfW.entrySet()) {
            double tf = e.getValue();
            double denom = tf + K1 * (1 - B + B * len / avgWeightedLength);
            double weight = idf(e.getKey()) * tf * (K1 + 1) / denom;
            if (weight > 0) {
                merged.merge(bucket(e.getKey()), weight, Double::sum);
            }
        }
        return toEncoded(merged);
    }

    /** 查询侧 sparse 向量：去重后的 term 下标，值恒为 1.0（内积即命中文档的加权分之和） */
    public Encoded encodeQuery(String query) {
        Map<Integer, Double> merged = new LinkedHashMap<>();
        for (String token : new LinkedHashSet<>(Tokenizer.tokenize(query))) {
            merged.putIfAbsent(bucket(token), 1.0);
        }
        return toEncoded(merged);
    }

    private static Encoded toEncoded(Map<Integer, Double> merged) {
        int[] indices = new int[merged.size()];
        double[] values = new double[merged.size()];
        int i = 0;
        for (Map.Entry<Integer, Double> e : merged.entrySet()) {
            indices[i] = e.getKey();
            values[i] = e.getValue();
            i++;
        }
        return new Encoded(indices, values);
    }

    private static Map<String, Double> weightedTf(DocChunk chunk) {
        Map<String, Double> tf = new LinkedHashMap<>();
        add(tf, chunk.title(), TITLE_BOOST);
        add(tf, chunk.section(), SECTION_BOOST);
        add(tf, chunk.text(), 1);
        return tf;
    }

    private static void add(Map<String, Double> tf, String text, int boost) {
        if (text == null || text.isBlank()) {
            return;
        }
        for (String token : Tokenizer.tokenize(text)) {
            tf.merge(token, (double) boost, Double::sum);
        }
    }

    /** FNV-1a 32 位哈希后截成正整数：Qdrant sparse 下标是 uint32，JSON 里用非负整数最稳 */
    public static int bucket(String token) {
        int h = 0x811C9DC5;
        for (int i = 0; i < token.length(); i++) {
            h ^= token.charAt(i);
            h *= 0x01000193;
        }
        return h & 0x7FFFFFFF;
    }

    /** 测试/调试用：展开编码结果的项数 */
    public static int size(Encoded encoded) {
        return encoded == null ? 0 : encoded.indices().length;
    }

    public List<Encoded> encodeAll(List<DocChunk> chunks) {
        List<Encoded> out = new ArrayList<>(chunks.size());
        for (DocChunk chunk : chunks) {
            out.add(encodeDocument(chunk));
        }
        return out;
    }

    public Set<String> vocabulary() {
        return docFreq.keySet();
    }
}
