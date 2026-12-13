package com.pb.pilot.model;

/**
 * 材料清单条目。required 与 example 都必须有：客户拿着就要能开发，
 * 只说「需要合同」而不说「要盖章扫描件、PDF、不超过 10 页」等于没说。
 */
public record MaterialItem(String name, boolean required, String note, String example) {
}
