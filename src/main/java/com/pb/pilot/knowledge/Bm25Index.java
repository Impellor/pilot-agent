package com.pb.pilot.knowledge;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * BM25 关键词通道。解决的是「客户用了正确术语但表述不同」——
 * 例如问「报关单」，文档写「报关单据」，向量召回可能漂走，关键词能钉住。
 */
public class Bm25Index {

    private static final double K1 = 1.2;
    private static final double B = 0.75;

    private final List<DocChunk> chunks;
    private final double avgLength;
    private final Map<String, Integer> docFreq = new HashMap<>();
    private final List<Map<String, Integer>> termFreqs;
    private final List<Integer> lengths;

    public Bm25Index(List<DocChunk> chunks) {
        this.chunks = chunks;
        this.termFreqs = chunks.stream().map(c -> termFreq(c.indexText())).toList();
        this.lengths = termFreqs.stream().map(m -> m.values().stream().mapToInt(Integer::intValue).sum()).toList();
        this.avgLength = lengths.stream().mapToInt(Integer::intValue).average().orElse(1.0);
        for (Map<String, Integer> tf : termFreqs) {
            for (String term : tf.keySet()) {
                docFreq.merge(term, 1, Integer::sum);
            }
        }
    }

    public int size() {
        return chunks.size();
    }

    /** 逆文档频率。术语越常见越不值钱，这是「材料」这类词不会压倒真正的区分词的原因。 */
    public double idf(String term) {
        int df = docFreq.getOrDefault(term, 0);
        return Math.log(1.0 + (chunks.size() - df + 0.5) / (df + 0.5));
    }

    public double score(int docIndex, List<String> queryTokens) {
        Map<String, Integer> tf = termFreqs.get(docIndex);
        int docLen = lengths.get(docIndex);
        double score = 0.0;
        for (String token : queryTokens) {
            Integer freq = tf.get(token);
            if (freq == null) {
                continue;
            }
            double denominator = freq + K1 * (1 - B + B * docLen / Math.max(avgLength, 1e-9));
            score += idf(token) * freq * (K1 + 1) / denominator;
        }
        return score;
    }

    private static Map<String, Integer> termFreq(String text) {
        Map<String, Integer> tf = new HashMap<>();
        for (String token : Tokenizer.tokenize(text)) {
            tf.merge(token.toLowerCase(Locale.ROOT), 1, Integer::sum);
        }
        return tf;
    }
}
