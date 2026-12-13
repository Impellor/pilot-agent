package com.pb.pilot;

import com.pb.pilot.config.PilotProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

/**
 * 引航 Agent · 对客接入知识助手。
 *
 * <p>定位：客服回答「我的单子怎么了」，引航回答「我怎么才能有单子」。
 * 本服务只做接入期客户（签约未接入 / 刚接入），存量业务、报价、合规判定一律分流。
 */
@SpringBootApplication
@EnableConfigurationProperties(PilotProperties.class)
public class PilotApplication {

    public static void main(String[] args) {
        SpringApplication.run(PilotApplication.class, args);
    }
}
