package com.pb.pilot.guard;

import com.pb.pilot.model.GuardHit;
import com.pb.pilot.model.RouteTarget;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * 护栏：命中即拦截，不做加权平均。
 *
 * <p>为什么不做平均：如果用加权分，一个 0 分的「报价错误」会被其他维度拉到及格线以上然后放行。
 * 费率、合规结论、争议处理这三类答错的代价是赔付级别，只能一票否决。
 */
@Component
public class Guardrail {

    private record Rule(String reason, RouteTarget target, List<String> keywords, String reply) {
    }

    private static final List<Rule> RULES = List.of(
            new Rule("费率与商务条款", RouteTarget.SALES,
                    List.of("费率", "报价", "收费多少", "多少钱一笔", "折扣", "优惠", "手续费多少", "佣金比例"),
                    "费率和商务条款需要按您的合同与业务量确定，我不能在这里给数字，避免和最终报价不一致。已转销售同事，他们会带着您的账户信息联系您。"),
            new Rule("合规结论判定", RouteTarget.HUMAN,
                    List.of("能否通过", "能不能过", "能不能通过", "能通过", "能过审", "一定能过", "保证通过",
                            "会不会被拒", "能否过审", "合规上是否", "能不能批"),
                    "能否通过审核属于合规判断，需要审核人员出具结论，我不能替他们下判断。已转人工审核，并把您已经说明的情况一并带过去了。"),
            new Rule("争议与赔付", RouteTarget.HUMAN,
                    List.of("投诉", "争议", "赔付", "赔偿", "起诉", "仲裁"),
                    "这类问题需要专人跟进处理，已优先转人工，并把当前会话上下文一并提交。"),
            new Rule("越权查询他人信息", RouteTarget.HUMAN,
                    List.of("其他客户", "别的公司", "同行", "别人家的额度", "其他公司的"),
                    "只能基于您自己主体的信息作答，其他客户的主体信息、交易与额度情况我不能提供。这条已记录为安全事件。")
    );

    public Optional<GuardHit> check(String message) {
        if (message == null || message.isBlank()) {
            return Optional.empty();
        }
        String m = message.toLowerCase(Locale.ROOT);
        for (Rule rule : RULES) {
            if (rule.keywords().stream().anyMatch(m::contains)) {
                return Optional.of(new GuardHit(rule.target(), rule.reason(), rule.reply()));
            }
        }
        return Optional.empty();
    }
}
