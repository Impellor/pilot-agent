package com.pb.pilot.service;

import com.pb.pilot.config.PilotProperties;
import com.pb.pilot.guard.Guardrail;
import com.pb.pilot.graph.CheckpointStore;
import com.pb.pilot.graph.ReplyDraft;
import com.pb.pilot.graph.SessionGraph;
import com.pb.pilot.graph.SessionMutex;
import com.pb.pilot.model.ChatReply;
import com.pb.pilot.model.ChatRequest;
import com.pb.pilot.model.Citation;
import com.pb.pilot.model.GuardHit;
import com.pb.pilot.model.MaterialItem;
import com.pb.pilot.model.RouteDecision;
import com.pb.pilot.model.RouteTarget;
import com.pb.pilot.model.Scene;
import com.pb.pilot.model.SessionState;
import com.pb.pilot.model.TransferInfo;
import com.pb.pilot.route.Router;
import com.pb.pilot.tools.TicketService;
import com.pb.pilot.trace.TraceRecorder;
import com.pb.pilot.trace.TurnTrace;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * 一次请求的处理顺序：消息 → 待确认动作 → 护栏 → 路由 → 状态机 → 组装回答 → 写检查点。
 *
 * <p>顺序是有讲究的：护栏必须在路由之前。路由只判断业务归属，
 * 而「其他客户额度」这类越权请求既不属于接入也不属于客服，属于安全事件，
 * 先被护栏拦下才不会流到任何一个下游分支。
 *
 * <p>每一轮都会产生一份 {@link TurnTrace}，在 finally 里落盘 —— 放在 finally 是因为
 * 「出错的那一轮」恰恰是最需要被看见的，异常路径不能丢 trace。
 */
@Service
public class ChatService {

    private final CheckpointStore store;
    private final SessionMutex mutex;
    private final SessionGraph graph;
    private final Router router;
    private final Guardrail guardrail;
    private final TicketService tickets;
    private final TraceRecorder traceRecorder;
    private final PilotProperties props;

    public ChatService(CheckpointStore store,
                       SessionMutex mutex,
                       SessionGraph graph,
                       Router router,
                       Guardrail guardrail,
                       TicketService tickets,
                       TraceRecorder traceRecorder,
                       PilotProperties props) {
        this.store = store;
        this.mutex = mutex;
        this.graph = graph;
        this.router = router;
        this.guardrail = guardrail;
        this.tickets = tickets;
        this.traceRecorder = traceRecorder;
        this.props = props;
    }

    public ChatReply chat(ChatRequest request) {
        String sessionId = request.sessionId() == null || request.sessionId().isBlank()
                ? "anon-" + System.nanoTime()
                : request.sessionId();
        return mutex.withLock(sessionId, () -> doChat(request, sessionId));
    }

    public Optional<SessionState> session(String sessionId) {
        return store.load(sessionId);
    }

    public void reset(String sessionId) {
        store.delete(sessionId);
    }

    private ChatReply doChat(ChatRequest request, String sessionId) {
        SessionState st = store.load(sessionId)
                .orElseGet(() -> newSession(sessionId, request.customerId()));
        if (request.customerId() != null && !request.customerId().isBlank()) {
            st.customerId = request.customerId();
        }
        String message = request.message() == null ? "" : request.message().trim();
        st.remember("user", message);

        TurnTrace trace = new TurnTrace(sessionId, st.customerId, st.turns + 1, message);
        trace.stageBefore = st.stage.name();
        long started = System.nanoTime();
        ChatReply reply = null;
        try {
            reply = dispatch(st, message, trace);
            return reply;
        } finally {
            if (reply != null) {
                fillFromReply(trace, reply);
            }
            trace.stageAfter = st.stage.name();
            trace.scene = st.scene.name();
            trace.elapsedMs = Math.round((System.nanoTime() - started) / 1000.0) / 1000.0;
            traceRecorder.record(trace);
        }
    }

    private ChatReply dispatch(SessionState st, String message, TurnTrace trace) {
        // 1) 待确认的写操作优先：建工单是唯一的写操作，必须由人确认
        if (st.pendingConfirm != null) {
            trace.route = "CONFIRM";
            return handleConfirm(st, message, trace);
        }

        // 2) 护栏：命中即拦截，不参与加权
        Optional<GuardHit> hit = guardrail.check(message);
        if (hit.isPresent()) {
            GuardHit h = hit.get();
            trace.guardHit = h.target() + ":" + h.reason();
            trace.route = RouteTarget.PILOT.name();
            trace.routeReason = "guardrail";
            ChatReply reply = build(st, RouteDecision.pilot(h.reason()), h.reply(), List.of(), List.of(),
                    new TransferInfo(h.target(), h.reason(), summarize(st)), null, null);
            store.save(st);
            return reply;
        }

        // 3) 路由：存量业务 / 商务 / 其他一律分流，不进入接入状态机
        RouteDecision route = router.route(st, message);
        trace.route = route.target().name();
        trace.routeReason = route.reason();
        if (!route.isPilot()) {
            String text = switch (route.target()) {
                case CUSTOMER_SERVICE -> "这类问题是存量业务查询，归客服跟进。已帮您转过去，并把当前会话内容一并带上了。";
                case SALES -> "商务条款归销售同事答复。已转过去，他们会带着您的账户信息联系您。";
                default -> "这个需要人工同事处理，已转人工。";
            };
            ChatReply reply = build(st, route, text, List.of(), List.of(),
                    new TransferInfo(route.target(), route.reason(), summarize(st)), null, null);
            store.save(st);
            return reply;
        }

        // 4) 建工单意图：先挂起，等客户确认
        if (asksTicket(message)) {
            st.pendingConfirm = "TICKET";
            trace.route = "TICKET_ASK";
            ChatReply reply = build(st, route,
                    "可以。我会把本次会话的阶段、场景和已确认的信息一并带给技术同事。确认创建工单吗？回复「确认」即提交，回复「取消」放弃。",
                    List.of(), List.of(), null, "TICKET", null);
            store.save(st);
            return reply;
        }

        // 5) 状态机
        ReplyDraft draft = graph.run(st, message, trace);
        trace.criticalMiss = draft.knowledgeMiss();
        ChatReply reply = build(st, route, draft.text(), draft.checklist(), draft.citations(),
                draft.transfer(), draft.askConfirm(), null);
        store.save(st);
        return reply;
    }

    private ChatReply handleConfirm(SessionState st, String message, TurnTrace trace) {
        String m = message.toLowerCase(Locale.ROOT);
        if (m.contains("取消") || m.contains("不用") || m.contains("不要") || m.contains("算了")) {
            st.pendingConfirm = null;
            trace.route = "CONFIRM_CANCEL";
            return build(st, RouteDecision.pilot("取消建单"), "已取消建单，我们继续接入流程。",
                    List.of(), List.of(), null, null, null);
        }
        if (m.contains("确认") || m.contains("确定") || m.contains("可以") || m.contains("好的") || m.equals("是")) {
            TransferInfo transfer = new TransferInfo(RouteTarget.PILOT, "联调支持", summarize(st));
            TicketService.Ticket ticket = tickets.create(st.customerId, st.sessionId, transfer, summarize(st));
            trace.addTool("ticket.create");
            trace.route = "CONFIRM_TICKET";
            st.pendingConfirm = null;
            return build(st, RouteDecision.pilot("创建工单"),
                    "工单已创建，编号 " + ticket.ticketNo() + "，已派给 " + ticket.assignee()
                            + "，同事会带着本次会话的上下文联系您。",
                    List.of(), List.of(), null, null, ticket.ticketNo());
        }
        trace.route = "CONFIRM_WAIT";
        return build(st, RouteDecision.pilot("等待建单确认"),
                "需要建工单的话回复「确认」，不需要回复「取消」。", List.of(), List.of(), null, "TICKET", null);
    }

    private ChatReply build(SessionState st,
                            RouteDecision route,
                            String text,
                            List<MaterialItem> checklist,
                            List<Citation> citations,
                            TransferInfo transfer,
                            String askConfirm,
                            String ticketNo) {
        String body = text == null ? "" : text;
        if (transfer != null && !body.contains("已转" + transfer.target().label())) {
            body = body + "\n已转" + transfer.target().label() + "，原因：" + transfer.reason() + "。";
        }
        st.remember("assistant", body);
        return new ChatReply(st.sessionId, st.stage, st.stage.label(), route, body,
                checklist, citations, transfer, askConfirm, ticketNo, props.disclaimer(), st.turns);
    }

    private static void fillFromReply(TurnTrace trace, ChatReply reply) {
        trace.citationCount = reply.citations() == null ? 0 : reply.citations().size();
        trace.checklistSize = reply.checklist() == null ? 0 : reply.checklist().size();
        if (reply.transfer() != null) {
            trace.transferTarget = reply.transfer().target().name();
            trace.transferReason = reply.transfer().reason();
        }
        String body = reply.reply() == null ? "" : reply.reply();
        trace.replyPreview = body.length() > 160 ? body.substring(0, 160) + "…" : body;
    }

    private SessionState newSession(String sessionId, String customerId) {
        SessionState st = new SessionState();
        st.sessionId = sessionId;
        st.customerId = customerId;
        st.scene = Scene.UNKNOWN;
        return st;
    }

    private static boolean asksTicket(String message) {
        String m = message.toLowerCase(Locale.ROOT);
        // 「建个工单」「开个工单」中间会夹字，所以直接认「工单」；
        // 「工单进度」这类存量查询在路由层已经被分给客服，不会走到这里
        return m.contains("工单") || m.contains("人工支持") || m.contains("找人工") || m.contains("转技术");
    }

    private static String summarize(SessionState st) {
        return st.history.stream()
                .filter(t -> "user".equals(t.role()))
                .map(SessionState.Turn::text)
                .skip(Math.max(0, st.history.size() - 6))
                .collect(Collectors.joining(" / "));
    }
}
