package com.pb.pilot.trace;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pb.pilot.config.PilotProperties;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * 把轨迹推到 Langfuse 的 ingestion 接口。
 *
 * <p>这里的取舍是「宁可丢 trace，不能拖慢对话」：
 * <ul>
 *   <li>写入不阻塞：{@code accept} 只往缓冲区追加，满了丢弃并计数，绝不 back-pressure 到业务线程；</li>
 *   <li>后台批量：攒够 batch-size 或等到 flush 窗口就发一次，减少请求数；</li>
 *   <li>不重试：429/5xx 只记录并丢弃。轨迹是观测数据，业务已经答完了，
 *       为它排队重试只会把内存堆满；要补数据应该从单行 JSON 日志重放，而不是在进程里积压。</li>
 * </ul>
 *
 * <p>没配置 host/key 时整体降级为空实现：本地起服务不需要 Langfuse 账号，
 * 与模型「无 key 自动降级」是同一个原则。降级原因在 {@code /api/langfuse/status} 可见，
 * 避免把「没打开」误当成「没有数据」。
 *
 * <p>缓冲用「锁 + 双端队列」而不是 BlockingQueue：队列里的东西必须对 {@link #flush()} 可见，
 * 否则刚答完一轮就调 flush 会看到 sent=0，看起来像推送失败（本地实测踩过这个坑）。
 * 队列里的元素在「被后台线程取走之前」一直留在这里，flush 可以直接接管并发出去。
 */
@Component
public class LangfuseTraceSink implements TraceSink {

    private static final Logger log = LoggerFactory.getLogger(LangfuseTraceSink.class);
    private static final int MAX_ERROR_LEN = 300;
    private static final int CAPACITY = 1024;
    private static final long LINGER_MS = 150;

    private final boolean enabled;
    private final String host;
    private final String authUser;
    private final String secretKey;
    private final int batchSize;
    private final long flushIntervalMs;
    private final Duration timeout;
    private final ObjectMapper mapper;
    private final String note;

    private final Deque<TurnTrace> pending = new ArrayDeque<>();
    private final Object lock = new Object();
    private final Object postLock = new Object();

    private final HttpClient http;
    private final AtomicLong accepted = new AtomicLong();
    private final AtomicLong sent = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong failedBatches = new AtomicLong();
    private final AtomicInteger inFlight = new AtomicInteger();
    private volatile String lastError = "";
    private volatile String lastFlushAt = "";
    private volatile boolean running;
    private Thread worker;

    public LangfuseTraceSink(PilotProperties props, ObjectMapper mapper) {
        this.mapper = mapper;
        PilotProperties.Langfuse cfg = props.trace() == null ? null : props.trace().langfuse();
        String h = cfg == null ? null : trimSlash(cfg.host());
        String pk = cfg == null ? null : cfg.publicKey();
        String sk = cfg == null ? null : cfg.secretKey();
        boolean keysReady = notBlank(pk) && notBlank(sk);
        this.enabled = cfg != null && cfg.enabled() && notBlank(h) && keysReady;
        this.host = h == null ? "" : h;
        this.authUser = cfg != null && notBlank(cfg.authUser()) ? cfg.authUser() : pk;
        this.secretKey = sk == null ? "" : sk;
        this.batchSize = cfg == null ? 20 : Math.max(1, cfg.batchSize());
        this.flushIntervalMs = cfg == null ? 5000 : Math.max(100, cfg.flushInterval().toMillis());
        this.timeout = cfg == null ? Duration.ofSeconds(10) : cfg.timeout();
        this.note = cfg == null || !cfg.enabled() ? "未开启 Langfuse 推送"
                : (!notBlank(h) || !keysReady) ? "缺少 host / public-key / secret-key，已降级"
                : "";
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        if (enabled) {
            start();
        }
        log.info("langfuse sink enabled={} host={} batch={} {}", enabled, host, batchSize, note);
    }

    @Override
    public void accept(TurnTrace trace) {
        if (!enabled || trace == null) {
            return;
        }
        accepted.incrementAndGet();
        synchronized (lock) {
            if (pending.size() >= CAPACITY) {
                dropped.incrementAndGet();
                return;
            }
            pending.addLast(trace);
            lock.notifyAll();
        }
    }

    /**
     * 主动推送：先等后台线程把手里那批发完，再自己接管剩余缓冲。
     * 最多等 3 秒，超时就返回当前状态，不把运维接口吊死。
     */
    @Override
    public void flush() {
        if (!enabled) {
            return;
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < deadline) {
            List<TurnTrace> batch;
            synchronized (lock) {
                batch = new ArrayList<>(pending);
                pending.clear();
            }
            if (!batch.isEmpty()) {
                send(batch);
            }
            synchronized (lock) {
                if (pending.isEmpty() && inFlight.get() == 0) {
                    return;
                }
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
        }
        log.warn("langfuse flush 超时，仍有 {} 条待发（inFlight={}）", pending.size(), inFlight.get());
    }

    @Override
    public String kind() {
        return enabled ? "langfuse" : "noop";
    }

    @Override
    public Status status() {
        return new Status(enabled, kind(), accepted.get(), sent.get(), dropped.get(),
                failedBatches.get(), note.isEmpty() ? lastError : note + " | " + lastError, lastFlushAt);
    }

    private void start() {
        running = true;
        worker = new Thread(this::loop, "pilot-trace-flush");
        worker.setDaemon(true);
        worker.start();
    }

    private void loop() {
        while (running) {
            try {
                List<TurnTrace> batch = takeBatch();
                if (batch.isEmpty()) {
                    continue;
                }
                try {
                    send(batch);
                } finally {
                    inFlight.decrementAndGet();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                lastError = cut(e.getClass().getSimpleName() + ": " + e.getMessage());
                failedBatches.incrementAndGet();
            }
        }
    }

    /**
     * 取一批。{@code inFlight} 在锁内加、在发完后减：
     * 这样 flush 只要看到 inFlight>0 就知道「东西已经被取走但还没发完」，不会提前返回。
     */
    private List<TurnTrace> takeBatch() throws InterruptedException {
        synchronized (lock) {
            while (running && pending.isEmpty()) {
                lock.wait(flushIntervalMs);
            }
            if (pending.isEmpty()) {
                return List.of();
            }
            // 攒批窗口：wait 会释放锁，这期间 accept 仍能入队，不会被后台线程卡住
            if (pending.size() < batchSize) {
                lock.wait(LINGER_MS);
            }
            List<TurnTrace> batch = new ArrayList<>(Math.min(batchSize, pending.size()));
            while (!pending.isEmpty() && batch.size() < batchSize) {
                batch.add(pending.pollFirst());
            }
            inFlight.incrementAndGet();
            return batch;
        }
    }

    private void send(List<TurnTrace> batch) {
        if (batch.isEmpty()) {
            return;
        }
        int turns = batch.size();
        List<Map<String, Object>> events = new ArrayList<>();
        for (TurnTrace t : batch) {
            events.addAll(LangfusePayloadBuilder.build(t));
        }
        try {
            post(events, turns);
        } catch (Exception e) {
            failedBatches.incrementAndGet();
            dropped.addAndGet(turns);
            lastError = cut(e.getClass().getSimpleName() + ": " + e.getMessage());
            log.warn("langfuse 推送失败: {}", lastError);
        }
    }

    private void post(List<Map<String, Object>> events, int turns) throws Exception {
        if (events.isEmpty()) {
            return;
        }
        String json = mapper.writeValueAsString(LangfusePayloadBuilder.envelope(events));
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(host + "/api/public/ingestion"))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Authorization", "Basic " + Base64.getEncoder().encodeToString(
                        (authUser + ":" + secretKey).getBytes(StandardCharsets.UTF_8)))
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> resp;
        // 后台线程与手动 flush 可能同时发：串行化，避免两个批次互相踩
        synchronized (postLock) {
            resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        }
        lastFlushAt = Instant.now().toString();

        int code = resp.statusCode();
        if (code / 100 == 2) {
            sent.addAndGet(turns);
            // 207 是部分成功：必须把 errors 打出来，否则数据少了还以为是推送成功了
            if (code == 207) {
                JsonNode errors = mapper.readTree(resp.body()).path("errors");
                if (errors.isArray() && !errors.isEmpty()) {
                    failedBatches.incrementAndGet();
                    lastError = cut(errors.path(0).toString());
                    log.warn("langfuse 部分事件被拒: {}", lastError);
                }
            }
            log.debug("langfuse 推送 {} 轮 / {} 个事件 -> {}", turns, events.size(), code);
            return;
        }
        failedBatches.incrementAndGet();
        dropped.addAndGet(turns);
        lastError = cut("HTTP " + code + " " + resp.body());
        log.warn("langfuse 推送失败 {}: {}", code, lastError);
    }

    @PreDestroy
    public void shutdown() {
        running = false;
        synchronized (lock) {
            lock.notifyAll();
        }
        if (worker != null) {
            worker.interrupt();
        }
        try {
            flush();
        } catch (Exception ignored) {
            // 停机路径不抛异常，避免掩盖真正的关闭错误
        }
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String trimSlash(String url) {
        if (url == null) {
            return null;
        }
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static String cut(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > MAX_ERROR_LEN ? s.substring(0, MAX_ERROR_LEN) : s;
    }
}
