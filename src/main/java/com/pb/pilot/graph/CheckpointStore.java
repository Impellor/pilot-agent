package com.pb.pilot.graph;

import com.pb.pilot.model.SessionState;

import java.util.Optional;

/**
 * 检查点存储。每节点结束写一次，因此它必须便宜：一次 JSON 序列化 + 一次写。
 *
 * <p>实现两种：{@link InMemoryCheckpointStore}（本地开发，零依赖）、
 * {@link RedisCheckpointStore}（生产形态，跨实例、跨发版存活）。
 */
public interface CheckpointStore {

    Optional<SessionState> load(String sessionId);

    void save(SessionState state);

    void delete(String sessionId);

    int size();

    String kind();
}
