package com.pb.pilot.trace;

/**
 * 一次模型调用的记录。字段刻意与 Langfuse 的 generation 对齐
 * （model / promptVersion / usage / latency），后续换成推 Langfuse ingestion API 时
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
