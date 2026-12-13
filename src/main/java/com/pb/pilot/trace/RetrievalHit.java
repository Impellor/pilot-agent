package com.pb.pilot.trace;

/**
 * 一条检索命中。accepted=false 表示召回了但分数低于阈值、没有进入最终回答 ——
 * 这个字段是「引用准确率」能不能算出来的关键：只看 citations 只能知道用了哪几篇，
 * 不知道有多少篇被阈值挡在外面。
 */
public record RetrievalHit(
        String query,
        String docId,
        String section,
        double score,
        double bm25,
        double vector,
        boolean accepted
) {
}
