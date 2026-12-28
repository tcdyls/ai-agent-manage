package com.agent.manage.codex;

import com.agent.manage.common.ApiException;
import com.agent.manage.common.SafeLog;
import com.agent.manage.config.PlatformProperties;
import com.agent.manage.skill.NativeSkillPolicy;
import com.agent.manage.skill.SkillFiles;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** 每个活跃角色拥有自己的进程、RPC 编号、对话存储和工作目录。 */
@Service
public class CodexEngine {
    private static final Logger LOG = LoggerFactory.getLogger(CodexEngine.class);
    private static final long IDLE_NANOS = TimeUnit.MINUTES.toNanos(10);
    // 工作目录只接受服务端分配的 UUID、两个历史角色和内部验证进程。
    private static final Pattern ROLE_ID = Pattern.compile(
        "writer|designer|verify|[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    private final PlatformProperties properties;
    private final Map<String, CodexClient> clients = new ConcurrentHashMap<>();

    public CodexEngine(PlatformProperties properties) {
        this.properties = properties;
    }

    /** 每次提交前检查凭据代次。仅在角色空闲时替换进程，避免中途打断其他角色。 */
    public String open(String agentId, String threadId, String token, long generation, String model, boolean project) {
        if (agentId == null || !ROLE_ID.matcher(agentId).matches()) {
            throw new ApiException(400, "INVALID_AGENT", "未知角色");
        }
        CodexClient client = clients.compute(agentId, (id, previous) -> {
            if (previous != null) {
                if (previous.busy()) {
                    throw new ApiException(409, "AGENT_BUSY", "角色正在执行任务");
                }
                if (previous.generation() > generation) {
                    throw new ApiException(409, "AUTH_CHANGED", "授权已经更新，请重新提交");
                }
                if (previous.alive() && previous.generation() == generation) {
                    previous.touch();
                    return previous;
                }
                previous.close();
            }
            return launch(id, token, generation);
        });
        try {
            return client.open(threadId, model, project, !"verify".equals(agentId));
        } catch (RuntimeException e) {
            if (clients.remove(agentId, client)) {
                client.close();
            }
            throw e;
        }
    }

    /** 读取目录不创建验证线程，不挤占或关闭已有角色。 */
    public synchronized com.fasterxml.jackson.databind.JsonNode models(String token, long generation) {
        try (var client = launch("catalog", token, generation)) {
            return client.models();
        }
    }

    /** 每次匹配只收到本次目标和有效目录元数据。临时线程与正式会话、项目工具和历史完全分离。 */
    public String match(String agentId, String token, long generation, String model, String effort, String input) {
        if (agentId == null || !ROLE_ID.matcher(agentId).matches() || "verify".equals(agentId)) {
            throw new ApiException(400, "INVALID_AGENT", "未知角色");
        }
        String key = agentId + "/matcher";
        Path parent = properties.dataDir().toAbsolutePath().normalize().resolve("agents").resolve(agentId);
        try (var temp = NativeSkillPolicy.temporary(parent);
             CodexClient client = launch(key, token, generation, temp.path())) {
            if (clients.putIfAbsent(key, client) != null) {
                throw new ApiException(409, "AGENT_BUSY", "角色正在匹配技能");
            }
            try {
                // 目录同步和进程启动期间可能发生退出或换号，旧租约不得再发送候选及目标。
                if (client(agentId).generation() != generation) {
                    throw new ApiException(409, "AUTH_CHANGED", "授权已变化，请重新提交");
                }
                String thread = client.open(null, model, false);
                var finished = new CompletableFuture<String>();
                var output = new StringBuilder();
                client.start(thread, input, part -> {
                    if (output.length() + part.length() > 2048) {
                        finished.complete("SKILL_MATCH_FAILED");
                    } else {
                        output.append(part);
                    }
                }, (status, code) -> finished.complete("COMPLETED".equals(status) ? null
                    : code == null ? "SKILL_MATCH_FAILED" : code), model, effort, null);
                String failure = finished.completeOnTimeout("SKILL_MATCH_FAILED", 120, TimeUnit.SECONDS).join();
                if (failure != null) {
                    throw new ApiException(502, failure, "技能匹配失败，未发送正式任务");
                }
                return output.toString();
            } finally {
                clients.remove(key, client);
            }
        }
    }

    /** 停用或删除仅释放该角色的空闲实例，不等待其他角色的进程结束。 */
    public void closeIdle(String agentId) {
        clients.computeIfPresent(agentId, (id, client) -> {
            if (client.busy()) {
                return client;
            }
            client.close();
            return null;
        });
    }

    /** 建立隔离的工作区。进程本身只获得短期访问令牌，不能继承主程序的 API Key。 */
    private CodexClient launch(String agentId, String token, long generation) {
        Path root = properties.dataDir().toAbsolutePath().normalize().resolve("agents").resolve(agentId);
        return launch(agentId, token, generation, root);
    }

    private CodexClient launch(String agentId, String token, long generation, Path root) {
        try {
            Path home = privateDirectory(root.resolve("codex-home"));
            Path workspace = privateDirectory(root.resolve("workspace"));
            NativeSkillPolicy.checked(home, () -> {});
            ProcessBuilder builder = processBuilder(properties.codexPath(), home, workspace, token);
            return new CodexClient(agentId, generation, home, workspace, builder.start());
        } catch (IOException e) {
            SafeLog.error(LOG, "Codex 进程启动失败 agent=" + agentId, e);
            throw new ApiException(503, "CODEX_START_FAILED", "无法启动 Codex，请检查程序路径和运行目录");
        }
    }

    /** 阻止本机已有目录链接将会话或工作目录指向其他角色。 */
    private static Path privateDirectory(Path path) throws IOException {
        SkillFiles.directories(path);
        return path;
    }

    /** 只配置套餐提供方。独立的用户主目录同时隔离默认技能和自动发现的配置。 */
    static ProcessBuilder processBuilder(Path executable, Path home, Path workspace, String token) {
        ProcessBuilder builder = new ProcessBuilder(executable.toAbsolutePath().toString(), "app-server",
            "--listen", "stdio://",
            "-c", "model_provider='" + CodexClient.PROVIDER + "'",
            "-c", "model_providers." + CodexClient.PROVIDER + "={name='ChatGPT plan',"
                + "base_url='https://api.openai.com/v1',env_key='ACCESS_TOKEN',wire_api='responses',"
                + "requires_openai_auth=false,supports_websockets=false}",
            "-c", "sandbox_mode='read-only'",
            "-c", "approval_policy='never'",
            "-c", "features={shell_tool=false,unified_exec=false,code_mode=false,js_repl=false,"
                + "tool_search=false,apps=false,plugins=false,multi_agent=false,multi_agent_v2=false,"
                + "image_generation=false,memories=false,memory_tool=false,hooks=false,shell_snapshot=false}",
            "-c", "web_search='disabled'",
            "-c", "skills.include_instructions=false",
            "-c", "skills.bundled.enabled=false",
            "-c", "orchestrator.skills.enabled=false",
            "-c", "agents.enabled=false",
            "-c", "mcp_servers={}",
            "-c", "memories={generate_memories=false,use_memories=false}",
            "-c", "shell_environment_policy.inherit='none'",
            "-c", "analytics.enabled=false",
            "-c", "project_doc_max_bytes=0");
        builder.directory(workspace.toFile());
        // 子进程 stderr 可能含请求内容或凭据，业务错误从结构化 RPC 事件读取。
        builder.redirectError(ProcessBuilder.Redirect.DISCARD);
        Map<String, String> env = builder.environment();
        env.clear();
        for (String key : new String[]{"SystemRoot", "WINDIR", "ComSpec", "PATH", "PATHEXT",
            "ProgramFiles", "ProgramData", "TEMP", "TMP", "HTTPS_PROXY", "HTTP_PROXY", "NO_PROXY"}) {
            String value = System.getenv(key);
            if (value != null) {
                env.put(key, value);
            }
        }
        env.put("HOME", home.getParent().toString());
        env.put("USERPROFILE", home.getParent().toString());
        env.put("CODEX_HOME", home.toString());
        env.put("ACCESS_TOKEN", token);
        return builder;
    }

    /** 开始文本轮次，后续片段和结束事件按同一轮次的顺序异步投递。 */
    public String start(String agentId, String threadId, String input, Consumer<String> delta,
                        BiConsumer<String, String> finished, String model, String effort,
                        TurnTools tools) {
        return client(agentId).start(threadId, input, delta, finished, model, effort, tools);
    }

    /** 在指定的活动轮次中追加输入。 */
    public void steer(String agentId, String threadId, String turnId, String input) {
        client(agentId).steer(threadId, turnId, input);
    }

    /** 仅请求取消，任务实际状态以 turn/completed 为准。 */
    public void interrupt(String agentId, String threadId, String turnId) {
        client(agentId).interrupt(threadId, turnId);
    }

    /** 追加和中断不会隐式启动新进程。 */
    private CodexClient client(String agentId) {
        CodexClient client = clients.get(agentId);
        if (client == null || !client.alive()) {
            throw new ApiException(409, "CODEX_DISCONNECTED", "角色进程已断开");
        }
        return client;
    }

    /** 空闲回收保留 CODEX_HOME，后续任务仍可恢复原线程。 */
    @Scheduled(fixedDelay = 30, timeUnit = TimeUnit.SECONDS)
    void reapIdle() {
        for (String agentId : clients.keySet()) {
            clients.computeIfPresent(agentId, (id, client) -> {
                if (!client.busy() && client.idleNanos() >= IDLE_NANOS) {
                    client.close();
                    LOG.info("已回收空闲进程 agent={}", id);
                    return null;
                }
                return client;
            });
        }
    }

    /** 退出授权或关机时关闭本平台持有的进程，避免继续使用失效凭据。 */
    @PreDestroy
    public void closeAll() {
        clients.forEach((id, client) -> {
            if (clients.remove(id, client)) {
                client.close();
            }
        });
    }

    /** 探测任务结束或超时后，只释放本次使用的角色进程。 */
    public void close(String agentId) {
        CodexClient client = clients.remove(agentId);
        if (client != null) {
            client.close();
        }
    }
}
