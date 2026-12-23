package com.agent.manage.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import java.nio.file.Path;

/** 平台目录不使用用户日常 Codex 的登录目录或工作区。 */
@ConfigurationProperties("platform")
public record PlatformProperties(Path dataDir, Path codexPath, String model) {
}
