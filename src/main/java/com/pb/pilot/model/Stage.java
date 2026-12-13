package com.pb.pilot.model;

/**
 * 接入向导的阶段。接入不是一个问答，是一条有终点的流程，stage 就是这个流程的位置。
 */
public enum Stage {

    S0_IDENTIFY("识别客户"),
    S1_SCENE("确认业务场景"),
    S2_PRODUCT("核对已开通产品"),
    S3_CHECKLIST("生成材料清单"),
    S4_INTEGRATION("接口与联调指引"),
    S5_DONE("完成"),
    TRANSFER("转人工");

    private final String label;

    Stage(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }

    public boolean terminal() {
        return this == S5_DONE || this == TRANSFER;
    }
}
