package com.pb.pilot.graph;

import java.util.function.Supplier;

public interface SessionMutex {

    <T> T withLock(String sessionId, Supplier<T> action);
}
