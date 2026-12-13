package com.pb.pilot.tools;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pb.pilot.model.ApiSpec;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Set;

/**
 * queryApiSpec 工具：按场景与已开通产品返回接口清单。
 * 返回的接口必须是客户真能调的，把未开通产品的接口给客户，等于让他白开发两周。
 */
@Component
public class ApiCatalog {

    private final List<ApiSpec> apis;

    public ApiCatalog(ObjectMapper mapper) {
        try (InputStream in = new ClassPathResource("data/apis.json").getInputStream()) {
            this.apis = mapper.readValue(in, new TypeReference<List<ApiSpec>>() {
            });
        } catch (IOException e) {
            throw new IllegalStateException("加载接口清单失败：data/apis.json", e);
        }
    }

    public List<ApiSpec> forScene(String scene, Set<String> ownedProducts) {
        return apis.stream()
                .filter(a -> a.scene() == null || a.scene().isBlank() || a.scene().equals(scene))
                .filter(a -> a.product() == null || a.product().isBlank() || ownedProducts.contains(a.product()))
                .toList();
    }
}
