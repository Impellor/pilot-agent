package com.pb.pilot.model;

/**
 * 转人工 / 转其他团队的上下文。必须带 context，否则接手的人要从头问一遍，
 * 客户体验比「没转」更差。
 */
public record TransferInfo(RouteTarget target, String reason, String context) {
}
