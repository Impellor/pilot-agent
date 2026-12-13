package com.pb.pilot.trace;

/**
 * 一次模型调用的记录。字段按 trace → span → generation 的通用层级设计
 * （model / promptVersion / usage / latency），后续外送观测平台时
 * 不需要重新设计数据结构，只是换个出口。
 */
public record LlmCall(
        String purpose,
        String model,
        String promptVersion,
        int tokensIn,
        int tokensOut,
        long latencyMs,
        boolean ok,
        String note
) {
    public static LlmCall skipped(String purpose, String reason) {
        return new LlmCall(purpose, "-", "-", 0, 0, 0, false, reason);
    }
}
