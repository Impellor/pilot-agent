package com.pb.pilot.knowledge;

import java.util.List;
import java.util.Set;

/**
 * 文档切片。切片粒度按文档类型决定（接口一片一 API，材料规则按贸易方式切），
 * 元数据必须带 products / scenes，否则检索出来的是「另一个产品的规则」，会误导客户。
 */
public record DocChunk(
        String docId,
        String docVersion,
        String title,
        String section,
        String text,
        String docType,
        String apiId,
        String effectiveAt,
        Set<String> products,
        Set<String> scenes
) {

    public boolean general() {
        return (products == null || products.isEmpty()) && (scenes == null || scenes.isEmpty());
    }

    public boolean matchesProducts(Set<String> allowed) {
        return products == null || products.isEmpty() || allowed == null || allowed.isEmpty()
                || products.stream().anyMatch(allowed::contains);
    }

    public boolean matchesScenes(Set<String> allowed) {
        return scenes == null || scenes.isEmpty() || allowed == null || allowed.isEmpty()
                || allowed.stream().anyMatch(scenes::contains);
    }

    /**
     * 索引文本，标题与章节做字段提权（title ×3、section ×2）。
     *
     * <p>为什么要提权而不是给标题加一个魔法系数：客户问「企业认证要什么材料」时，
     * 正文里顺带提到「企业认证」的产品说明，BM25 分可能高于专门讲认证的那一篇；
     * 把标题在词频上放大，是 BM25F 的标准做法，融合公式因此可以保持 0.4 / 0.6 不变。
     */
    public String indexText() {
        return String.join(" ", List.of(title, title, title, section, section, text));
    }
}
