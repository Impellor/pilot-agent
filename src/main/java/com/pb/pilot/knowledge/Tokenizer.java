package com.pb.pilot.knowledge;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 中文没有空格，不引入分词器（ik / jieba 都会带来额外的词典维护成本）时，
 * 用「单字 + 二元组」切分：二元组保精度，单字保召回。
 * 对检索来说这已经够用，因为真正的语义归一交给术语表做。
 */
public final class Tokenizer {

    private Tokenizer() {
    }

    public static List<String> tokenize(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        String normalized = text.toLowerCase(Locale.ROOT).replaceAll("[^\\p{IsHan}a-z0-9]+", " ");
        List<String> out = new ArrayList<>();
        for (String seg : normalized.trim().split("\\s+")) {
            if (seg.isEmpty()) {
                continue;
            }
            if (isHan(seg)) {
                for (int i = 0; i < seg.length(); i++) {
                    out.add(seg.substring(i, i + 1));
                    if (i + 1 < seg.length()) {
                        out.add(seg.substring(i, i + 2));
                    }
                }
            } else {
                out.add(seg);
            }
        }
        return out;
    }

    public static Set<String> unique(String text) {
        return new LinkedHashSet<>(tokenize(text));
    }

    private static boolean isHan(String seg) {
        return seg.codePoints().anyMatch(c -> c >= 0x4E00 && c <= 0x9FFF);
    }
}
