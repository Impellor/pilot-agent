package com.pb.pilot.llm;

import com.pb.pilot.config.PilotProperties;
import com.pb.pilot.model.Scene;
import com.pb.pilot.model.SessionState;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IntentNormalizerTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static PilotProperties props() {
        return new PilotProperties(
                new PilotProperties.Session("memory", Duration.ofDays(7), Duration.ofSeconds(30), 30, 2, Duration.ofHours(1)),
                new PilotProperties.Retrieval(4, 0.26, 0.4, 0.6, 256),
                new PilotProperties.Embedding("hash", "http://127.0.0.1:11434", "bge-m3", 1024, Duration.ofSeconds(10)),
                new PilotProperties.Index("memory", new PilotProperties.Qdrant("http://127.0.0.1:6333", "", "pilot_doc", false, Duration.ofSeconds(10))),
                new PilotProperties.Llm("openai", "http://127.0.0.1:11500/v1", "test-key", "mock", 0,
                        Duration.ofSeconds(8), true, "intent-v2", 0.6),
                new PilotProperties.Trace(300),
                "disclaimer");
    }

    private static final class StubClient implements LlmClient {
        private final String text;
        private LlmRequest last;

        StubClient(String text) {
            this.text = text;
        }

        @Override
        public String kind() {
            return "stub";
        }

        @Override
        public boolean enabled() {
            return true;
        }

        @Override
        public LlmResult complete(LlmRequest request) {
            this.last = request;
            return new LlmResult(true, text, "mock", 100, 20, 12, "");
        }
    }

    private static IntentNormalizer.Normalized run(String text) {
        return run(text, new SessionState());
    }

    private static IntentNormalizer.Normalized run(String text, SessionState st) {
        StubClient client = new StubClient(text);
        IntentNormalizer normalizer = new IntentNormalizer(client, MAPPER, props());
        return normalizer.normalize("给老外付一笔设备款", st);
    }

    @Test
    void 合法输出被接受_提示词带由record生成的schema() {
        StubClient client = new StubClient(
                "{\"scene\":\"GOODS_TRADE\",\"amount\":128000,\"currency\":\"USD\",\"confidence\":0.88,\"reason\":\"设备采购\"}");
        IntentNormalizer normalizer = new IntentNormalizer(client, MAPPER, props());
        SessionState st = new SessionState();
        IntentNormalizer.Normalized n = normalizer.normalize("给老外付一笔设备款", st);

        assertTrue(n.usable());
        assertEquals(Scene.GOODS_TRADE, n.scene());
        assertEquals(0, n.amount().compareTo(java.math.BigDecimal.valueOf(128000)));
        assertEquals("USD", n.currency());
        assertEquals("intent-v2", n.call().promptVersion());

        String prompt = client.last.system();
        assertTrue(prompt.contains("\"$schema\""), "提示词应包含 BeanOutputConverter 生成的 schema");
        assertTrue(prompt.contains("\"scene\""), "提示词应包含 record 的字段");
        assertTrue(prompt.contains("[\"number\",\"null\"]") || prompt.contains("\"null\""),
                "amount 应声明为可空");
        assertTrue(prompt.contains("\"additionalProperties\" : false") || prompt.contains("\"additionalProperties\":false"),
                "schema 应禁止多余字段");
    }

    @Test
    void amount与currency缺省可接受() {
        IntentNormalizer.Normalized n = run("{\"scene\":\"SERVICE_TRADE\",\"confidence\":0.8,\"reason\":\"云服务\"}");
        assertTrue(n.usable());
        assertEquals(Scene.SERVICE_TRADE, n.scene());
        assertEquals(null, n.amount());
        assertEquals(null, n.currency());
    }

    @Test
    void amount与currency为null可接受() {
        IntentNormalizer.Normalized n = run(
                "{\"scene\":\"CAPITAL\",\"amount\":null,\"currency\":null,\"confidence\":0.8,\"reason\":\"增资\"}");
        assertTrue(n.usable());
        assertEquals(Scene.CAPITAL, n.scene());
    }

    @Test
    void 多余字段按schema拒收() {
        IntentNormalizer.Normalized n = run(
                "{\"scene\":\"GOODS_TRADE\",\"confidence\":0.9,\"reason\":\"设备\",\"extra\":1}");
        assertFalse(n.usable());
        assertEquals("invalid-schema:多出未定义字段 extra", n.reason());
        assertEquals("invalid-schema", n.call().note());
    }

    @Test
    void 缺必填字段按schema拒收() {
        IntentNormalizer.Normalized n = run("{\"scene\":\"GOODS_TRADE\",\"reason\":\"设备\"}");
        assertFalse(n.usable());
        assertTrue(n.reason().startsWith("invalid-schema:"));
        assertTrue(n.reason().contains("confidence"));
    }

    @Test
    void 字段类型不对按schema拒收_不走convert的类型强转() {
        IntentNormalizer.Normalized n = run(
                "{\"scene\":123,\"confidence\":0.9,\"reason\":\"设备\"}");
        assertFalse(n.usable());
        assertTrue(n.reason().startsWith("invalid-schema:"));
        assertTrue(n.reason().contains("scene"));

        IntentNormalizer.Normalized n2 = run(
                "{\"scene\":\"GOODS_TRADE\",\"amount\":\"很多\",\"confidence\":0.9,\"reason\":\"设备\"}");
        assertFalse(n2.usable());
        assertTrue(n2.reason().contains("amount"));
    }

    @Test
    void 置信度越界按schema拒收() {
        IntentNormalizer.Normalized n = run(
                "{\"scene\":\"GOODS_TRADE\",\"confidence\":1.5,\"reason\":\"设备\"}");
        assertFalse(n.usable());
        assertTrue(n.reason().startsWith("invalid-schema:"));
        assertTrue(n.reason().contains("confidence"));
    }

    @Test
    void 低置信度与模型不确定分别记原因() {
        IntentNormalizer.Normalized low = run(
                "{\"scene\":\"GOODS_TRADE\",\"confidence\":0.35,\"reason\":\"信息不足\"}");
        assertFalse(low.usable());
        assertEquals("low-confidence:0.35", low.reason());

        IntentNormalizer.Normalized unknown = run(
                "{\"scene\":\"UNKNOWN\",\"confidence\":0.2,\"reason\":\"看不出\"}");
        assertFalse(unknown.usable());
        assertEquals("model-unknown", unknown.reason());
    }

    @Test
    void 非法JSON记invalid_json_围栏包裹可解析() {
        IntentNormalizer.Normalized bad = run("这不是 JSON");
        assertFalse(bad.usable());
        assertEquals("invalid-json", bad.reason());

        IntentNormalizer.Normalized fenced = run(
                "```json\n{\"scene\":\"GOODS_TRADE\",\"confidence\":0.9,\"reason\":\"设备\"}\n```");
        assertTrue(fenced.usable());
        assertNotNull(fenced.call());
    }
}
