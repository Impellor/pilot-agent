package com.pb.pilot.llm;

import com.pb.pilot.config.PilotProperties;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;

/**
 * 基于 Spring AI 2.x {@link ChatClient} 的实现：走 OpenAI 兼容协议（OpenAI / DeepSeek / 通义 / 内部网关）。
 *
 * <p>连接参数（base-url、api-key）由 Spring AI 的 OpenAI starter 自动配置成 {@code OpenAiChatModel}；
 * 每次调用只在请求级 options 上覆盖模型、温度与 JSON 输出格式，方便不同用途将来切不同模型。
 *
 * <p>所有异常仍收敛成 {@code LlmResult.ok=false}，不抛给调用方 —— 模型挂了不能让接入流程挂。
 */
public class SpringAiLlmClient implements LlmClient {

    private final ChatClient chatClient;
    private final PilotProperties.Llm cfg;

    public SpringAiLlmClient(ChatClient.Builder builder, PilotProperties.Llm cfg) {
        this.chatClient = builder.build();
        this.cfg = cfg;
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
            OpenAiChatOptions.Builder options = OpenAiChatOptions.builder()
                    .model(cfg.model())
                    .temperature(cfg.temperature());
            if (request.jsonMode()) {
                options.responseFormat(OpenAiChatModel.ResponseFormat.builder()
                        .type(OpenAiChatModel.ResponseFormat.Type.JSON_OBJECT)
                        .build());
            }

            ChatResponse response = chatClient.prompt()
                    .system(request.system())
                    .user(request.user())
                    .options(options)
                    .call()
                    .chatResponse();
            long latency = System.currentTimeMillis() - start;

            if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
                return LlmResult.fail(cfg.model(), "响应为空", latency);
            }
            String text = response.getResult().getOutput().getText();
            if (text == null || text.isBlank()) {
                return LlmResult.fail(cfg.model(), "响应里没有 content", latency);
            }
            Usage usage = response.getMetadata() == null ? null : response.getMetadata().getUsage();
            int in = usage == null || usage.getPromptTokens() == null ? 0 : usage.getPromptTokens();
            int out = usage == null || usage.getCompletionTokens() == null ? 0 : usage.getCompletionTokens();
            String model = response.getMetadata() != null && response.getMetadata().getModel() != null
                    ? response.getMetadata().getModel() : cfg.model();
            return new LlmResult(true, text, model, in, out, latency, "");
        } catch (Exception e) {
            String msg = e.getMessage() != null ? e.getMessage() : String.valueOf(e.getCause());
            return LlmResult.fail(cfg.model(), e.getClass().getSimpleName() + ": " + cut(msg),
                    System.currentTimeMillis() - start);
        }
    }

    private static String cut(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > 200 ? s.substring(0, 200) : s;
    }
}
