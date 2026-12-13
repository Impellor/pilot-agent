package com.pb.pilot.model;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Set;

/**
 * 客户画像，来自 queryCustomerProfile 工具（生产环境是内部客户中心接口）。
 */
public record CustomerProfile(
        String customerId,
        String name,
        String kybStatus,
        Set<String> products,
        Map<String, BigDecimal> quota,
        String settlement,
        String region
) {

    public static final String KYB_PASSED = "PASSED";

    public boolean kybPassed() {
        return KYB_PASSED.equalsIgnoreCase(kybStatus);
    }

    public boolean has(String product) {
        return products != null && products.contains(product);
    }

    public BigDecimal quotaOf(String currency) {
        return quota == null ? BigDecimal.ZERO : quota.getOrDefault(currency, BigDecimal.ZERO);
    }
}
