package com.pb.pilot.tools;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pb.pilot.model.CustomerProfile;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * queryCustomerProfile 工具的本地数据源。生产实现走内部客户中心，
 * 这里换成 HTTP 调用时接口签名不变（工具契约见设计文档 §6）。
 */
@Component
public class CustomerDirectory {

    private final Map<String, CustomerProfile> byId = new LinkedHashMap<>();

    public CustomerDirectory(ObjectMapper mapper) {
        try (InputStream in = new ClassPathResource("data/customers.json").getInputStream()) {
            List<CustomerProfile> list = mapper.readValue(in, new TypeReference<List<CustomerProfile>>() {
            });
            list.forEach(c -> byId.put(c.customerId(), c));
        } catch (IOException e) {
            throw new IllegalStateException("加载客户画像失败：data/customers.json", e);
        }
    }

    public Optional<CustomerProfile> find(String customerId) {
        return Optional.ofNullable(byId.get(customerId));
    }

    public int size() {
        return byId.size();
    }
}
