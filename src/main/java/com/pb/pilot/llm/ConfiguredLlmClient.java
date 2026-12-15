package com.pb.pilot.llm;

import tools.jackson.databind.ObjectMapper;
import com.pb.pilot.config.PilotProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Component;

/**
 * 按配置选择实现。
 *
 * <p>选择规则里有一条硬约束：mode=openai 但没有 api-key 时，自动退回 disabled，
 * 而不是启动失败或每次请求都报错。本地起一个没有 key 的服务仍然要能跑，
 * 否则这个项目就变成「必须有外部账号才能演示」。
 */
@Component
public class ConfiguredLlmClient implements LlmClient {

    private static final Logger log = LoggerFactory.getLogger(ConfiguredLlmClient.class);

    private final LlmClient delegate;
    private final String note;

    public ConfiguredLlmClient(PilotProperties props, ObjectMapper mapper, ChatClient.Builder chatClientBuilder) {
        PilotProperties.Llm cfg = props.llm();
        String mode = cfg.mode() == null ? "disabled" : cfg.mode().toLowerCase();
        boolean keyReady = cfg.apiKey() != null && !cfg.apiKey().isBlank();
        this.delegate = switch (mode) {
            case "openai" -> keyReady
                    ? new SpringAiLlmClient(chatClientBuilder, cfg)
                    : new DisabledLlmClient();
            case "fixture" -> new FixtureLlmClient(mapper);
            default -> new DisabledLlmClient();
        };
        this.note = "openai".equals(mode) && !keyReady ? "未配置 api-key，已降级为 disabled" : "";
        log.info("llm mode={} -> {} {}", mode, delegate.kind(), note);
    }

    @Override
    public String kind() {
        return delegate.kind();
    }

    @Override
    public boolean enabled() {
        return delegate.enabled();
    }

    @Override
    public LlmResult complete(LlmRequest request) {
        return delegate.complete(request);
    }

    public String statusNote() {
        return note;
    }
}
