package com.pb.pilot.llm;

import com.pb.pilot.config.PilotProperties;
import com.pb.pilot.model.Scene;
import com.pb.pilot.model.SessionState;
import com.pb.pilot.trace.LlmCall;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
 * <p>输出格式走 Spring AI 的 {@link BeanOutputConverter}：由 {@link IntentResult} 这个 record
 * 生成 JSON Schema 写进提示词，并用同一 converter 反序列化，避免提示词里的字段与代码里的字段各写一份。
 * 但 converter 本身是宽容的（会忽略多余字段、缺字段给 null、把数字场景转成字符串），
 * 所以在 convert 之前仍按生成的 schema 做一层严格校验（{@link #validateSchema(JsonNode)}），
 * 不通过就记 {@code invalid-schema} 拒收。
 *
 * <p>输出必须过校验：schema 不合法、场景不在枚举里、置信度不够、金额越界，
 * 一律当没识别出来，回到「追问一句」的分支 —— 宁可多问一句，不可猜错方向。
 */
@Component
public class IntentNormalizer {

    private static final Logger log = LoggerFactory.getLogger(IntentNormalizer.class);
    private static final Set<String> CURRENCIES = Set.of("USD", "EUR", "CNY", "HKD", "GBP", "JPY");
    private static final BigDecimal MAX_AMOUNT = BigDecimal.valueOf(1_000_000_000_000L);
    private static final Set<String> SCHEMA_FIELDS = Set.of("scene", "amount", "currency", "confidence", "reason");
    private static final String PROMPT_VERSION_DEFAULT = "intent-v2";

    /**
     * 模型输出的结构定义：schema 由它生成，反序列化也落到它。
     * amount/currency 用 {@link Nullable} 声明为可选，未提及可以缺省。
     */
    public record IntentResult(String scene,
                               @Nullable BigDecimal amount,
                               @Nullable String currency,
                               Double confidence,
                               String reason) {
    }

    /**
     * 只有人话与规则，不重复写字段说明 —— 字段结构由 record 生成的 JSON Schema 负责；
     * 这里只保留 schema 表达不了的业务规则（不猜金额、信息不足要说不知道）。
     */
    private static final String RULES = """
            你是跨境支付客户接入场景的分类器。只输出 JSON，不输出任何解释文字，也不要 markdown 代码块。

            场景字段只能取以下四个值之一：
            GOODS_TRADE：货物贸易。有实物进出口，涉及报关单、提单、发票、物流、设备采购、原材料。
            SERVICE_TRADE：服务贸易。技术、咨询、云服务、订阅、广告、软件授权、佣金、技术服务费。
            CAPITAL：资本项下。股权投资、增资、外债、ODI、FDI、分红、利润汇出。
            UNKNOWN：信息不足，无法判断。不要猜。

            规则：
            1. amount 只填客户明确说出的金额，并换算成最小单位（「12.8 万美元」= 128000）；客户没说就省略该字段，不要从上下文推测。
            2. currency 只填 USD/EUR/CNY/HKD/GBP/JPY，说不清就省略该字段。
            3. confidence 取值 0 到 1。信息不足、存在多种可能时，请直接输出 UNKNOWN 并把 confidence 压到 0.6 以下。
            4. reason 写不超过 30 字的依据。
            5. 只输出 schema 中定义的字段，不要添加解释或额外字段。
            """;

    private static final BeanOutputConverter<IntentResult> CONVERTER = new BeanOutputConverter<>(IntentResult.class);

    private final LlmClient client;
    private final ObjectMapper mapper;
    private final PilotProperties props;
    private final String systemPrompt;

    public IntentNormalizer(LlmClient client, ObjectMapper mapper, PilotProperties props) {
        this.client = client;
        this.mapper = mapper;
        this.props = props;
        this.systemPrompt = RULES + "\n输出必须符合以下 JSON Schema：\n" + schemaWithNullable(mapper);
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

        LlmResult result = client.complete(new LlmRequest("intent", systemPrompt, user, true));
        LlmCall call = new LlmCall("intent", result.model(), promptVersion(),
                result.tokensIn(), result.tokensOut(), result.latencyMs(), result.ok(), result.note());

        if (!result.ok()) {
            return Normalized.notUsable(call, Scene.UNKNOWN, "call-failed");
        }

        try {
            String text = stripFence(result.text());
            JsonNode node = mapper.readTree(text);
            String schemaError = validateSchema(node);
            if (schemaError != null) {
                log.warn("意图归一输出不符合 schema: {}", schemaError);
                return Normalized.notUsable(
                        new LlmCall("intent", result.model(), promptVersion(),
                                result.tokensIn(), result.tokensOut(), result.latencyMs(), false,
                                "invalid-schema"),
                        Scene.UNKNOWN, "invalid-schema:" + schemaError);
            }
            IntentResult out = CONVERTER.convert(text);
            Scene scene = parseScene(out.scene());
            double confidence = out.confidence();
            BigDecimal amount = parseAmount(out.amount());
            String currency = parseCurrency(out.currency());
            String reason = out.reason();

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

    /**
     * 严格按 schema 校验模型输出（与提示词里的 schema 同源，都由 {@link IntentResult} 生成）。
     * BeanOutputConverter 的 convert 可以容忍缺字段、多余字段和类型强转，这里把它们挡掉。
     *
     * @return null 表示通过；否则返回可写进 trace 的错误描述
     */
    static String validateSchema(JsonNode node) {
        if (node == null || !node.isObject()) {
            return "根节点不是 JSON 对象";
        }
        List<String> errs = new ArrayList<>();
        node.propertyNames().forEach(name -> {
            if (!SCHEMA_FIELDS.contains(name)) {
                errs.add("多出未定义字段 " + name);
            }
        });
        JsonNode scene = node.get("scene");
        if (scene == null || !scene.isString() || scene.asText().isBlank()) {
            errs.add("scene 缺失或不是非空字符串");
        }
        JsonNode confidence = node.get("confidence");
        if (confidence == null || !confidence.isNumber()) {
            errs.add("confidence 缺失或不是数字");
        } else {
            double c = confidence.asDouble();
            if (!Double.isFinite(c) || c < 0 || c > 1) {
                errs.add("confidence 超出 0~1");
            }
        }
        JsonNode reason = node.get("reason");
        if (reason == null || !reason.isString() || reason.asText().isBlank()) {
            errs.add("reason 缺失或不是非空字符串");
        }
        if (node.has("amount")) {
            JsonNode amount = node.get("amount");
            if (!amount.isNull() && !amount.isNumber()) {
                errs.add("amount 不是数字或 null");
            }
        }
        if (node.has("currency")) {
            JsonNode currency = node.get("currency");
            if (!currency.isNull() && !currency.isString()) {
                errs.add("currency 不是字符串或 null");
            }
        }
        return errs.isEmpty() ? null : String.join("；", errs);
    }

    /**
     * schema 由 Spring AI 的 BeanOutputConverter 按 record 生成，只补两处：
     * @Nullable 字段的 type 加上 "null"（生成器只把它们从 required 里去掉，不会放宽 type），
     * confidence 加上 0~1 的取值范围。
     */
    private static String schemaWithNullable(ObjectMapper mapper) {
        try {
            Map<String, Object> schema = new LinkedHashMap<>(CONVERTER.getJsonSchemaMap());
            Object propsNode = schema.get("properties");
            if (propsNode instanceof Map<?, ?> rawProps) {
                Map<String, Object> props = new LinkedHashMap<>();
                rawProps.forEach((k, v) -> props.put(String.valueOf(k), copyMap(v)));
                nullableType(props, "amount", "number");
                nullableType(props, "currency", "string");
                Object conf = props.get("confidence");
                if (conf instanceof Map<?, ?> confRaw) {
                    Map<String, Object> c = new LinkedHashMap<>();
                    confRaw.forEach((k, v) -> c.put(String.valueOf(k), v));
                    c.put("minimum", 0);
                    c.put("maximum", 1);
                    props.put("confidence", c);
                }
                schema.put("properties", props);
            }
            return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(schema);
        } catch (Exception e) {
            log.warn("意图输出 schema 生成失败，退回 converter 原始 schema：{}", e.getMessage());
            return CONVERTER.getJsonSchema();
        }
    }

    private static Object copyMap(Object v) {
        if (v instanceof Map<?, ?> raw) {
            Map<String, Object> copy = new LinkedHashMap<>();
            raw.forEach((k, val) -> copy.put(String.valueOf(k), val));
            return copy;
        }
        return v;
    }

    private static void nullableType(Map<String, Object> props, String field, String baseType) {
        Object f = props.get(field);
        Map<String, Object> node;
        if (f instanceof Map<?, ?> raw) {
            node = new LinkedHashMap<>();
            raw.forEach((k, v) -> node.put(String.valueOf(k), v));
        } else {
            node = new LinkedHashMap<>();
        }
        node.put("type", List.of(baseType, "null"));
        props.put(field, node);
    }

    private String promptVersion() {
        String v = props.llm().promptVersion();
        return v == null || v.isBlank() ? PROMPT_VERSION_DEFAULT : v;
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

    private static BigDecimal parseAmount(BigDecimal v) {
        if (v == null) {
            return null;
        }
        if (v.signum() <= 0 || v.compareTo(MAX_AMOUNT) > 0) {
            return null;
        }
        return v;
    }

    private static String parseCurrency(String raw) {
        if (raw == null) {
            return null;
        }
        String c = raw.trim().toUpperCase(Locale.ROOT);
        return CURRENCIES.contains(c) ? c : null;
    }
}
