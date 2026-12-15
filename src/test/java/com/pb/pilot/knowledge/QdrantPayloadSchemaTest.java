package com.pb.pilot.knowledge;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QdrantPayloadSchemaTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static DocChunk chunk() {
        return new DocChunk("MAT-001", "v1", "货物贸易材料清单", "1. 必交材料",
                "需提交合同、发票、报关单。", "material-rule", "", "2026-06-01",
                Set.of("TRADE_MATERIAL"), Set.of("GOODS_TRADE"));
    }

    private static final String VALID_PAYLOAD = """
            {"ref":"MAT-001#1. 必交材料","docId":"MAT-001","docVersion":"v1","title":"货物贸易材料清单",
             "section":"1. 必交材料","text":"需提交合同、发票、报关单。","docType":"material-rule",
             "apiId":"","effectiveAt":"2026-06-01","products":["TRADE_MATERIAL"],"scenes":["GOODS_TRADE"]}
            """;

    @Test
    void 合法切片通过校验() {
        assertNull(QdrantKnowledgeIndex.validateChunk(chunk()));
    }

    @Test
    void 切片缺必填字段或集合为null被拦下() {
        DocChunk noText = new DocChunk("MAT-001", "v1", "标题", "小节", " ", "material-rule", "", "2026-06-01",
                Set.of(), Set.of());
        assertNotNull(QdrantKnowledgeIndex.validateChunk(noText));
        assertTrue(QdrantKnowledgeIndex.validateChunk(noText).contains("text"));

        DocChunk nullSets = new DocChunk("MAT-001", "v1", "标题", "小节", "正文", "material-rule", "", "2026-06-01",
                null, null);
        String err = QdrantKnowledgeIndex.validateChunk(nullSets);
        assertNotNull(err);
        assertTrue(err.contains("products"));
        assertTrue(err.contains("scenes"));
    }

    @Test
    void 通用切片允许空集合() {
        DocChunk general = new DocChunk("ERR-001", "v1", "常见报错码", "处理方式", "错误码 4002 表示金额超限。",
                "troubleshooting", "", "2026-06-01", Set.of(), Set.of());
        assertNull(QdrantKnowledgeIndex.validateChunk(general));
    }

    @Test
    void 合法payload通过校验() {
        JsonNode p = MAPPER.readTree(VALID_PAYLOAD);
        assertNull(QdrantKnowledgeIndex.validatePayload(p));
    }

    @Test
    void payload缺字段_多字段_类型不对都被拦下() {
        JsonNode missing = MAPPER.readTree(VALID_PAYLOAD.replace("\"title\":\"货物贸易材料清单\",", ""));
        String err = QdrantKnowledgeIndex.validatePayload(missing);
        assertNotNull(err);
        assertTrue(err.contains("title"));

        JsonNode extra = MAPPER.readTree("""
                {"ref":"MAT-001#1. 必交材料","docId":"MAT-001","docVersion":"v1","title":"标题","section":"小节",
                 "text":"正文","docType":"material-rule","apiId":"","effectiveAt":"2026-06-01",
                 "products":[],"scenes":[],"unexpected":1}
                """);
        assertTrue(QdrantKnowledgeIndex.validatePayload(extra).contains("unexpected"));

        JsonNode badArray = MAPPER.readTree("""
                {"ref":"MAT-001#1. 必交材料","docId":"MAT-001","docVersion":"v1","title":"标题","section":"小节",
                 "text":"正文","docType":"material-rule","apiId":"","effectiveAt":"2026-06-01",
                 "products":[123],"scenes":[]}
                """);
        assertTrue(QdrantKnowledgeIndex.validatePayload(badArray).contains("products"));

        JsonNode blankDocId = MAPPER.readTree("""
                {"ref":"x","docId":" ","docVersion":"v1","title":"标题","section":"小节","text":"正文",
                 "docType":"material-rule","apiId":"","effectiveAt":"2026-06-01","products":[],"scenes":[]}
                """);
        assertTrue(QdrantKnowledgeIndex.validatePayload(blankDocId).contains("docId"));
    }
}
