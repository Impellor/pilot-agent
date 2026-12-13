package com.pb.pilot.llm;

/** 一次调用的结果。ok=false 时 text 无意义，note 说明原因（超时 / 非 200 / 空内容）。 */
public record LlmResult(boolean ok, String text, String model, int tokensIn, int tokensOut,
                        long latencyMs, String note) {

    public static LlmResult fail(String model, String note, long latencyMs) {
        return new LlmResult(false, null, model, 0, 0, latencyMs, note);
    }
}
