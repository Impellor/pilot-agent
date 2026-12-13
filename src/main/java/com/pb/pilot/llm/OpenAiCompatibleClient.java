package com.pb.pilot.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pb.pilot.config.PilotProperties;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OpenAI 兼容接口（OpenAI / DeepSeek / 通义 / 内部网关都走这个协议）。
 *
 * <p>用 JDK 自带的 HttpClient，不引 Spring AI：这里只需要一次 POST，
 * 多一个框架就多一层版本耦合，而它是随时可替换的外围组件。
 *
 * <p>所有异常都收敛成 LlmResult.ok=false，不抛给调用方 —— 模型挂了不能让接入流程挂。
 */
public class OpenAiCompatibleClient implements LlmClient {

    private final PilotProperties.Llm cfg;
    private final ObjectMapper mapper;
    private final HttpClient http;

    public OpenAiCompatibleClient(PilotProperties.Llm cfg, ObjectMapper mapper) {
        this.cfg = cfg;
        this.mapper = mapper;
        this.http = HttpClient.newBuilder()
                .connectTimeout(cfg.timeout())
                .build();
    }

    @Override
    public String kind() {
        return "openai";
    }

    @Override
    public boolean enabled() {
        return true;
    }

    @Override
    public LlmResult complete(LlmRequest request) {
        long start = System.currentTimeMillis();
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", cfg.model());
            body.put("temperature", cfg.temperature());
            body.put("messages", List.of(
                    Map.of("role", "system", "content", request.system()),
                    Map.of("role", "user", "content", request.user())));
            if (request.jsonMode()) {
                body.put("response_format", Map.of("type", "json_object"));
            }

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(trimSlash(cfg.baseUrl()) + "/chat/completions"))
                    .timeout(cfg.timeout())
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + cfg.apiKey())
                    .POST(HttpRequest.BodyPublishers.ofString(
                            mapper.writeValueAsString(body), StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            long latency = System.currentTimeMillis() - start;

            if (resp.statusCode() / 100 != 2) {
                return LlmResult.fail(cfg.model(), "HTTP " + resp.statusCode() + " " + cut(resp.body()), latency);
            }
            JsonNode root = mapper.readTree(resp.body());
            JsonNode content = root.path("choices").path(0).path("message").path("content");
            if (content.isMissingNode() || content.asText().isBlank()) {
                return LlmResult.fail(cfg.model(), "响应里没有 content", latency);
            }
            int in = root.path("usage").path("prompt_tokens").asInt(0);
            int out = root.path("usage").path("completion_tokens").asInt(0);
            return new LlmResult(true, content.asText(), cfg.model(), in, out, latency, "");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return LlmResult.fail(cfg.model(), "调用被中断", System.currentTimeMillis() - start);
        } catch (Exception e) {
            return LlmResult.fail(cfg.model(), e.getClass().getSimpleName() + ": " + cut(e.getMessage()),
                    System.currentTimeMillis() - start);
        }
    }

    private static String trimSlash(String url) {
        return url != null && url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static String cut(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > 200 ? s.substring(0, 200) : s;
    }
}
