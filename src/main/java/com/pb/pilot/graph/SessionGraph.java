package com.pb.pilot.graph;

import com.pb.pilot.config.PilotProperties;
import com.pb.pilot.knowledge.CitationMapper;
import com.pb.pilot.knowledge.HybridRetriever;
import com.pb.pilot.knowledge.TermDictionary;
import com.pb.pilot.llm.IntentNormalizer;
import com.pb.pilot.model.ApiSpec;
import com.pb.pilot.model.Citation;
import com.pb.pilot.model.CustomerProfile;
import com.pb.pilot.model.MaterialItem;
import com.pb.pilot.model.ProductSpec;
import com.pb.pilot.model.RouteTarget;
import com.pb.pilot.model.Scene;
import com.pb.pilot.model.SessionState;
import com.pb.pilot.model.Stage;
import com.pb.pilot.model.TransferInfo;
import com.pb.pilot.tools.ApiCatalog;
import com.pb.pilot.tools.Checklist;
import com.pb.pilot.tools.CustomerDirectory;
import com.pb.pilot.tools.MaterialRuleEngine;
import com.pb.pilot.tools.ProductCatalog;
import com.pb.pilot.trace.RetrievalHit;
import com.pb.pilot.trace.TurnTrace;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 接入向导状态机。
 *
 * <p>它不是问答机器人：有阶段、有条件边、有中断等待、有断点恢复，走完就结束。
 * 六节点编排全部是显式代码，没有一处让模型决定下一步 ——
 * 这是它能被审计的前提（「这条判定是在哪个阶段、用哪版规则给出的」必须答得出来）。
 */
@Component
public class SessionGraph {

    /** 金额只认「数字 + 万 + 币种」的组合，避免把 4002 这类错误码解析成金额 */
    private static final Pattern AMOUNT = Pattern.compile(
            "(\\d+(?:\\.\\d+)?)\\s*(万)?\\s*(美元|美金|usd|欧元|eur|人民币|cny|元)", Pattern.CASE_INSENSITIVE);

    private static final int MAX_HOPS = 8;
    private static final String CHECKLIST_SLOT = "\u0000CHECKLIST\u0000";

    private final TermDictionary terms;
    private final HybridRetriever retriever;
    private final CitationMapper citationMapper;
    private final CustomerDirectory customers;
    private final ProductCatalog productCatalog;
    private final ApiCatalog apiCatalog;
    private final MaterialRuleEngine ruleEngine;
    private final IntentNormalizer normalizer;
    private final PilotProperties props;

    public SessionGraph(TermDictionary terms,
                        HybridRetriever retriever,
                        CitationMapper citationMapper,
                        CustomerDirectory customers,
                        ProductCatalog productCatalog,
                        ApiCatalog apiCatalog,
                        MaterialRuleEngine ruleEngine,
                        IntentNormalizer normalizer,
                        PilotProperties props) {
        this.terms = terms;
        this.retriever = retriever;
        this.citationMapper = citationMapper;
        this.customers = customers;
        this.productCatalog = productCatalog;
        this.apiCatalog = apiCatalog;
        this.ruleEngine = ruleEngine;
        this.normalizer = normalizer;
        this.props = props;
    }

    public ReplyDraft run(SessionState st, String message, TurnTrace trace) {
        st.turns++;
        Ctx ctx = new Ctx(message, terms.canonicalize(message), trace);

        if (st.turns > props.session().maxTurns()) {
            ctx.say("这次会话已经超过 " + props.session().maxTurns() + " 轮，为了不耽误您，我转给人工同事接手。");
            ctx.transfer = new TransferInfo(RouteTarget.HUMAN, "会话轮次超限", context(st, message));
            st.stage = Stage.TRANSFER;
            return ctx.toDraft();
        }
        if (st.stage == Stage.TRANSFER) {
            ctx.say("这次会话已经转人工，同事会尽快联系您。如果想重新自助接入，可以重置会话再来一次。");
            return ctx.toDraft();
        }

        int hops = 0;
        boolean stop = false;
        while (!stop && hops++ < MAX_HOPS) {
            stop = switch (st.stage) {
                case S0_IDENTIFY -> nodeIdentify(st, ctx);
                case S1_SCENE -> nodeScene(st, ctx);
                case S2_PRODUCT -> nodeProduct(st, ctx);
                case S3_CHECKLIST -> nodeChecklist(st, ctx);
                case S4_INTEGRATION -> nodeIntegration(st, ctx);
                case S5_DONE -> nodeDone(st, ctx);
                case TRANSFER -> true;
            };
        }

        // 不硬答：关键一步（材料清单 / 接口）没有可核对依据时，宁可转人工
        if (ctx.transfer == null && ctx.criticalMiss) {
            ctx.say("这条答复缺少可核对的文档依据，我不能凭印象给方案。已转人工，并附上检索到的候选文档供同事核对。");
            ctx.transfer = new TransferInfo(RouteTarget.HUMAN, "关键结论未命中可信文档",
                    "候选=" + String.join("；", ctx.candidates));
        }
        return ctx.toDraft();
    }

    // ---------------------------------------------------------------- 节点

    private boolean nodeIdentify(SessionState st, Ctx ctx) {
        CustomerProfile profile = customers.find(st.customerId).orElse(null);
        ctx.trace.addTool("customer.profile");
        if (profile == null) {
            ctx.say("我没能在客户中心找到这个账号对应的主体信息。为避免基于错误信息作答，这里转给人工同事核实。");
            ctx.transfer = new TransferInfo(RouteTarget.HUMAN, "客户主体信息缺失", "customerId=" + st.customerId);
            st.stage = Stage.TRANSFER;
            return true;
        }

        st.products.clear();
        st.products.addAll(profile.products());
        st.slots.put("customerName", profile.name());
        st.slots.put("kyb", profile.kybStatus());
        st.slots.put("settlement", profile.settlement());
        profile.quota().forEach((currency, amount) -> st.slots.put("quota." + currency, amount.toPlainString()));

        ctx.say("已确认主体：" + profile.name() + "，结算方式 " + profile.settlement() + "。");
        if (!profile.kybPassed()) {
            ctx.say("当前企业认证状态是「" + kybLabel(profile.kybStatus())
                    + "」，认证通过后才能提交付款申请，这是接入的第一步，后面清单里我会一并列出认证材料。");
            cite(st, ctx, "企业认证 KYB 需要哪些材料", sceneProducts(Scene.UNKNOWN), Set.of(), 1, true);
        }
        st.stage = Stage.S1_SCENE;
        return false;
    }

    private boolean nodeScene(SessionState st, Ctx ctx) {
        // 规则优先：命中关键词就是确定结果，此时再问一次模型等于白花钱、白等延迟，
        // 还把本来确定的结果变成不确定的。模型只在规则未命中时兜底。
        Scene detected = Scene.detect(ctx.canonical);
        ctx.trace.sceneSource = "rule";
        if (detected == Scene.UNKNOWN && normalizer.available()) {
            IntentNormalizer.Normalized n = normalizer.normalize(ctx.raw, st);
            ctx.trace.addLlmCall(n.call());
            if (n.usable()) {
                detected = n.scene();
                ctx.trace.sceneSource = "llm";
            } else {
                // 记录拒绝原因：低置信 / 模型自己也不确定 / 调用失败 / 返回非法 JSON，
                // 这四种在运维上的处理完全不同，不能混成一个「识别失败」
                ctx.trace.sceneSource = "rule-miss:" + n.reason();
            }
        }
        if (detected == Scene.UNKNOWN) {
            st.sceneLoops++;
            if (st.sceneLoops > props.session().maxSceneLoops()) {
                ctx.say("您描述的信息还不足，我先按关键词把相关说明找出来供您对照，同时转给人工同事跟进。");
                cite(st, ctx, ctx.canonical, st.products, Set.of(), 3, false);
                ctx.transfer = new TransferInfo(RouteTarget.HUMAN,
                        "连续 " + st.sceneLoops + " 轮未识别业务场景", context(st, ctx.raw));
                st.stage = Stage.TRANSFER;
                return true;
            }
            ctx.say("为了给您准确的清单，先确认一件事：这笔是货物贸易（有实物进出口、需要报关单或提单）、"
                    + "服务贸易（技术、咨询、云服务、广告这类），还是资本项下（股权投资、增资、外债）？");
            return true;
        }

        st.scene = detected;
        st.slots.put("scene", detected.name());
        ctx.say("这笔按「" + detected.label() + "」处理。");
        st.stage = Stage.S2_PRODUCT;
        return false;
    }

    private boolean nodeProduct(SessionState st, Ctx ctx) {
        List<ProductSpec> catalog = productCatalog.forScene(st.scene.name());
        ctx.trace.addTool("product.catalog");
        List<ProductSpec> missing = catalog.stream().filter(p -> !st.products.contains(p.code())).toList();

        if (!missing.isEmpty()) {
            String detail = missing.stream()
                    .map(m -> m.name() + "（开通条件：" + m.condition() + "）")
                    .collect(Collectors.joining("；"));
            st.slots.put("missingProducts", missing.stream().map(ProductSpec::code).collect(Collectors.joining(",")));
            ctx.say("当前主体还缺这些产品权限：" + detail + "。材料可以先准备，但提交前需要先开通。");
            cite(st, ctx, missing.get(0).name() + " 开通条件", sceneProducts(st.scene), Set.of(st.scene.name()), 1, false);
        } else {
            ctx.say("这个场景所需的产品都已开通，可以直接准备材料。");
        }
        st.stage = Stage.S3_CHECKLIST;
        return false;
    }

    private boolean nodeChecklist(SessionState st, Ctx ctx) {
        Set<String> owned = new LinkedHashSet<>(st.products);
        ctx.trace.addTool("material.rules");
        Set<String> catalogCodes = productCatalog.forScene(st.scene.name()).stream()
                .map(ProductSpec::code).collect(Collectors.toCollection(LinkedHashSet::new));
        owned.retainAll(catalogCodes);
        boolean productGap = !catalogCodes.isEmpty() && owned.isEmpty();

        BigDecimal amount = parseAmount(ctx.canonical);
        String currency = detectCurrency(ctx.canonical);
        // 规则解析不出金额时，用归一那一步模型带回的数值兜底。
        // 仍然不放宽标准：模型只允许填客户明确说过的金额，没说就是 null（见 IntentNormalizer 提示词）。
        if (amount == null) {
            amount = amountFromSlots(st);
        }
        // 客户一个币种都没提时，detectCurrency 会默认 USD；如果模型给出了更明确的币种，以模型为准
        if (!mentionsCurrency(ctx.canonical)) {
            String llmCurrency = st.slots.get("llm.currency");
            if (llmCurrency != null && !llmCurrency.isBlank()) {
                currency = llmCurrency;
            }
        }
        BigDecimal quota = quotaOf(st, currency);

        Set<String> missingNames = productGap
                ? catalogCodes.stream().map(this::productName)
                    .collect(Collectors.toCollection(LinkedHashSet::new))
                : Set.of();

        Checklist checklist = ruleEngine.build(
                st.scene,
                CustomerProfile.KYB_PASSED.equalsIgnoreCase(st.slots.get("kyb")),
                String.valueOf(st.slots.get("kyb")),
                owned,
                missingNames,
                amount,
                quota,
                currency);

        ctx.checklist.addAll(checklist.items());
        checklist.notes().forEach(ctx::note);

        ctx.say("按「" + st.scene.label() + "」准备，清单如下。");
        ctx.checklistSlot();
        Set<String> relevantProducts = sceneProducts(st.scene);
        cite(st, ctx, st.scene.label() + "材料清单", relevantProducts, Set.of(st.scene.name()), 2, true);
        cite(st, ctx, "材料格式要求 常见退回原因", relevantProducts, Set.of(), 1, false);
        // 只在真的超额度时引用拆单规则，否则就是「引用不支持结论」——引用准确率会被拉低
        if (amount != null && quota.signum() > 0 && amount.compareTo(quota) > 0) {
            cite(st, ctx, "额度管理与拆单规则", relevantProducts, Set.of(), 1, false);
        }

        st.stage = Stage.S4_INTEGRATION;
        return false;
    }

    private boolean nodeIntegration(SessionState st, Ctx ctx) {
        List<ApiSpec> available = apiCatalog.forScene(st.scene.name(), st.products);
        ctx.trace.addTool("api.catalog");
        List<ApiSpec> businessApis = available.stream()
                .filter(a -> a.product() != null && !a.product().isBlank())
                .toList();

        if (businessApis.isEmpty()) {
            if (st.slots.containsKey("missingProducts")) {
                ctx.say("产品开通之后才能联调。开通路径：先完成企业认证，再在控制台申请对应产品，"
                        + "开通后接口会自动出现在您的调用权限里。");
                st.stage = Stage.S5_DONE;
                return false;
            }
            ctx.say("这个场景目前还没有开放自助接口，需要走合规预审后由人工受理。");
            cite(st, ctx, st.scene.label() + "材料清单", sceneProducts(st.scene), Set.of(st.scene.name()), 1, false);
            ctx.transfer = new TransferInfo(RouteTarget.HUMAN, "该场景无自助接口", context(st, ctx.raw));
            st.stage = Stage.TRANSFER;
            return true;
        }

        StringBuilder apiList = new StringBuilder("接口清单：");
        for (ApiSpec api : businessApis) {
            apiList.append("\n- ").append(api.method()).append(' ').append(api.path())
                    .append("（").append(api.name()).append("）");
        }
        ctx.say(apiList.toString());
        ctx.say("必填参数：" + businessApis.get(0).params().stream()
                .filter(p -> p.contains("必填") || !p.contains("（可选）"))
                .limit(5).collect(Collectors.joining("；")) + "。");
        ctx.say("联调顺序建议：先调额度查询接口确认可用额度，再提交业务接口拿到 requestId，"
                + "最后用状态查询接口轮询结果。");

        businessApis.forEach(api -> cite(st, ctx, api.name() + " 接口参数", st.products,
                Set.of(st.scene.name()), 1, false));
        cite(st, ctx, "常见报错码 排查顺序", st.products, Set.of(), 1, false);

        st.stage = Stage.S5_DONE;
        return false;
    }

    private boolean nodeDone(SessionState st, Ctx ctx) {
        String m = ctx.canonical;
        if (!ctx.rewound && mentionsError(m)) {
            ctx.rewound = true;
            st.stage = Stage.S4_INTEGRATION;
            ctx.say("我们回到联调这一步，按错误码给你排查顺序。");
            return false;
        }
        if (!ctx.rewound && mentionsMaterial(m)) {
            ctx.rewound = true;
            st.stage = Stage.S3_CHECKLIST;
            ctx.say("我们回到材料清单这一步。");
            return false;
        }
        ctx.say("到这里接入路径就清晰了：准备材料 → 提交材料 → 联调验证。"
                + "联调里出现具体报错码，把错误码发我，我按错误码给你排查顺序；"
                + "需要人工介入的话，我可以建工单转给技术同事。");
        return true;
    }

    // ---------------------------------------------------------------- 检索与引用

    /**
     * 检索并挂引用。
     *
     * <p>products 过滤参数是「本场景相关产品」的并集，而不是「客户已开通产品」。
     * 原因是一个真实踩过的坑：客户没开通服务贸易付款时，「服务贸易材料清单」这篇
     * 恰好因为产品不匹配被过滤掉，于是最该看到的那篇反而检索不到 —— 过滤的目的是
     * 排除无关产品，不是排除客户即将开通的那个产品。
     */
    private void cite(SessionState st, Ctx ctx, String query, Set<String> products,
                      Set<String> scenes, int topK, boolean critical) {
        List<HybridRetriever.Scored> hits = retriever.search(terms.canonicalize(query), products, scenes, topK);
        boolean any = false;
        for (HybridRetriever.Scored hit : hits) {
            boolean accepted = hit.score() >= props.retrieval().threshold();
            // 召回但被阈值挡下的也要记：只记 citations 只能知道用了哪几篇，
            // 不知道有多少篇明明召回了却没被采用 —— 后者才是「引用准确率」的分母
            ctx.trace.addRetrieval(new RetrievalHit(query,
                    hit.chunk().docId(), hit.chunk().section(),
                    round(hit.score()), round(hit.bm25Score()), round(hit.vectorScore()), accepted));
            if (accepted) {
                any = true;
                addCitation(ctx, citationMapper.toCitation(hit));
            } else if (ctx.candidates.size() < 3) {
                ctx.candidates.add(hit.chunk().docId() + "#" + hit.chunk().section());
            }
        }
        if (!any && critical) {
            ctx.criticalMiss = true;
        }
    }

    private static void addCitation(Ctx ctx, Citation citation) {
        boolean exists = ctx.citations.stream().anyMatch(c -> c.ref().equals(citation.ref()));
        if (!exists) {
            ctx.citations.add(citation);
        }
    }

    // ---------------------------------------------------------------- 小工具

    private String productName(String code) {
        return productCatalog.all().stream()
                .filter(p -> p.code().equals(code)).map(ProductSpec::name)
                .findFirst().orElse(code);
    }

    /** 某个场景下的全部产品编码；UNKNOWN 场景返回空集合（不做产品过滤） */
    private Set<String> sceneProducts(Scene scene) {
        if (scene == Scene.UNKNOWN) {
            return Set.of();
        }
        return productCatalog.forScene(scene.name()).stream()
                .map(ProductSpec::code)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /** 模型归一那一步带回的金额；不存在或格式非法都返回 null，不抛异常 */
    private static BigDecimal amountFromSlots(SessionState st) {
        String raw = st.slots.get("llm.amount");
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            BigDecimal v = new BigDecimal(raw);
            return v.signum() > 0 ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean mentionsCurrency(String text) {
        String m = text == null ? "" : text.toLowerCase(Locale.ROOT);
        return m.contains("美元") || m.contains("美金") || m.contains("usd")
                || m.contains("欧元") || m.contains("eur")
                || m.contains("人民币") || m.contains("cny")
                || m.contains("港币") || m.contains("hkd")
                || m.contains("英镑") || m.contains("gbp")
                || m.contains("日元") || m.contains("jpy");
    }

    private static BigDecimal quotaOf(SessionState st, String currency) {
        String raw = st.slots.get("quota." + currency);
        if (raw == null || raw.isBlank()) {
            return BigDecimal.ZERO;
        }
        try {
            return new BigDecimal(raw);
        } catch (NumberFormatException e) {
            return BigDecimal.ZERO;
        }
    }

    static BigDecimal parseAmount(String text) {
        Matcher m = AMOUNT.matcher(text);
        if (!m.find()) {
            return null;
        }
        BigDecimal value = new BigDecimal(m.group(1));
        if (m.group(2) != null) {
            value = value.multiply(BigDecimal.valueOf(10_000));
        }
        return value;
    }

    static String detectCurrency(String text) {
        String m = text == null ? "" : text.toLowerCase(Locale.ROOT);
        if (m.contains("eur") || m.contains("欧元")) {
            return "EUR";
        }
        if (m.contains("cny") || m.contains("人民币")) {
            return "CNY";
        }
        return "USD";
    }

    private static boolean mentionsError(String text) {
        return text.contains("报错") || text.contains("错误码") || text.contains("失败")
                || text.matches(".*\\b4\\d{3}\\b.*");
    }

    private static boolean mentionsMaterial(String text) {
        return text.contains("材料") || text.contains("清单") || text.contains("补交") || text.contains("补充");
    }

    private static String kybLabel(String status) {
        if (status == null) {
            return "未提交";
        }
        return switch (status.toUpperCase(Locale.ROOT)) {
            case "PASSED" -> "已认证";
            case "PENDING" -> "审核中";
            default -> "未提交";
        };
    }

    private static String context(SessionState st, String message) {
        return "客户=" + st.customerId
                + "；阶段=" + st.stage.label()
                + "；场景=" + st.scene.label()
                + "；客户描述=" + (message == null ? "" : message);
    }

    private static double round(double v) {
        return Math.round(v * 1000) / 1000.0;
    }

    // ---------------------------------------------------------------- 上下文

    private static final class Ctx {
        final String raw;
        final String canonical;
        final TurnTrace trace;
        final StringBuilder text = new StringBuilder();
        final List<Citation> citations = new ArrayList<>();
        final List<MaterialItem> checklist = new ArrayList<>();
        final List<String> notes = new ArrayList<>();
        final List<String> candidates = new ArrayList<>();
        TransferInfo transfer;
        boolean criticalMiss;
        boolean rewound;

        Ctx(String raw, String canonical, TurnTrace trace) {
            this.raw = raw == null ? "" : raw;
            this.canonical = canonical == null ? "" : canonical;
            this.trace = trace == null ? new TurnTrace("-", null, 0, this.raw) : trace;
            if (this.trace.canonical == null) {
                this.trace.canonical = this.canonical;
            }
        }

        void say(String sentence) {
            if (sentence == null || sentence.isBlank()) {
                return;
            }
            if (text.length() > 0) {
                text.append('\n');
            }
            text.append(sentence);
        }

        /** 清单占位：清单要出现在「清单如下」这句之后，而不是堆到回答末尾 */
        void checklistSlot() {
            text.append(CHECKLIST_SLOT);
        }

        void note(String note) {
            if (note != null && !note.isBlank() && !notes.contains(note)) {
                notes.add(note);
            }
        }

        ReplyDraft toDraft() {
            StringBuilder body = new StringBuilder(text);
            String rendered = renderChecklist();
            int slot = body.indexOf(CHECKLIST_SLOT);
            if (slot >= 0) {
                body.replace(slot, slot + CHECKLIST_SLOT.length(), rendered.isEmpty() ? "" : "\n" + rendered);
            } else if (!rendered.isEmpty()) {
                body.append('\n').append(rendered);
            }
            if (!notes.isEmpty()) {
                body.append('\n').append("注意事项：");
                for (String note : notes) {
                    body.append('\n').append("- ").append(note);
                }
            }
            if (transfer != null) {
                body.append('\n').append("已转").append(transfer.target().label())
                        .append("，原因：").append(transfer.reason()).append("。");
            }
            return new ReplyDraft(body.toString(), List.copyOf(citations), List.copyOf(checklist),
                    transfer, null, criticalMiss);
        }

        private String renderChecklist() {
            if (checklist.isEmpty()) {
                return "";
            }
            StringBuilder out = new StringBuilder("材料清单：");
            int index = 1;
            for (MaterialItem item : checklist) {
                out.append('\n').append(index++).append(". ").append(item.name())
                        .append(item.required() ? "（必交）" : "（选交）")
                        .append(" —— ").append(item.note());
            }
            return out.toString();
        }
    }
}
