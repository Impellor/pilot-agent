package com.pb.pilot.llm;

/** 一次调用的输入。purpose 用于在 trace 里区分用途，将来不同用途可以用不同模型与预算。 */
public record LlmRequest(String purpose, String system, String user, boolean jsonMode) {
}
