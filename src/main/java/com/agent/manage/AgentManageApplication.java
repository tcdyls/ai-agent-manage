package com.agent.manage;

import com.agent.manage.config.PlatformProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

/** 单机文本智能体服务。 */
@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(PlatformProperties.class)
public class AgentManageApplication {

    public static void main(String[] args) {
        SpringApplication.run(AgentManageApplication.class, args);
    }
}
