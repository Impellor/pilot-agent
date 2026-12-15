package com.pb.pilot.knowledge;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SparseEncoderTest {

    private static DocChunk chunk(String docId, String title, String section, String text) {
        return new DocChunk(docId, "v1", title, section, text, "material-rule", "", "2026-06-01",
                Set.of("TRADE_MATERIAL"), Set.of("GOODS_TRADE"));
    }

    private static final List<DocChunk> CORPUS = List.of(
            chunk("MAT-001", "货物贸易材料清单", "1. 必交材料", "货物贸易付款需提交进出口合同、商业发票、报关单或提单。"),
            chunk("API-001", "跨境汇出接口", "请求参数", "跨境汇出接口 method POST path /pay/remit，金额与币种必填。"),
            chunk("TERM-001", "跨境汇出", "术语定义", "境内主体向境外收款人支付款项。")
    );

    @Test
    void 同一文本两次编码完全一致() {
        SparseEncoder encoder = new SparseEncoder(CORPUS);
        SparseEncoder.Encoded a = encoder.encodeDocument(CORPUS.get(0));
        SparseEncoder.Encoded b = encoder.encodeDocument(CORPUS.get(0));
        assertEquals(a.indices().length, b.indices().length);
        for (int i = 0; i < a.indices().length; i++) {
            assertEquals(a.indices()[i], b.indices()[i]);
            assertEquals(a.values()[i], b.values()[i], 1e-12);
        }
    }

    @Test
    void 下标都是非负且不重复_权重全为正() {
        SparseEncoder encoder = new SparseEncoder(CORPUS);
        for (DocChunk c : CORPUS) {
            SparseEncoder.Encoded e = encoder.encodeDocument(c);
            assertTrue(e.indices().length > 0);
            Set<Integer> seen = new java.util.HashSet<>();
            for (int i = 0; i < e.indices().length; i++) {
                assertTrue(e.indices()[i] >= 0, "Qdrant sparse 下标必须非负");
                assertTrue(seen.add(e.indices()[i]), "下标必须去重（哈希冲突已在编码时合并）");
                assertTrue(e.values()[i] > 0 && Double.isFinite(e.values()[i]));
            }
        }
    }

    @Test
    void 查询侧只写下标_值恒为1_且重复词去重() {
        SparseEncoder encoder = new SparseEncoder(CORPUS);
        SparseEncoder.Encoded q = encoder.encodeQuery("跨境汇出 跨境汇出");
        assertTrue(q.indices().length > 0);
        for (double v : q.values()) {
            assertEquals(1.0, v, 1e-12);
        }
        java.util.Set<Integer> uniq = new java.util.HashSet<>();
        for (int idx : q.indices()) {
            assertTrue(uniq.add(idx), "查询侧 term 必须去重");
        }
    }

    @Test
    void 命中文档的内积大于不相关文档() {
        SparseEncoder encoder = new SparseEncoder(CORPUS);
        SparseEncoder.Encoded q = encoder.encodeQuery("货物贸易要交哪些材料");
        double hit = dot(q, encoder.encodeDocument(CORPUS.get(0)));
        double unrelated = dot(q, encoder.encodeDocument(CORPUS.get(1)));
        assertTrue(hit > unrelated);
        assertEquals(0.0, unrelated, 1e-12);
    }

    @Test
    void idf随文档频次单调不增() {
        SparseEncoder encoder = new SparseEncoder(CORPUS);
        // 分词是「单字+二元组」：「跨境」出现在两篇文档，「报关」只出现在一篇 → 生僻词 idf 更高
        assertTrue(encoder.idf("报关") > encoder.idf("跨境"));
        assertFalse(encoder.vocabulary().isEmpty());
    }

    private static double dot(SparseEncoder.Encoded q, SparseEncoder.Encoded d) {
        double sum = 0.0;
        for (int i = 0; i < q.indices().length; i++) {
            for (int j = 0; j < d.indices().length; j++) {
                if (q.indices()[i] == d.indices()[j]) {
                    sum += q.values()[i] * d.values()[j];
                }
            }
        }
        return sum;
    }
}
