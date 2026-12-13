package com.pb.pilot.model;

/**
 * 回答的出处。[docId#section] 是防幻觉的主要手段：
 * 没有引用支撑的句子不进最终回答，客户可点开原文核对。
 */
public record Citation(
        String docId,
        String docVersion,
        String title,
        String section,
        String snippet,
        double score
) {
    public String ref() {
        return docId + "#" + section;
    }
}
