package com.pb.pilot.knowledge;

/**
 * 向量运算。单独抽出来是因为现在有两条实现（哈希 / 真实模型）共用同一套
 * 归一化与相似度口径 —— 口径不一致会让融合权重失去意义。
 */
public final class VectorMath {

    private VectorMath() {
    }

    /** L2 归一化：归一后余弦等于内积，比距离时不必再算模长 */
    public static double[] l2(double[] vec) {
        double norm = 0.0;
        for (double v : vec) {
            norm += v * v;
        }
        norm = Math.sqrt(norm);
        if (norm < 1e-9) {
            return vec;
        }
        double[] out = new double[vec.length];
        for (int i = 0; i < vec.length; i++) {
            out[i] = vec[i] / norm;
        }
        return out;
    }

    /**
     * 归一化向量的余弦即内积。负值截到 0：
     * 真实模型里「方向相反」代表不相关，保留负值会在融合时把分数拉成负数，
     * 而阈值判断是按 [0,1] 设计的。
     */
    public static double cosine(double[] a, double[] b) {
        double dot = 0.0;
        int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) {
            dot += a[i] * b[i];
        }
        return Math.max(dot, 0.0);
    }
}
