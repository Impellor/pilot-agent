package com.pb.pilot.model;

/**
 * 一次路由判定的结果。带上 reason 是为了可观测：路由错误是合并入口后最大的新故障模式，
 * 没有 reason 就没法统计「该走引航的走到了客服」有多少。
 */
public record RouteDecision(RouteTarget target, String reason) {

    public boolean isPilot() {
        return target == RouteTarget.PILOT;
    }

    public static RouteDecision pilot(String reason) {
        return new RouteDecision(RouteTarget.PILOT, reason);
    }
}
