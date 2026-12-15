package com.pb.pilot.api;

import com.pb.pilot.eval.RegressionRunner;
import com.pb.pilot.graph.CheckpointStore;
import com.pb.pilot.knowledge.DocStore;
import com.pb.pilot.knowledge.KnowledgeIndex;
import com.pb.pilot.knowledge.TermDictionary;
import com.pb.pilot.llm.ConfiguredLlmClient;
import com.pb.pilot.model.ChatReply;
import com.pb.pilot.model.ChatRequest;
import com.pb.pilot.model.SessionState;
import com.pb.pilot.service.ChatService;
import com.pb.pilot.tools.TicketService;
import com.pb.pilot.trace.TraceRecorder;
import com.pb.pilot.trace.TurnTrace;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class PilotController {

    private final ChatService chatService;
    private final CheckpointStore store;
    private final TermDictionary terms;
    private final DocStore docs;
    private final KnowledgeIndex retriever;
    private final TicketService tickets;
    private final RegressionRunner regression;
    private final TraceRecorder traceRecorder;
    private final ConfiguredLlmClient llm;

    public PilotController(ChatService chatService, CheckpointStore store, TermDictionary terms,
                           DocStore docs, KnowledgeIndex retriever, TicketService tickets,
                           RegressionRunner regression, TraceRecorder traceRecorder,
                           ConfiguredLlmClient llm) {
        this.chatService = chatService;
        this.store = store;
        this.terms = terms;
        this.docs = docs;
        this.retriever = retriever;
        this.tickets = tickets;
        this.regression = regression;
        this.traceRecorder = traceRecorder;
        this.llm = llm;
    }

    @PostMapping("/chat")
    public ChatReply chat(@RequestBody ChatRequest request) {
        return chatService.chat(request);
    }

    @GetMapping("/session/{id}")
    public ResponseEntity<SessionState> session(@PathVariable String id) {
        return chatService.session(id).map(ResponseEntity::ok).orElseGet(() -> ResponseEntity.notFound().build());
    }

    @PostMapping("/session/{id}/reset")
    public Map<String, Object> reset(@PathVariable String id) {
        chatService.reset(id);
        return Map.of("sessionId", id, "reset", true);
    }

    @GetMapping("/terms")
    public List<TermDictionary.Term> terms() {
        return terms.all();
    }

    @PostMapping("/eval/regression")
    public RegressionRunner.Report regression() {
        return regression.run();
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "UP");
        body.put("chunks", docs.all().size());
        body.put("terms", terms.all().size());
        body.put("sessions", store.size());
        body.put("store", store.kind());
        body.put("tickets", tickets.size());
        body.put("llm", llm.kind());
        body.put("index", retriever.kind());
        body.put("embedding", retriever.embeddingKind());
        body.put("traces", traceRecorder.size());
        return body;
    }

    /** 索引底座状态：实际在服务的是 memory 还是 qdrant、有没有降级、collection 与维度 */
    @GetMapping("/index/status")
    public Map<String, Object> indexStatus() {
        return retriever.indexStatus();
    }

    /** 向量通道状态：现在是真模型在算，还是已经降级到哈希 */
    @GetMapping("/embedding/status")
    public Map<String, Object> embeddingStatus() {
        return retriever.embeddingStatus();
    }

    /** 当前模型接入方式。disabled 时说明「这次是规则答的」，避免把降级当成能力 */
    @GetMapping("/llm/status")
    public Map<String, Object> llmStatus() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("kind", llm.kind());
        body.put("enabled", llm.enabled());
        body.put("note", llm.statusNote());
        return body;
    }

    /** 一次会话的逐轮轨迹：定位「这一轮为什么答错了」从这里开始 */
    @GetMapping("/trace/{sessionId}")
    public List<TurnTrace> trace(@PathVariable String sessionId) {
        return traceRecorder.bySession(sessionId);
    }

    @GetMapping("/trace/recent")
    public List<TurnTrace> recentTraces(@RequestParam(name = "limit", defaultValue = "20") int limit) {
        return traceRecorder.recent(limit);
    }

    /** 汇总指标：通过率、转人工率、平均检索分、平均延迟 —— 单条回复好看不算数 */
    @GetMapping("/trace/summary")
    public TraceRecorder.Summary traceSummary(@RequestParam(name = "limit", defaultValue = "200") int limit) {
        return traceRecorder.summary(limit);
    }

    /** 调试用：看清每条切片的分数构成，定位「引用为什么不准」 */
    @GetMapping("/debug/search")
    public List<Map<String, Object>> search(@RequestParam("q") String query) {
        return retriever.search(terms.canonicalize(query), null, null, 8).stream()
                .map(s -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("docId", s.chunk().docId());
                    row.put("section", s.chunk().section());
                    row.put("title", s.chunk().title());
                    row.put("score", Math.round(s.score() * 1000) / 1000.0);
                    row.put("bm25", Math.round(s.bm25Score() * 1000) / 1000.0);
                    row.put("vector", Math.round(s.vectorScore() * 1000) / 1000.0);
                    return row;
                }).toList();
    }
}
