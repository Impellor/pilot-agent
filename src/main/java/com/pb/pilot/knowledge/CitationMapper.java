package com.pb.pilot.knowledge;

import com.pb.pilot.model.Citation;
import org.springframework.stereotype.Component;

/**
 * 切片 → 引用。snippet 截断到 120 字，前端点开可看原文（原文回链由 docId + sourceUrl 拼出）。
 */
@Component
public class CitationMapper {

    private static final int SNIPPET_MAX = 120;

    public Citation toCitation(HybridRetriever.Scored scored) {
        DocChunk chunk = scored.chunk();
        String snippet = chunk.text().length() <= SNIPPET_MAX
                ? chunk.text()
                : chunk.text().substring(0, SNIPPET_MAX) + "…";
        return new Citation(
                chunk.docId(),
                chunk.docVersion(),
                chunk.title(),
                chunk.section(),
                snippet,
                Math.round(scored.score() * 1000) / 1000.0
        );
    }
}
