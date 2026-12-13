package com.pb.pilot.model;

import java.util.List;

/**
 * 一次对话的完整返回。前端靠 stage 显示进度，靠 citations 做原文回链，
 * 靠 transfer 决定是否弹出转人工卡片。
 */
public record ChatReply(
        String sessionId,
        Stage stage,
        String stageLabel,
        RouteDecision route,
        String reply,
        List<MaterialItem> checklist,
        List<Citation> citations,
        TransferInfo transfer,
        String askConfirm,
        String ticketNo,
        String disclaimer,
        int turns
) {
}
