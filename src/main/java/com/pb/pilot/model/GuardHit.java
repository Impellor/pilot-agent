package com.pb.pilot.model;

/**
 * 护栏命中结果。护栏不做加权平均，命中即拦截 —— 费率、合规、争议这三类
 * 一旦答错是赔付级别的风险，用平均分稀释等于放行。
 */
public record GuardHit(RouteTarget target, String reason, String reply) {
}
