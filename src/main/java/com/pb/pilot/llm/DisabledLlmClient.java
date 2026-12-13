package com.pb.pilot.llm;

/** 关闭状态：没有 key、未启用模型时使用。它让上层代码不必到处判空。 */
public class DisabledLlmClient implements LlmClient {

    @Override
    public String kind() {
        return "disabled";
    }

    @Override
    public boolean enabled() {
        return false;
    }

    @Override
    public LlmResult complete(LlmRequest request) {
        return LlmResult.fail("-", "llm 未启用，走规则判定", 0);
    }
}
