package com.pb.pilot.graph;

import com.pb.pilot.config.PilotProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * 会话级互斥：同一会话的两个请求必须串行。
 *
 * <p>为什么需要：客户开两个窗口，两个请求同时读改写同一份状态，
 * 后写的那次会覆盖前一次，客户会看到前后矛盾的答案。
 *
 * <p>局限（面试要主动讲）：本实现是 JVM 内锁，只在单实例下成立。
 * 多实例部署必须换成 Redis 的 {@code SET yh:lock:{sessionId} NX PX 30000}。
 * 这是「能讲清楚边界」和「假装没有边界」的区别。
 */
@Component
@ConditionalOnMissingBean(name = "redisSessionMutex")
public class LocalSessionMutex implements SessionMutex {

    private final Map<String, ReentrantLock> locks = new ConcurrentHashMap<>();
    private final long waitSeconds;

    public LocalSessionMutex(PilotProperties props) {
        this.waitSeconds = props.session().lockSeconds().toSeconds();
    }

    @Override
    public <T> T withLock(String sessionId, Supplier<T> action) {
        ReentrantLock lock = locks.computeIfAbsent(sessionId, k -> new ReentrantLock());
        boolean acquired = false;
        try {
            acquired = lock.tryLock(waitSeconds, TimeUnit.SECONDS);
            if (!acquired) {
                throw new SessionBusyException(sessionId);
            }
            return action.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SessionBusyException(sessionId);
        } finally {
            if (acquired) {
                lock.unlock();
            }
        }
    }
}
