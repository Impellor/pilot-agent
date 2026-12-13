package com.pb.pilot.llm;

/**
 * 模型调用的最小抽象。
 *
 * <p>只有三种实现，且都必须是「可降级」的：没有 key、超时、返回非法 JSON，
 * 任何一种情况都不能让一次对话失败 —— 接入助手的可用性比模型的聪明程度重要。
 */
public interface LlmClient {

    /** disabled / openai / fixture，出现在健康检查与 trace 里，便于确认当前跑的是哪种 */
    String kind();

    boolean enabled();

    LlmResult complete(LlmRequest request);
}
