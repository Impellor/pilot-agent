package com.pb.pilot.graph;

public class SessionBusyException extends RuntimeException {

    public SessionBusyException(String sessionId) {
        super("会话正被另一个请求处理：" + sessionId);
    }
}
