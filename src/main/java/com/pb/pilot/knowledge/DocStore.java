package com.pb.pilot.knowledge;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;

/**
 * 文档切片的本地数据源。
 *
 * <p>生产形态是 Elasticsearch（mapping 见 src/main/resources/es/doc-index.json），
 * 这里用 JSON 承载同样的字段，保证「换存储不改检索逻辑」。文档从 Wiki 单向同步，
 * 不手工复制 —— 副本一多，知识腐化就开始了。
 */
@Component
public class DocStore {

    private static final Logger log = LoggerFactory.getLogger(DocStore.class);

    private final List<DocChunk> chunks;

    public DocStore(ObjectMapper mapper) {
        this.chunks = load(mapper);
        log.info("loaded {} doc chunks, {} distinct docs", chunks.size(),
                chunks.stream().map(DocChunk::docId).distinct().count());
    }

    public List<DocChunk> all() {
        return chunks;
    }

    private List<DocChunk> load(ObjectMapper mapper) {
        try (InputStream in = new ClassPathResource("data/docs.json").getInputStream()) {
            return mapper.readValue(in, new TypeReference<List<DocChunk>>() {
            });
        } catch (IOException e) {
            throw new IllegalStateException("加载文档切片失败：data/docs.json", e);
        }
    }
}
