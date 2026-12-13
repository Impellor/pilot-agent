package com.pb.pilot.api;

import com.pb.pilot.eval.RegressionRunner;
import com.pb.pilot.graph.CheckpointStore;
import com.pb.pilot.knowledge.DocStore;
import com.pb.pilot.knowledge.HybridRetriever;
import com.pb.pilot.knowledge.TermDictionary;
import com.pb.pilot.model.ChatReply;
import com.pb.pilot.model.ChatRequest;
import com.pb.pilot.model.SessionState;
import com.pb.pilot.service.ChatService;
import com.pb.pilot.tools.TicketService;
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
    private final HybridRetriever retriever;
    private final TicketService tickets;
    private final RegressionRunner regression;

    public PilotController(ChatService chatService, CheckpointStore store, TermDictionary terms,
                           DocStore docs, HybridRetriever retriever, TicketService tickets,
                           RegressionRunner regression) {
        this.chatService = chatService;
        this.store = store;
        this.terms = terms;
        this.docs = docs;
        this.retriever = retriever;
        this.tickets = tickets;
        this.regression = regression;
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
        return body;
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
