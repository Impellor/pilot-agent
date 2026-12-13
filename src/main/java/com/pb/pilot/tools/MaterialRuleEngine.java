package com.pb.pilot.tools;

import com.pb.pilot.model.MaterialItem;
import com.pb.pilot.model.Scene;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * buildMaterialChecklist 工具：按「场景 + 已开通产品 + 额度」生成清单。
 *
 * <p>这是全项目最容易被追问「你凭什么生成」的一步，所以规则刻意做成显式分支，
 * 而不是让模型自由发挥：材料清单错一项，客户就要多等一轮审核。
 */
@Component
public class MaterialRuleEngine {

    private static final int MAX_SPLIT_ORDERS = 5;

    public Checklist build(Scene scene,
                           boolean kybPassed,
                           String kybStatus,
                           Set<String> ownedProducts,
                           Set<String> missingProducts,
                           BigDecimal amount,
                           BigDecimal quota,
                           String currency) {

        List<MaterialItem> items = new ArrayList<>();
        List<String> notes = new ArrayList<>();

        if (!kybPassed) {
            items.add(new MaterialItem("营业执照（加盖公章扫描件）", true, "企业认证前置材料", "PDF，四角完整"));
            items.add(new MaterialItem("公司章程与受益所有人信息", true, "持股 25% 以上自然人需列明", "PDF"));
            items.add(new MaterialItem("法定代表人身份证明", true, "正反面", "JPG/PDF"));
        }

        switch (scene) {
            case GOODS_TRADE -> {
                items.add(new MaterialItem("进出口合同或订单", true, "双方签章，含金额、币种、贸易方式", "PDF"));
                items.add(new MaterialItem("商业发票", true, "金额与币种须与合同一致", "PDF"));
                items.add(new MaterialItem("报关单或提单", true, "二者至少一项，证明货物实际进出口", "PDF/JPG"));
                items.add(new MaterialItem("物流或仓储凭证", false, "与报关单信息互相印证", "PDF"));
            }
            case SERVICE_TRADE -> {
                items.add(new MaterialItem("服务合同", true, "含服务范围、服务期间、计价方式", "PDF"));
                items.add(new MaterialItem("商业发票", true, "金额不得超过合同金额", "PDF"));
                items.add(new MaterialItem("服务交付证明", true, "验收单 / 交付报告 / 用量账单任一项", "PDF"));
            }
            case CAPITAL -> {
                items.add(new MaterialItem("ODI/FDI 备案或外债登记证明", true, "未完成登记的需先办理", "PDF"));
                items.add(new MaterialItem("董事会或股东会决议", true, "同意本次出资或借款", "PDF"));
                items.add(new MaterialItem("投资协议或借款合同", true, "含金额、期限、用途", "PDF"));
                items.add(new MaterialItem("资金用途说明", true, "说明资金流向与业务背景", "PDF"));
            }
            case UNKNOWN -> notes.add("业务场景尚未确认，材料清单无法确定。");
        }

        if (!missingProducts.isEmpty()) {
            notes.add("以下产品尚未开通，材料可以先准备，但提交前需要先开通：" + String.join("、", missingProducts) + "。");
        }

        if (amount != null && quota != null && quota.signum() > 0 && amount.compareTo(quota) > 0) {
            notes.add("本次金额 " + currency + " " + plain(amount)
                    + " 超过当前可用额度 " + plain(quota)
                    + "，需要拆单或增加授信。拆单最多 " + MAX_SPLIT_ORDERS
                    + " 笔，各笔之和须等于合同金额，且不得以规避额度管控为目的连续拆分。");
        }

        notes.add("材料格式：PDF 或 JPG，单个不超过 10MB；扫描件需清晰可读、四角完整。");
        return new Checklist(List.copyOf(items), List.copyOf(new LinkedHashSet<>(notes)));
    }

    private static String plain(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }
}
