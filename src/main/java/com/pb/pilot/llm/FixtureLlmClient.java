package com.pb.pilot.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.io.ClassPathResource;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 固定桩：用 data/llm-fixtures.json 里的预置回答模拟模型输出。
 *
 * <p>存在的理由不是「假数据好看」，而是：没有 API key 的环境里，
 * 「调用 → 解析 → 校验 → 拒绝 → 降级 → 记 trace」这条链路同样需要被验证。
 * 只测 enabled=false 的分支，等于把一半代码留成未验证状态。
 *
 * <p>它不做任何语义判断，命中规则写在 JSON 里，一眼能看出是桩。
 */
public class FixtureLlmClient implements LlmClient {

    private final List<Entry> entries;
    private final JsonNode fallback;
    private final ObjectMapper mapper;

    public FixtureLlmClient(ObjectMapper mapper) {
        this.mapper = mapper;
        List<Entry> parsed = new ArrayList<>();
        JsonNode fallbackNode = null;
        try (InputStream in = new ClassPathResource("data/llm-fixtures.json").getInputStream()) {
            JsonNode root = mapper.readTree(in);
            for (JsonNode node : root.path("fixtures")) {
                List<String> keys = new ArrayList<>();
                node.path("contains").forEach(k -> keys.add(k.asText()));
                parsed.add(new Entry(keys, node.path("response")));
            }
            fallbackNode = root.path("default");
        } catch (Exception e) {
            // 桩缺失不影响主流程，只是所有调用都会落到「未覆盖」
        }
        this.entries = parsed;
        this.fallback = fallbackNode;
    }

    @Override
    public String kind() {
        return "fixture";
    }

    @Override
    public boolean enabled() {
        return true;
    }

    @Override
    public LlmResult complete(LlmRequest request) {
        long start = System.currentTimeMillis();
        String text = request.user() == null ? "" : request.user();
        JsonNode hit = null;
        for (Entry e : entries) {
            boolean all = !e.contains.isEmpty() && e.contains.stream().allMatch(text::contains);
            if (all) {
                hit = e.response;
                break;
            }
        }
        if (hit == null) {
            hit = fallback;
        }
        if (hit == null || hit.isMissingNode()) {
            return LlmResult.fail("fixture", "无匹配桩", System.currentTimeMillis() - start);
        }
        try {
            String json = mapper.writeValueAsString(hit);
            int in = Math.max(1, text.length() / 2);
            int out = Math.max(1, json.length() / 2);
            return new LlmResult(true, json, "fixture", in, out,
                    System.currentTimeMillis() - start, "");
        } catch (Exception e) {
            return LlmResult.fail("fixture", "桩序列化失败", System.currentTimeMillis() - start);
        }
    }

    private record Entry(List<String> contains, JsonNode response) {
    }
}
