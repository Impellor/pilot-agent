package com.pb.pilot.tools;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pb.pilot.model.ProductSpec;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;

/**
 * queryProductCatalog 工具：某场景下可用产品及其开通条件。
 * 缺产品时客户真正需要知道的是「怎么才能开通」，所以 condition 是必填字段。
 */
@Component
public class ProductCatalog {

    private final List<ProductSpec> products;

    public ProductCatalog(ObjectMapper mapper) {
        try (InputStream in = new ClassPathResource("data/products.json").getInputStream()) {
            this.products = mapper.readValue(in, new TypeReference<List<ProductSpec>>() {
            });
        } catch (IOException e) {
            throw new IllegalStateException("加载产品目录失败：data/products.json", e);
        }
    }

    public List<ProductSpec> forScene(String scene) {
        return products.stream().filter(p -> p.scene().equals(scene)).toList();
    }

    public List<ProductSpec> all() {
        return products;
    }
}
