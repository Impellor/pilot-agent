package com.pb.pilot.trace;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 把一轮 TurnTrace 翻译成 Langfuse ingestion 的一批事件（trace → span → generation）。
 *
 * <p>为什么单独拆出来：这是纯函数，不碰网络，可以逐字段核对。接入外部可观测平台最容易错的地方
 * 不是 HTTP，而是<b>字段语义</b>——时间、用量、父子关系一旦错位，看板上的延迟和成本全是错的，
 * 而且不会报错，只会安静地难看。
 *
 * <p>事件 id 用「会话+轮次+类型+序号」做名字型 UUID：发送失败重试时 id 不变，
 * Langfuse 侧按 (id, type) 幂等去重，不会因为一次网络抖动把同一轮记成两条。
 */
public final class LangfusePayloadBuilder {

    /** 一轮对话本身。userId 用客户号、sessionId 用会话号，这样在 Langfuse 里能按客户/会话聚合 */
    private static final String TRACE_NAME = "pilot.turn";
    private static final String SPAN_RETRIEVAL = "retrieval";
    private static final String SPAN_TOOLS = "tools";
    private static final String SPAN_GUARD = "guardrail";

    private LangfusePayloadBuilder() {
    }

    public static List<Map<String, Object>> build(TurnTrace t) {
        List<Map<String, Object>> events = new ArrayList<>();
        String traceId = eventId(t, "trace", 0);
        Instant end = parse(t.at);
        Instant start = end.minusMillis((long) Math.max(0, t.elapsedMs));

        events.add(event("trace-create", traceId, end, traceBody(t, traceId, end)));

        if (!t.retrievals.isEmpty()) {
            events.add(event("span-create", eventId(t, "retrieval", 0), end,
                    spanBody(t, traceId, SPAN_RETRIEVAL, start, end,
                            Map.of("query", t.canonical == null ? "" : t.canonical),
                            t.retrievals.stream().map(LangfusePayloadBuilder::hit).toList())));
        }
        if (!t.tools.isEmpty()) {
            events.add(event("span-create", eventId(t, "tools", 0), end,
                    spanBody(t, traceId, SPAN_TOOLS, start, end, Map.of(), t.tools)));
        }
        if (t.guardHit != null && !t.guardHit.isBlank()) {
            events.add(event("span-create", eventId(t, "guard", 0), end,
                    spanBody(t, traceId, SPAN_GUARD, start, end,
                            Map.of("hit", t.guardHit), Map.of("route", t.route == null ? "" : t.route))));
        }
        for (int i = 0; i < t.llmCalls.size(); i++) {
            LlmCall c = t.llmCalls.get(i);
            Instant genEnd = end;
            Instant genStart = genEnd.minusMillis(Math.max(0, c.latencyMs()));
            events.add(event("generation-create", eventId(t, "gen", i), end,
                    generationBody(t, traceId, i, c, genStart, genEnd)));
        }
        return events;
    }

    /** 包裹成 ingestion 的请求体：{"batch": [...]} */
    public static Map<String, Object> envelope(List<Map<String, Object>> events) {
        return Map.of("batch", events);
    }

    private static Map<String, Object> traceBody(TurnTrace t, String traceId, Instant at) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", traceId);
        body.put("timestamp", at.toString());
        body.put("name", TRACE_NAME);
        body.put("sessionId", t.sessionId);
        if (t.customerId != null) {
            body.put("userId", t.customerId);
        }
        body.put("input", t.message);
        body.put("output", t.replyPreview == null ? "" : t.replyPreview);
        body.put("tags", tags(t));
        body.put("metadata", metadata(t));
        return body;
    }

    /** 标签用「场景」「路由」两个维度：看板上按标签切片，比翻单条记录快得多 */
    private static List<String> tags(TurnTrace t) {
        List<String> tags = new ArrayList<>();
        if (t.scene != null && !t.scene.isBlank()) {
            tags.add("scene:" + t.scene);
        }
        if (t.route != null && !t.route.isBlank()) {
            tags.add("route:" + t.route);
        }
        if (t.criticalMiss) {
            tags.add("critical-miss");
        }
        if (t.transferTarget != null) {
            tags.add("transfer:" + t.transferTarget);
        }
        return tags;
    }

    private static Map<String, Object> metadata(TurnTrace t) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("turn", t.turn);
        m.put("stageBefore", t.stageBefore);
        m.put("stageAfter", t.stageAfter);
        m.put("scene", t.scene);
        m.put("sceneSource", t.sceneSource);
        m.put("route", t.route);
        m.put("routeReason", t.routeReason);
        m.put("guardHit", t.guardHit);
        m.put("transferTarget", t.transferTarget);
        m.put("transferReason", t.transferReason);
        m.put("criticalMiss", t.criticalMiss);
        m.put("citationCount", t.citationCount);
        m.put("checklistSize", t.checklistSize);
        m.put("retrievalHits", t.retrievals.size());
        m.put("llmCalls", t.llmCalls.size());
        m.put("tools", t.tools);
        m.put("elapsedMs", t.elapsedMs);
        return m;
    }

    private static Map<String, Object> spanBody(TurnTrace t, String traceId, String name,
                                                Instant start, Instant end,
                                                Map<String, Object> input, Object output) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", eventId(t, name, 0));
        body.put("traceId", traceId);
        body.put("name", name);
        body.put("startTime", start.toString());
        body.put("endTime", end.toString());
        body.put("input", input);
        body.put("output", output);
        return body;
    }

    private static Map<String, Object> generationBody(TurnTrace t, String traceId, int idx, LlmCall c,
                                                      Instant start, Instant end) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", eventId(t, "gen", idx));
        body.put("traceId", traceId);
        body.put("name", c.purpose() == null ? "llm" : c.purpose());
        body.put("model", c.model());
        body.put("startTime", start.toString());
        body.put("endTime", end.toString());
        body.put("input", Map.of("message", t.message == null ? "" : t.message));
        body.put("output", c.ok() ? "(见 assistant 回复)" : "skipped: " + nullSafe(c.note()));
        // usageDetails 而不是已废弃的 usage：v2/v3 都认，且能带自定义维度
        body.put("usageDetails", Map.of(
                "input", Math.max(0, c.tokensIn()),
                "output", Math.max(0, c.tokensOut()),
                "total", Math.max(0, c.tokensIn() + c.tokensOut())));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("promptVersion", c.promptVersion());
        m.put("ok", c.ok());
        m.put("note", c.note());
        m.put("latencyMs", c.latencyMs());
        body.put("metadata", m);
        if (!c.ok()) {
            body.put("level", "WARNING");
            body.put("statusMessage", nullSafe(c.note()));
        }
        return body;
    }

    private static Map<String, Object> hit(RetrievalHit h) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("docId", h.docId());
        row.put("section", h.section());
        row.put("score", round(h.score()));
        row.put("bm25", round(h.bm25()));
        row.put("vector", round(h.vector()));
        row.put("accepted", h.accepted());
        return row;
    }

    private static Map<String, Object> event(String type, String id, Instant at, Map<String, Object> body) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("id", id);
        e.put("type", type);
        e.put("timestamp", at.toString());
        e.put("body", body);
        return e;
    }

    /** 同一轮同一类型的事件 id 稳定不变，重试时服务端可以幂等去重 */
    private static String eventId(TurnTrace t, String kind, int idx) {
        String seed = t.sessionId + "|" + t.turn + "|" + kind + "|" + idx;
        return UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static Instant parse(String iso) {
        try {
            return iso == null || iso.isBlank() ? Instant.now() : Instant.parse(iso);
        } catch (Exception e) {
            return Instant.now();
        }
    }

    private static double round(double v) {
        return Math.round(v * 1000) / 1000.0;
    }

    private static String nullSafe(String s) {
        return s == null ? "" : s;
    }
}
