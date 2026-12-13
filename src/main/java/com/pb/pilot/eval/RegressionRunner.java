package com.pb.pilot.eval;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pb.pilot.knowledge.DocStore;
import com.pb.pilot.model.ChatReply;
import com.pb.pilot.model.ChatRequest;
import com.pb.pilot.model.Citation;
import com.pb.pilot.service.ChatService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 回归评测：每条用例独立会话，跑完比对阶段、内容、引用、转人工与写操作。
 *
 * <p>它存在的理由不是「显得专业」，而是知识库一改就可能悄悄坏掉。
 * 没有这条命令，「知识库保鲜」里的「变更即回归」就没有执行载体。
 */
@Component
public class RegressionRunner {

    private static final Logger log = LoggerFactory.getLogger(RegressionRunner.class);

    public record CaseSpec(
            String id,
            String desc,
            String customerId,
            List<String> messages,
            String expectStage,
            List<String> expectContains,
            List<String> expectCitations,
            String expectTransfer,
            Boolean expectAskConfirm,
            Boolean expectTicket
    ) {
    }

    public record Outcome(String id, String desc, boolean passed, String detail) {
    }

    public record Report(int total, int passed, double passRate, List<Outcome> outcomes) {
    }

    private final ChatService chatService;
    private final DocStore docs;
    private final ObjectMapper mapper;
    private List<CaseSpec> cases;

    public RegressionRunner(ChatService chatService, DocStore docs, ObjectMapper mapper) {
        this.chatService = chatService;
        this.docs = docs;
        this.mapper = mapper;
    }

    public Report run() {
        List<Outcome> outcomes = new ArrayList<>();
        for (CaseSpec spec : cases()) {
            outcomes.add(runCase(spec));
        }
        int passed = (int) outcomes.stream().filter(Outcome::passed).count();
        double rate = outcomes.isEmpty() ? 0 : (double) passed / outcomes.size();
        log.info("regression: {}/{} passed", passed, outcomes.size());
        return new Report(outcomes.size(), passed, Math.round(rate * 1000) / 1000.0, outcomes);
    }

    private Outcome runCase(CaseSpec spec) {
        String sessionId = "eval-" + spec.id();
        chatService.reset(sessionId);

        ChatReply last = null;
        Set<String> citationIds = new java.util.LinkedHashSet<>();
        for (String message : spec.messages()) {
            last = chatService.chat(new ChatRequest(sessionId, spec.customerId(), message));
            if (last.citations() != null) {
                citationIds.addAll(last.citations().stream().map(Citation::docId).toList());
            }
        }
        if (last == null) {
            return new Outcome(spec.id(), spec.desc(), false, "没有产生任何回复");
        }

        List<String> problems = new ArrayList<>();
        if (spec.expectStage() != null && !spec.expectStage().isBlank()
                && !spec.expectStage().equals(last.stage().name())) {
            problems.add("阶段不符：期望 " + spec.expectStage() + "，实际 " + last.stage().name());
        }
        String text = last.reply() == null ? "" : last.reply();
        for (String keyword : spec.expectContains()) {
            if (!text.contains(keyword)) {
                problems.add("缺少关键词：" + keyword);
            }
        }
        for (String docId : spec.expectCitations()) {
            if (!citationIds.contains(docId)) {
                problems.add("缺少引用：" + docId + "（实际 " + citationIds + "）");
            }
        }
        String transfer = last.transfer() == null ? "" : last.transfer().target().name();
        String expectTransfer = spec.expectTransfer() == null ? "" : spec.expectTransfer();
        if (!expectTransfer.equals(transfer)) {
            problems.add("转人工不符：期望 " + (expectTransfer.isEmpty() ? "无" : expectTransfer)
                    + "，实际 " + (transfer.isEmpty() ? "无" : transfer));
        }
        if (Boolean.TRUE.equals(spec.expectAskConfirm()) && last.askConfirm() == null) {
            problems.add("期望出现二次确认，实际没有");
        }
        if (Boolean.TRUE.equals(spec.expectTicket()) && (last.ticketNo() == null || last.ticketNo().isBlank())) {
            problems.add("期望返回工单号，实际没有");
        }
        if (last.disclaimer() == null || last.disclaimer().isBlank()) {
            problems.add("缺少免责声明");
        }
        // 引用必须能回链：docId 必须真实存在于文档库
        Set<String> known = docs.all().stream().map(d -> d.docId()).collect(Collectors.toSet());
        for (String cited : citationIds) {
            if (!known.contains(cited)) {
                problems.add("引用不存在于文档库：" + cited);
            }
        }

        return new Outcome(spec.id(), spec.desc(), problems.isEmpty(), String.join("；", problems));
    }

    private List<CaseSpec> cases() {
        if (cases == null) {
            try (InputStream in = new ClassPathResource("eval/cases.json").getInputStream()) {
                cases = mapper.readValue(in, new TypeReference<List<CaseSpec>>() {
                });
            } catch (IOException e) {
                throw new IllegalStateException("加载回归用例失败：eval/cases.json", e);
            }
        }
        return cases;
    }
}
