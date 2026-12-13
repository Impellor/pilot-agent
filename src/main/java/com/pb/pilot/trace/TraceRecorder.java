package com.pb.pilot.trace;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pb.pilot.config.PilotProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

/**
 * 轨迹记录器：一行 JSON 落到日志，同时留一份在内存环形缓冲里供接口查询。
 *
 * <p>为什么是「日志 + 内存 + 外送」三条出口：
 * 日志给 grep / 导入 ELK；内存环形缓冲给本地接口即时查看（不依赖外部服务）；
 * Langfuse 出口给跨实例聚合、按客户/场景切片、按 promptVersion 对比成本与延迟。
 * 三者用的是同一份 TurnTrace，不是为了三个出口各写一套采集。
 *
 * <p>外送失败不影响记录：sink 内部丢弃并计数，本地的日志与内存副本照旧。
 *
 * <p>日志用单行 JSON：grep 一条会话、awk 统计通过率、导入 ELK 都能直接吃。
 */
@Component
public class TraceRecorder {

    private static final Logger log = LoggerFactory.getLogger("pilot.trace");

    private final ObjectMapper mapper;
    private final int capacity;
    private final Deque<TurnTrace> ring;
    private final TraceSink sink;

    public TraceRecorder(ObjectMapper mapper, PilotProperties props, TraceSink sink) {
        this.mapper = mapper;
        this.capacity = Math.max(10, props.trace().recentLimit());
        this.ring = new ArrayDeque<>(capacity);
        this.sink = sink;
    }

    public void record(TurnTrace trace) {
        if (trace == null) {
            return;
        }
        try {
            log.info(mapper.writeValueAsString(trace));
        } catch (Exception e) {
            log.warn("trace 序列化失败: {}", e.getMessage());
        }
        synchronized (ring) {
            ring.addFirst(trace);
            while (ring.size() > capacity) {
                ring.removeLast();
            }
        }
        // 外送是最后一步且不阻塞：sink 自己入队，观测链路出问题不能影响这一轮已经给出的回答
        try {
            sink.accept(trace);
        } catch (Exception e) {
            log.warn("trace 外送失败: {}", e.getMessage());
        }
    }

    public TraceSink sink() {
        return sink;
    }

    public List<TurnTrace> recent(int limit) {
        int n = Math.max(1, Math.min(limit, capacity));
        synchronized (ring) {
            return ring.stream().limit(n).toList();
        }
    }

    public List<TurnTrace> bySession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        synchronized (ring) {
            return ring.stream()
                    .filter(t -> sessionId.equals(t.sessionId))
                    .collect(Collectors.toList());
        }
    }

    public int size() {
        synchronized (ring) {
            return ring.size();
        }
    }

    /** 汇总指标：这些数字才回答得了「平台有没有用」，而不是单看某一条回复 */
    public Summary summary(int limit) {
        List<TurnTrace> list = recent(limit);
        long total = list.size();
        long llmTurns = list.stream().filter(TurnTrace::llmUsed).count();
        long transferred = list.stream().filter(t -> t.transferTarget != null).count();
        long criticalMiss = list.stream().filter(t -> t.criticalMiss).count();
        double avgRetrieval = list.stream().flatMap(t -> t.retrievals.stream())
                .mapToDouble(RetrievalHit::score).average().orElse(0);
        double avgLatency = total == 0 ? 0
                : Math.round(list.stream().mapToDouble(t -> t.elapsedMs).average().orElse(0) * 1000) / 1000.0;
        return new Summary(total, llmTurns, transferred, criticalMiss,
                Math.round(avgRetrieval * 1000) / 1000.0, avgLatency);
    }

    public record Summary(long turns, long llmTurns, long transferred, long criticalMiss,
                          double avgTopScore, double avgLatencyMs) {
        @Override
        public String toString() {
            return String.format(Locale.ROOT,
                    "turns=%d llm=%d transfer=%d criticalMiss=%d avgScore=%.3f avgLatency=%.3fms",
                    turns, llmTurns, transferred, criticalMiss, avgTopScore, avgLatencyMs);
        }
    }
}
