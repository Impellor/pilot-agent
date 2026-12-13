package com.pb.pilot.tools;

import com.pb.pilot.model.MaterialItem;

import java.util.List;

/**
 * 材料清单工具的结构化出参。所有工具都只返回结构化结果，
 * 不允许返回自然语言 —— 自然语言由编排层组装，模型没有编造空间。
 */
public record Checklist(List<MaterialItem> items, List<String> notes) {
}
