package com.pb.pilot.knowledge;

/**
 * 向量化通道的抽象。
 *
 * <p>接口在这里的意义：生产环境换成真实 embedding 模型（走公司统一模型网关）时，
 * 只替换实现，检索融合逻辑与阈值策略一行都不用改。
 */
public interface EmbeddingProvider {

    double[] embed(String text);

    int dim();
}
