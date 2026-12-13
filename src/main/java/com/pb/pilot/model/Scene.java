package com.pb.pilot.model;

import java.util.List;
import java.util.Locale;

/**
 * 业务场景枚举。客户不会说「货物贸易」，他说「给老外打货款」，
 * 所以这里的关键词表承担「口语 → 标准场景」的归一职责，是 S1 节点的判定依据。
 */
public enum Scene {

    GOODS_TRADE("货物贸易", List.of("货物", "进口", "出口", "报关", "提单", "发票", "物流", "设备", "货款", "货款", "采购", "原材料", "备件")),
    SERVICE_TRADE("服务贸易", List.of("服务", "订阅", "云", "咨询", "广告", "技术", "软件", "saas", "授权", "佣金", "技术服务费")),
    CAPITAL("资本项下", List.of("资本", "股权", "投资", "增资", "外债", "odi", "fdi", "分红", "利润汇出")),
    UNKNOWN("未识别", List.of());

    private final String label;
    private final List<String> keywords;

    Scene(String label, List<String> keywords) {
        this.label = label;
        this.keywords = keywords;
    }

    public String label() {
        return label;
    }

    /** 命中关键词数最多的场景；全部未命中返回 UNKNOWN。 */
    public static Scene detect(String text) {
        if (text == null || text.isBlank()) {
            return UNKNOWN;
        }
        String s = text.toLowerCase(Locale.ROOT);
        Scene best = UNKNOWN;
        int bestHit = 0;
        for (Scene scene : values()) {
            if (scene == UNKNOWN) {
                continue;
            }
            int hit = 0;
            for (String kw : scene.keywords) {
                if (s.contains(kw)) {
                    hit++;
                }
            }
            if (hit > bestHit) {
                bestHit = hit;
                best = scene;
            }
        }
        return best;
    }
}
