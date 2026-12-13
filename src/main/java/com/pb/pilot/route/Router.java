package com.pb.pilot.route;

import com.pb.pilot.model.RouteDecision;
import com.pb.pilot.model.RouteTarget;
import com.pb.pilot.model.SessionState;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;

/**
 * 路由层：先判生命周期，再判意图。
 *
 * <p>分界线不是「回答得好不好」，而是客户处在哪个生命周期：
 * 客服答「我的单子怎么了」（存量），引航答「我怎么才能有单子」（增量）。
 *
 * <p>这里只做业务归属判断，不做安全判断（安全在 {@link com.pb.pilot.guard.Guardrail}）。
 * 两者分开的原因是它们的失败模式完全不同：路由错了是答非所问，护栏漏了是赔付风险。
 */
@Component
public class Router {

    private static final List<String> EXISTING_BUSINESS = List.of(
            "我的单", "我的款", "到账了", "没到账", "汇到哪", "进度", "退回了", "被退回", "工单进度", "查询订单");

    private static final List<String> COMMERCIAL = List.of(
            "费率", "报价", "折扣", "优惠", "收费标准", "手续费多少", "佣金比例");

    public RouteDecision route(SessionState state, String message) {
        String m = message == null ? "" : message.toLowerCase(Locale.ROOT);

        if (containsAny(m, EXISTING_BUSINESS)) {
            return new RouteDecision(RouteTarget.CUSTOMER_SERVICE, "存量业务查询，归客服");
        }
        if (containsAny(m, COMMERCIAL)) {
            return new RouteDecision(RouteTarget.SALES, "商务条款，归销售");
        }
        // 接入期的问题一律归引航：这是唯一满足三条判据（接入期 / 依赖客户配置 / 可执行方案）的分支
        return RouteDecision.pilot("接入期咨询");
    }

    private static boolean containsAny(String text, List<String> keywords) {
        return keywords.stream().anyMatch(text::contains);
    }
}
