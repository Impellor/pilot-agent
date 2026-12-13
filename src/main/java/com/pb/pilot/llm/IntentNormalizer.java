package com.pb.pilot.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pb.pilot.config.PilotProperties;
import com.pb.pilot.model.Scene;
import com.pb.pilot.model.SessionState;
import com.pb.pilot.trace.LlmCall;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.Set;

/**
 * 场景归一：把客户的口语说法映射到标准业务场景。
 *
 * <p>这是整个项目里<b>唯一</b>让模型参与判断的地方，而且只参与「理解人话」，
 * 不参与「决定下一步」。分支走向仍然由 SessionGraph 的确定性代码控制 ——
 * 这是它能被审计的前提：任何一次转人工都能答出「在第几阶段、依据哪条规则」。
 *
 * <p>为什么只补规则未命中的情况：规则命中时再问一次模型，是白白付钱和延迟，
 * 还把本来就确定的结果变成不确定的。规则先跑，模型兜底。
 *
 * <p>输出必须过校验：模型返回的场景不在枚举里、置信度不够、金额为负，
 * 一律当没识别出来，回到「追问一句」的分支 —— 宁可多问一句，不可猜错方向。
 */
@Component
public class IntentNormalizer {

    private static final Logger log = LoggerFactory.getLogger(IntentNormalizer.class);
    private static final Set<String> CURRENCIES = Set.of("USD", "EUR", "CNY", "HKD", "GBP", "JPY");

    private static final String SYSTEM_PROMPT = """
            你是跨境支付客户接入场景的分类器。只输出 JSON，不输出任何解释文字。

            场景字段只能取以下四个值之一：
            GOODS_TRADE：货物贸易。有实物进出口，涉及报关单、提单、发票、物流、设备采购、原材料。
            SERVICE_TRADE：服务贸易。技术、咨询、云服务、订阅、广告、软件授权、佣金、技术服务费。
            CAPITAL：资本项下。股权投资、增资、外债、ODI、FDI、分红、利润汇出。
            UNKNOWN：信息不足，无法判断。不要猜。

            输出格式（严格按此结构）：
            {"scene":"GOODS_TRADE","amount":128000,"currency":"USD","confidence":0.88,"reason":"不超过30字的依据"}

            规则：
            1. amount 只填客户明确说出的金额，并换算成最小单位（「12.8 万美元」= 128000）；客户没说就填 null，不要从上下文推测。
            2. currency 只填 USD/EUR/CNY/HKD/GBP/JPY，说不清就填 null。
            3. confidence 取值 0 到 1。信息不足、存在多种可能时，请直接输出 UNKNOWN 并把 confidence 压到 0.6 以下。
            """;

    private final LlmClient client;
    private final ObjectMapper mapper;
    private final PilotProperties props;

    public IntentNormalizer(LlmClient client, ObjectMapper mapper, PilotProperties props) {
        this.client = client;
        this.mapper = mapper;
        this.props = props;
    }

    /** 归一结果。usable=false 时调用方必须回到「追问」分支，不得为了省一轮而接受低置信判断。 */
    public record Normalized(boolean usable, Scene scene, BigDecimal amount, String currency,
                             double confidence, String reason, LlmCall call) {

        public static Normalized notUsable(LlmCall call, Scene scene, String reason) {
            return new Normalized(false, scene, null, null, 0, reason, call);
        }
    }

    public boolean available() {
        return client.enabled();
    }

    public Normalized normalize(String message, SessionState st) {
        if (!client.enabled()) {
            return Normalized.notUsable(LlmCall.skipped("intent", "llm 未启用，走规则判定"), Scene.UNKNOWN, "llm-disabled");
        }
        if (message == null || message.isBlank()) {
            return Normalized.notUsable(LlmCall.skipped("intent", "空输入，不调用模型"), Scene.UNKNOWN, "empty");
        }

        String user = "客户原话：" + message + "\n已确认信息：客户=" +
                (st == null ? "-" : st.customerId) + "；当前阶段=" +
                (st == null ? "-" : st.stage.name());

        LlmResult result = client.complete(new LlmRequest("intent", SYSTEM_PROMPT, user, true));
        LlmCall call = new LlmCall("intent", result.model(), promptVersion(),
                result.tokensIn(), result.tokensOut(), result.latencyMs(), result.ok(), result.note());

        if (!result.ok()) {
            return Normalized.notUsable(call, Scene.UNKNOWN, "call-failed");
        }

        try {
            JsonNode node = mapper.readTree(stripFence(result.text()));
            Scene scene = parseScene(node.path("scene").asText(""));
            double confidence = node.path("confidence").asDouble(0);
            BigDecimal amount = parseAmount(node.path("amount"));
            String currency = parseCurrency(node.path("currency").asText(""));
            String reason = node.path("reason").asText("");

            if (scene == Scene.UNKNOWN) {
                return Normalized.notUsable(call, Scene.UNKNOWN, "model-unknown");
            }
            if (confidence < props.llm().minConfidence()) {
                return Normalized.notUsable(call, scene, "low-confidence:" + confidence);
            }
            if (st != null) {
                st.slots.put("sceneSource", "llm");
                st.slots.put("sceneConfidence", String.valueOf(confidence));
                if (amount != null) {
                    st.slots.put("llm.amount", amount.toPlainString());
                }
                if (currency != null) {
                    st.slots.put("llm.currency", currency);
                }
            }
            return new Normalized(true, scene, amount, currency, confidence, reason, call);
        } catch (Exception e) {
            log.warn("意图归一输出无法解析: {}", e.getMessage());
            return Normalized.notUsable(
                    new LlmCall("intent", result.model(), promptVersion(),
                            result.tokensIn(), result.tokensOut(), result.latencyMs(), false,
                            "invalid-json"),
                    Scene.UNKNOWN, "invalid-json");
        }
    }

    private String promptVersion() {
        String v = props.llm().promptVersion();
        return v == null || v.isBlank() ? "intent-v1" : v;
    }

    /** 模型经常把 JSON 包在 ```json 里，这层兼容不算「容忍幻觉」，只是去掉格式噪声 */
    private static String stripFence(String text) {
        String t = text == null ? "" : text.trim();
        if (t.startsWith("```")) {
            int firstNewline = t.indexOf('\n');
            int lastFence = t.lastIndexOf("```");
            if (firstNewline > 0 && lastFence > firstNewline) {
                return t.substring(firstNewline + 1, lastFence).trim();
            }
        }
        return t;
    }

    private static Scene parseScene(String raw) {
        if (raw == null || raw.isBlank()) {
            return Scene.UNKNOWN;
        }
        try {
            return Scene.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return Scene.UNKNOWN;
        }
    }

    private static BigDecimal parseAmount(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        try {
            BigDecimal v = node.isNumber() ? node.decimalValue() : new BigDecimal(node.asText().trim());
            if (v.signum() <= 0 || v.compareTo(BigDecimal.valueOf(1_000_000_000_000L)) > 0) {
                return null;
            }
            return v;
        } catch (Exception e) {
            return null;
        }
    }

    private static String parseCurrency(String raw) {
        if (raw == null) {
            return null;
        }
        String c = raw.trim().toUpperCase(Locale.ROOT);
        return CURRENCIES.contains(c) ? c : null;
    }
}
