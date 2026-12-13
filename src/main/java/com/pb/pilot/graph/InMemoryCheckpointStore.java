package com.pb.pilot.graph;

import com.pb.pilot.config.PilotProperties;
import com.pb.pilot.model.SessionState;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 内存检查点，仅用于本地开发与演示。
 *
 * <p>它有两个生产环境不可接受的缺陷，所以必须能一键切到 Redis：
 * 一是跨实例不共享（请求被负载均衡打到另一台就丢状态）；
 * 二是发版即清空（客户聊到一半遇到发布，第二天回来发现要从头回答）。
 */
@Component
public class InMemoryCheckpointStore implements CheckpointStore {

    private record Entry(SessionState state, Instant expiresAt) {
    }

    private final Map<String, Entry> store = new ConcurrentHashMap<>();
    private final Duration ttl;

    public InMemoryCheckpointStore(PilotProperties props) {
        this.ttl = props.session().ttl();
    }

    @Override
    public Optional<SessionState> load(String sessionId) {
        Entry entry = store.get(sessionId);
        if (entry == null) {
            return Optional.empty();
        }
        if (entry.expiresAt().isBefore(Instant.now())) {
            store.remove(sessionId);
            return Optional.empty();
        }
        return Optional.of(entry.state());
    }

    @Override
    public void save(SessionState state) {
        state.checkpointAt = Instant.now();
        store.put(state.sessionId, new Entry(state, Instant.now().plus(ttl)));
    }

    @Override
    public void delete(String sessionId) {
        store.remove(sessionId);
    }

    @Override
    public int size() {
        return store.size();
    }

    @Override
    public String kind() {
        return "memory";
    }
}
