package com.pb.pilot.model;

/**
 * 产品目录条目。condition 是开通条件，缺产品时必须把它讲清楚，
 * 否则客户只知道「没开通」，不知道「怎么才能开通」。
 */
public record ProductSpec(String code, String name, String scene, String condition) {
}
