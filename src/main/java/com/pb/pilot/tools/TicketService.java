package com.pb.pilot.tools;

import com.pb.pilot.model.TransferInfo;
import com.pb.pilot.model.RouteTarget;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * createTicket 工具：唯一的写操作，必须二次确认。
 *
 * <p>设计上刻意做成「先挂起、再确认」两步：写操作一旦由模型自主触发，
 * 客户可能在自己都没意识到的情况下建了一堆工单。确认这一步是给人留的。
 */
@Component
public class TicketService {

    public record Ticket(String ticketNo, String customerId, String sessionId, String summary,
                         String assignee, Instant createdAt) {
    }

    private final AtomicInteger seq = new AtomicInteger(1000);
    private final Map<String, Ticket> tickets = new ConcurrentHashMap<>();

    public Ticket create(String customerId, String sessionId, TransferInfo transfer, String context) {
        String no = "T" + System.currentTimeMillis() % 100000 + seq.incrementAndGet();
        Ticket ticket = new Ticket(no, customerId, sessionId, context,
                transfer == null ? "tech-support" : assigneeOf(transfer.target()), Instant.now());
        tickets.put(no, ticket);
        return ticket;
    }

    public Ticket find(String ticketNo) {
        return tickets.get(ticketNo);
    }

    public int size() {
        return tickets.size();
    }

    private static String assigneeOf(RouteTarget target) {
        return switch (target) {
            case HUMAN -> "compliance-review";
            case SALES -> "sales-ops";
            case CUSTOMER_SERVICE -> "service-desk";
            case PILOT -> "tech-support";
        };
    }
}
