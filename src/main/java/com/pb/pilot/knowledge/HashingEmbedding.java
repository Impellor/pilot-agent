package com.pb.pilot.knowledge;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToDoubleFunction;

/**
 * 本地降级向量实现：hashing trick 把 token 映射到固定维度，用 idf 加权后做 L2 归一。
 *
 * <p>它没有真实语义泛化能力（不会把「打钱」和「汇款」拉近），这是刻意的：
 * 本工程要能零依赖跑起来做流程验证，语义那一跳由术语表负责，术语表是有评审的，
 * 比黑盒向量更可控。生产接入真实模型后，本类直接换掉即可。
 */
public class HashingEmbedding implements EmbeddingProvider {

    private final int dim;
    private final ToDoubleFunction<String> idf;

    public HashingEmbedding(int dim, ToDoubleFunction<String> idf) {
        this.dim = dim;
        this.idf = idf;
    }

    @Override
    public int dim() {
        return dim;
    }

    @Override
    public double[] embed(String text) {
        Map<String, Integer> tf = new HashMap<>();
        for (String token : Tokenizer.tokenize(text)) {
            tf.merge(token, 1, Integer::sum);
        }
        double[] vec = new double[dim];
        for (Map.Entry<String, Integer> e : tf.entrySet()) {
            String token = e.getKey();
            double weight = Math.max(idf.applyAsDouble(token), 0.05) * (1.0 + Math.log(e.getValue()));
            vec[bucket(token)] += weight;
        }
        return l2(vec);
    }

    public static double cosine(double[] a, double[] b) {
        double dot = 0.0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
        }
        return Math.max(dot, 0.0);
    }

    private int bucket(String token) {
        int h = 0x811C9DC5;
        for (int i = 0; i < token.length(); i++) {
            h ^= token.charAt(i);
            h *= 0x01000193;
        }
        return Math.floorMod(h, dim);
    }

    private static double[] l2(double[] vec) {
        double norm = 0.0;
        for (double v : vec) {
            norm += v * v;
        }
        norm = Math.sqrt(norm);
        if (norm < 1e-9) {
            return vec;
        }
        for (int i = 0; i < vec.length; i++) {
            vec[i] /= norm;
        }
        return vec;
    }

    static List<String> tokens(String text) {
        return Tokenizer.tokenize(text);
    }
}
