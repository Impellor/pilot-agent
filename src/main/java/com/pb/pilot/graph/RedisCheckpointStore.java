package com.pb.pilot.graph;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pb.pilot.config.PilotProperties;
import com.pb.pilot.model.SessionState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;
import java.util.Set;

/**
 * Redis 检查点，生产形态。
 *
 * <p>键设计（与设计文档一致）：{@code yh:session:{sessionId}} 存状态 JSON，TTL 7 天。
 * 选 Redis 不是因为「高性能」，而是两个硬需求：状态要跨实例存活；会话有寿命，
 * 一个 EXPIRE 就能清理，MySQL 存会话得另写定时任务且容易漏。
 */
@Component
@ConditionalOnProperty(prefix = "pilot.session", name = "store", havingValue = "redis")
public class RedisCheckpointStore implements CheckpointStore {

    private static final Logger log = LoggerFactory.getLogger(RedisCheckpointStore.class);
    private static final String KEY_PREFIX = "yh:session:";

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final Duration ttl;

    public RedisCheckpointStore(StringRedisTemplate redis, ObjectMapper mapper, PilotProperties props) {
        this.redis = redis;
        this.mapper = mapper;
        this.ttl = props.session().ttl();
        log.info("session store = redis, ttl = {}", ttl);
    }

    @Override
    public Optional<SessionState> load(String sessionId) {
        String json = redis.opsForValue().get(KEY_PREFIX + sessionId);
        if (json == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(mapper.readValue(json, SessionState.class));
        } catch (Exception e) {
            // 反序列化失败按「检查点损坏」处理：删掉，从 S0 重启（设计文档 §4 边界与保护）
            log.warn("检查点损坏，丢弃 session={}", sessionId, e);
            delete(sessionId);
            return Optional.empty();
        }
    }

    @Override
    public void save(SessionState state) {
        try {
            redis.opsForValue().set(KEY_PREFIX + state.sessionId,
                    mapper.writeValueAsString(state), ttl);
        } catch (Exception e) {
            throw new IllegalStateException("写检查点失败 session=" + state.sessionId, e);
        }
    }

    @Override
    public void delete(String sessionId) {
        redis.delete(KEY_PREFIX + sessionId);
    }

    @Override
    public int size() {
        Set<String> keys = redis.keys(KEY_PREFIX + "*");
        return keys == null ? 0 : keys.size();
    }

    @Override
    public String kind() {
        return "redis";
    }
}
