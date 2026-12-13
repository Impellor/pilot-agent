package com.pb.pilot.knowledge;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * 术语表：「术语 - 同义词 - 关联文档 - 关联接口」四元结构。
 *
 * <p>这是整个项目的地基。客户说「给老外打钱」「额度被卡了」，文档里写「跨境汇出」「额度管控」，
 * 中间这一跳不解决，后面检索再准也没有意义。
 *
 * <p>同义词新增必须走评审（reviewedBy 字段），否则三个月后歧义会爆炸 ——
 * 谁都能加同义词，等于把归一逻辑交给运气。
 */
@Component
public class TermDictionary {

    private static final Logger log = LoggerFactory.getLogger(TermDictionary.class);

    public record Term(
            String standard,
            List<String> synonyms,
            String definition,
            List<String> docIds,
            List<String> apiIds,
            String reviewedBy
    ) {
    }

    private final List<Term> terms;
    /** 按长度倒序，保证「进口报关单」先于「报关单」被替换 */
    private final List<String[]> replacements;

    public TermDictionary(ObjectMapper mapper) {
        this.terms = load(mapper);
        List<String[]> pairs = new ArrayList<>();
        for (Term t : terms) {
            for (String synonym : t.synonyms()) {
                if (!synonym.equals(t.standard())) {
                    pairs.add(new String[]{synonym, t.standard()});
                }
            }
        }
        pairs.sort(Comparator.comparingInt((String[] p) -> p[0].length()).reversed());
        this.replacements = pairs;
        log.info("loaded {} terms, {} synonyms", terms.size(), replacements.size());
    }

    public List<Term> all() {
        return terms;
    }

    /** 口语 → 标准术语。用于检索前的查询改写。 */
    public String canonicalize(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String out = text;
        for (String[] pair : replacements) {
            if (out.contains(pair[0])) {
                out = out.replace(pair[0], pair[1]);
            }
        }
        return out;
    }

    public Optional<Term> lookup(String text) {
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }
        String lower = text.toLowerCase(Locale.ROOT);
        for (Term t : terms) {
            if (lower.contains(t.standard().toLowerCase(Locale.ROOT))) {
                return Optional.of(t);
            }
            for (String s : t.synonyms()) {
                if (lower.contains(s.toLowerCase(Locale.ROOT))) {
                    return Optional.of(t);
                }
            }
        }
        return Optional.empty();
    }

    /** 回答里出现标准术语时，补一句定义，客户看得懂才会继续往下走。 */
    public Optional<String> explain(String term) {
        return terms.stream()
                .filter(t -> t.standard().equals(term))
                .map(t -> t.standard() + "：" + t.definition())
                .findFirst();
    }

    private List<Term> load(ObjectMapper mapper) {
        try (InputStream in = new ClassPathResource("data/terms.json").getInputStream()) {
            return mapper.readValue(in, new TypeReference<List<Term>>() {
            });
        } catch (IOException e) {
            throw new IllegalStateException("加载术语表失败：data/terms.json", e);
        }
    }
}
