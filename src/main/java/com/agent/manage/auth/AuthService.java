package com.agent.manage.auth;

import com.agent.manage.auth.OpenAiOAuth.Login;
import com.agent.manage.auth.OpenAiOAuth.Tokens;
import com.agent.manage.common.AccountReset;
import com.agent.manage.common.ApiException;
import com.agent.manage.common.Events;
import com.agent.manage.common.SafeLog;
import com.agent.manage.config.PlatformProperties;
import com.agent.manage.notification.NotificationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.jna.platform.win32.Crypt32Util;
import com.sun.jna.platform.win32.Win32Exception;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import java.util.Objects;
import java.util.UUID;

/** 单账号会话。所有刷新、登录和注销共用同一把锁，避免并行轮次重复使用一次性刷新凭据。 */
@Service
public class AuthService {
    private static final Logger LOG = LoggerFactory.getLogger(AuthService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long REFRESH_AHEAD_SECONDS = 60;
    private static final String NO_LOGIN = "NOT_LOGGED_IN";
    private static final String EXPIRED = "AUTH_EXPIRED";
    private static final String DENIED = "PLAN_DENIED";
    private static final String LIMIT = "USAGE_LIMIT";
    private final JdbcTemplate jdbc;
    private final OpenAiOAuth oauth;
    private final String model;
    private final Events events;
    private final NotificationService notifications;
    private final ApplicationEventPublisher publisher;

    private String hostId;
    private String clientId;
    private String subject;
    private Login pending;
    private volatile Session session;
    private String offlineState = NO_LOGIN;
    private volatile long generation;

    public AuthService(JdbcTemplate jdbc, OpenAiOAuth oauth, PlatformProperties properties,
                       Events events, ApplicationEventPublisher publisher, NotificationService notifications) {
        this.notifications = notifications;
        this.jdbc = jdbc;
        this.oauth = oauth;
        this.model = Objects.toString(properties.model(), "");
        this.events = events;
        this.publisher = publisher;
    }

    /** 同一快照内的凭据与代次供进程管理器使用，不作为 Web 返回值。 */
    public record Lease(String token, long generation) {
        @Override
        public String toString() {
            return "Lease[generation=" + generation + "]";
        }
    }

    /** 旧密文中的空串无法定位具体模型，升级后需重新验证，不将其当作任意模型的授权。 */
    private record Session(Tokens tokens, String verifiedModel, String blocker, Set<String> verifiedModels,
                           Map<String, String> modelFailures) {
        private Session {
            if (verifiedModels == null) {
                verifiedModels = StringUtils.hasText(verifiedModel) ? Set.of(verifiedModel) : Set.of();
            }
            verifiedModels = Set.copyOf(verifiedModels);
            // P5 凭据没有失败记录。重新登录会清空所有模型结果，普通令牌轮换保留记录。
            modelFailures = modelFailures == null ? Map.of() : Map.copyOf(modelFailures);
        }
    }

    /** 调度锁与写事务中只读不可变快照，发起推理之前再取一次有效凭据。 */
    public Set<String> verifiedModels() {
        Session current = session;
        return current == null ? Set.of() : current.verifiedModels();
    }

    public boolean isVerified(String selected) {
        return selected != null && verifiedModels().contains(selected);
    }

    public String modelFailure(String selected) {
        Session current = session;
        return current == null ? null : current.modelFailures().get(selected);
    }

    /** 新安装生成一个稳定的 host ID，已登录时只在本机 Windows 用户上下文解密。 */
    @PostConstruct
    void initialize() {
        jdbc.update("INSERT OR IGNORE INTO account_profile (id, host_id) VALUES (1, ?)",
            "urn:uuid:" + UUID.randomUUID());
        jdbc.query("SELECT host_id, client_id, subject, credential FROM account_profile WHERE id=1", row -> {
            hostId = row.getString("host_id");
            clientId = row.getString("client_id");
            subject = row.getString("subject");
            byte[] blob = row.getBytes("credential");
            if (blob != null) {
                session = restore(blob);
            }
        });
        notifications.auth(state());
    }

    /** 启动新尝试不改变已有会话，新的入口会令之前尚未完成的入口失效。 */
    synchronized Map<String, Object> beginLogin(int port) {
        pending = oauth.createLogin(port, clientId);
        String url = oauth.authorizationUrl(pending, hostId, DENIED.equals(state()));
        return Map.of("authorizationUrl", url, "expiresInSeconds", OpenAiOAuth.LOGIN_SECONDS);
    }

    /** state 通过后即销毁本次尝试，防止重复回调和错绑其他账号。 */
    synchronized void completeLogin(Map<String, String> params) {
        Login login = pending;
        if (login == null || login.expiresAt() <= now() || !login.state().equals(params.get("state"))) {
            throw new ApiException(400, "INVALID_STATE", "授权请求无效或已过期，请重新发起登录");
        }
        pending = null;
        if (params.containsKey("error")) {
            LOG.warn("用户取消授权或授权未完成，保留原会话");
            throw new ApiException(403, "OAUTH_DENIED", "未完成授权，已保留此前账号和任务");
        }
        String code = params.get("code");
        String issued = params.getOrDefault("client_id", login.clientId());
        if (!StringUtils.hasText(code) || !StringUtils.hasText(issued) || OpenAiOAuth.REGISTER.equals(issued)
            || (login.clientId() != null && !login.clientId().equals(issued))
            || (params.containsKey("iss") && !OpenAiOAuth.ISSUER.equals(params.get("iss")))) {
            throw new ApiException(400, "INVALID_CALLBACK", "回调信息缺失或与原注册不符");
        }

        // 首次注册已在回调时完成。即使换码遇到网络故障，也必须复用已签发的客户端 ID。
        if (clientId == null) {
            jdbc.update("UPDATE account_profile SET client_id=? WHERE id=1", issued);
            clientId = issued;
        }
        Tokens tokens = oauth.exchange(login, issued, code);
        if (subject != null && !subject.equals(tokens.subject())) {
            throw new ApiException(403, "ACCOUNT_MISMATCH", "请使用本机已绑定的 ChatGPT 账号");
        }
        boolean replacingSession = session != null;
        save(issued, tokens.subject(), new Session(tokens, null, null, Set.of(), Map.of()));
        generation++;
        if (replacingSession) {
            publisher.publishEvent(new AccountReset(false));
        }
        changed();
    }

    /** 模型探测可在首次授权或用量恢复后执行。普通任务必须已有成功推理记录。 */
    public Lease lease(boolean verifying) {
        return lease(verifying, null);
    }

    public synchronized Lease lease(boolean verifying, String selected) {
        if (session == null) {
            throw new ApiException(401, offlineState, "请登录 ChatGPT 并授权套餐使用");
        }
        if (DENIED.equals(state())) {
            throw new ApiException(403, DENIED, "当前账号未授权使用套餐，请重新授权");
        }
        if (LIMIT.equals(state()) && !verifying) {
            throw new ApiException(429, LIMIT, "已达到用量上限，请检查 ChatGPT 用量，恢复后重新验证");
        }
        if (session.tokens().expiresAt() <= now() + REFRESH_AHEAD_SECONDS || EXPIRED.equals(session.blocker())) {
            refresh();
        }
        if (!session.tokens().planAuthorized()) {
            throw new ApiException(403, DENIED, "未取得套餐使用权限，请重新授权");
        }
        if (!verifying && (selected == null ? verifiedModels().isEmpty() : !isVerified(selected))) {
            throw new ApiException(409, "UNVERIFIED", "请先完成一次模型连接验证");
        }
        return new Lease(session.tokens().access(), generation);
    }

    /** 只更新尚未被新登录或续期替换的会话。 */
    public void verified(long expected) {
        verified(expected, model);
    }

    public synchronized void verified(long expected, String selected) {
        if (session == null || generation != expected) {
            throw new ApiException(409, "AUTH_CHANGED", "验证期间授权已变更，请重新验证");
        }
        Set<String> verified = new HashSet<>(verifiedModels());
        verified.add(selected);
        Map<String, String> failures = new HashMap<>(session.modelFailures());
        failures.remove(selected);
        save(clientId, subject, new Session(session.tokens(), null, null, verified, failures));
        changed();
    }

    /** 过时的失败回调不影响新会话；短暂的服务故障不清除登录凭据。 */
    public void rejected(long expected, String code) {
        rejected(expected, code, null);
    }

    /** 仅归因明确的单模型失败影响该模型，绝不把某一模型的拒绝升级为整个账号不可用。 */
    public synchronized void rejected(long expected, String code, String selected) {
        if (generation != expected || session == null || code == null) {
            return;
        }
        if (DENIED.equals(code) || LIMIT.equals(code) || EXPIRED.equals(code)) {
            save(clientId, subject, new Session(session.tokens(), null, code, Set.of(), Map.of()));
            changed();
            return;
        }
        String failure = switch (code) {
            case "MODEL_UNAVAILABLE", "MODEL_MISMATCH" -> "UNAVAILABLE";
            case "CODEX_FAILED", "CODEX_DISCONNECTED", "CODEX_UNCERTAIN", "CODEX_START_FAILED",
                "VERIFY_TIMEOUT", "INVALID_MODEL_RESPONSE" -> "TEMPORARILY_UNAVAILABLE";
            default -> null;
        };
        if (selected == null || failure == null || session.blocker() != null) {
            return;
        }
        Set<String> verified = new HashSet<>(verifiedModels());
        verified.remove(selected);
        Map<String, String> failures = new HashMap<>(session.modelFailures());
        failures.put(selected, failure);
        save(clientId, subject, new Session(session.tokens(), null, null, verified, failures));
        changed();
    }

    /** 用代次判断查询期间是否发生凭据切换。 */
    public long generation() {
        return generation;
    }

    /** 仅返回状态标志，不暴露用户身份、安装标识和授权详情。 */
    public synchronized Map<String, Object> status() {
        String status = state();
        boolean signedIn = session != null && !EXPIRED.equals(status);
        return Map.of("status", status, "loggedIn", signedIn, "planAuthorized", signedIn && !DENIED.equals(status),
            "modelVerified", "READY".equals(status));
    }

    /** 立即停止旧进程，本地清除操作不依赖网络撤销成功。保留注册信息供同账号重登。 */
    synchronized Map<String, Object> logout() {
        pending = null;
        String refresh = session == null ? null : session.tokens().refresh();
        String revocation = "NOT_REQUIRED";
        try {
            publisher.publishEvent(new AccountReset(true));
            if (StringUtils.hasText(refresh)) {
                revocation = oauth.revoke(clientId, refresh) ? "CONFIRMED" : "UNCONFIRMED";
            }
        } finally {
            clear(NO_LOGIN);
        }
        return Map.of("status", NO_LOGIN, "revocation", revocation);
    }

    /** 以一次 SQL 更新替换旋转令牌和到期时间，避免新旧凭据混合。 */
    private void refresh() {
        if (!StringUtils.hasText(session.tokens().refresh())) {
            clear(EXPIRED);
            throw new ApiException(401, EXPIRED, "当前登录不可续期，请重新登录");
        }
        try {
            Tokens tokens = oauth.refresh(clientId, session.tokens());
            save(clientId, subject, new Session(tokens, null, LIMIT.equals(session.blocker()) ? LIMIT : null,
                tokens.planAuthorized() ? verifiedModels() : Set.of(),
                tokens.planAuthorized() ? session.modelFailures() : Map.of()));
            generation++;
            changed();
        } catch (ApiException ex) {
            if (EXPIRED.equals(ex.code())) {
                clear(EXPIRED);
            }
            throw ex;
        }
    }

    /** 先呈现明确拒绝或限额原因，避免刷新流程掩盖套餐限制。 */
    private String state() {
        if (session == null) {
            return offlineState;
        }
        if (session.blocker() != null) {
            return session.blocker();
        }
        if (!session.tokens().planAuthorized()) {
            return DENIED;
        }
        if (session.tokens().expiresAt() <= now() && !StringUtils.hasText(session.tokens().refresh())) {
            return EXPIRED;
        }
        return verifiedModels().stream().anyMatch(id -> !id.isEmpty() || model.isEmpty()) ? "READY" : "UNVERIFIED";
    }

    /** 验证通过后才替换账号映射；DPAPI 不可用时禁止退化为明文存储。 */
    private void save(String issued, String identity, Session next) {
        byte[] bytes = null;
        try {
            bytes = JSON.writeValueAsBytes(next);
            byte[] encrypted = Crypt32Util.cryptProtectData(bytes);
            jdbc.update("UPDATE account_profile SET client_id=?, subject=?, credential=? WHERE id=1",
                issued, identity, encrypted);
            session = next;
            clientId = issued;
            subject = identity;
        } catch (IOException | Win32Exception | UnsatisfiedLinkError ex) {
            SafeLog.error(LOG, "本机凭据保护失败", ex);
            throw new ApiException(500, "CREDENTIAL_STORAGE_ERROR", "无法使用 Windows 凭据保护功能");
        } finally {
            if (bytes != null) {
                Arrays.fill(bytes, (byte) 0);
            }
        }
    }

    /** 本机凭据无法解密时允许重新登录；不自动替换已有账号和密文。 */
    private Session restore(byte[] encrypted) {
        byte[] bytes = null;
        try {
            bytes = Crypt32Util.cryptUnprotectData(encrypted);
            Session restored = JSON.readValue(bytes, Session.class);
            if (!Objects.equals(restored.tokens().subject(), subject)) {
                throw new IOException("凭据归属不匹配");
            }
            return restored;
        } catch (IOException | Win32Exception | UnsatisfiedLinkError ex) {
            SafeLog.error(LOG, "无法恢复本机授权，请重新登录", ex);
            offlineState = EXPIRED;
            return null;
        } finally {
            if (bytes != null) {
                Arrays.fill(bytes, (byte) 0);
            }
        }
    }

    /** 只清空受保护的凭据，保留安装标识与账号注册关系。 */
    private void clear(String reason) {
        jdbc.update("UPDATE account_profile SET credential=NULL WHERE id=1");
        session = null;
        offlineState = reason;
        generation++;
        changed();
    }

    /** 日志与 SSE 只记录授权状态，禁止发送原始 OAuth 结果。 */
    private void changed() {
        LOG.info("授权状态变更 status={}, generation={}", state(), generation);
        events.send("auth.changed", status());
        notifications.auth(state());
    }

    private static long now() {
        return Instant.now().getEpochSecond();
    }
}
