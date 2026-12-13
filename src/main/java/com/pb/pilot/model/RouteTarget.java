package com.pb.pilot.model;

/**
 * 路由目标。四条流向在路由层一次定完，下游不再做二次判断。
 */
public enum RouteTarget {

    PILOT("接入向导"),
    CUSTOMER_SERVICE("智能客服"),
    SALES("销售"),
    HUMAN("人工审核");

    private final String label;

    RouteTarget(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }
}
