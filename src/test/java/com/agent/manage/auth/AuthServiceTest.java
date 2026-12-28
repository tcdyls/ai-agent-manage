package com.agent.manage.auth;

import com.agent.manage.auth.OpenAiOAuth.Login;
import com.agent.manage.auth.OpenAiOAuth.Tokens;
import com.agent.manage.common.AccountReset;
import com.agent.manage.common.ApiException;
import com.agent.manage.common.Events;
import com.agent.manage.notification.NotificationService;
import com.agent.manage.config.PlatformProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.jupiter.api.Assertions.*;

/** 远端 OAuth 返回虚构测试凭据，数据库初始化和 Windows 凭据保护使用真实实现。 */
class AuthServiceTest {
    private static final String PLAN = "openid chatgpt.tokens.use.direct";
    private final FakeOAuth oauth = new FakeOAuth();
    private final List<Object> resets = new ArrayList<>();
    private JdbcTemplate jdbc;
    private AuthService auth;

    private static class FakeOAuth extends OpenAiOAuth {
        private final AtomicInteger renewals = new AtomicInteger();
        private Tokens next = tokens(PLAN, 3600);
        private Login login;
        private String revoked;
        private ApiException exchangeError;
        private ApiException refreshError;

        @Override
        String authorizationUrl(Login current, String host, boolean consent) {
            login = current;
            return super.authorizationUrl(current, host, consent);
        }

        @Override
        Tokens exchange(Login current, String client, String code) {
            if (exchangeError != null) {
                throw exchangeError;
            }
            return next;
        }

        @Override
        Tokens refresh(String client, Tokens previous) {
            renewals.incrementAndGet();
            if (refreshError != null) {
                throw refreshError;
            }
            return new Tokens(previous.subject(), "new-access", "new-refresh", PLAN,
                Instant.now().getEpochSecond() + 3600);
        }

        @Override
        boolean revoke(String client, String token) {
            revoked = token;
            return false;
        }
    }

    @BeforeEach
    void setup(@TempDir Path directory) {
        var dataSource = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("auth.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/schema.sql")).execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        auth = restart("");
    }

    /** 重新构造服务，确保测试从磁盘读取而非复用内存状态。 */
    private AuthService restart(String model) {
        var instance = new AuthService(jdbc, oauth, new PlatformProperties(null, null, model),
            new Events(), resets::add, org.mockito.Mockito.mock(NotificationService.class));
        instance.initialize();
        return instance;
    }

    private static Tokens tokens(String scope, int seconds) {
        return new Tokens("subject-a", "mock-access", "mock-refresh", scope, Instant.now().getEpochSecond() + seconds);
    }

    private void login() {
        auth.beginLogin(17860);
        auth.completeLogin(Map.of("state", oauth.login.state(), "code", "example", "client_id", "oaiapp_test"));
    }

    /** 未登录、state 不匹配、用户拒绝、重放回调、首次未签发 client_id 均不能进入换码成功分支。 */
    @Test
    void validatesOneTimeStateAndIssuedClientId() {
        assertEquals("NOT_LOGGED_IN", assertThrows(ApiException.class, () -> auth.lease(true)).code());
        String url = (String) auth.beginLogin(17860).get("authorizationUrl");
        assertTrue(url.contains("client_id=dynamic_agent_client"));
        assertTrue(url.contains("agent_name_hint=ai_agent_manage"));
        assertTrue(url.contains("code_challenge_method=S256"));
        assertFalse(url.contains(oauth.login.verifier()));
        assertEquals("http://127.0.0.1:17860/auth/callback", oauth.login.callback());
        assertEquals("INVALID_STATE", assertThrows(ApiException.class,
            () -> auth.completeLogin(Map.of("state", "mismatch"))).code());
        var denied = Map.of("state", oauth.login.state(), "error", "access_denied");
        assertEquals("OAUTH_DENIED", assertThrows(ApiException.class, () -> auth.completeLogin(denied)).code());
        assertEquals("INVALID_STATE", assertThrows(ApiException.class, () -> auth.completeLogin(denied)).code());
        auth.beginLogin(17860);
        var missing = Map.of("state", oauth.login.state(), "code", "example");
        assertEquals("INVALID_CALLBACK", assertThrows(ApiException.class, () -> auth.completeLogin(missing)).code());
        assertEquals("NOT_LOGGED_IN", auth.status().get("status"));
    }

    /** 客户端注册和换码是两个独立步骤，换码中断后应复用注册信息。 */
    @Test
    void reusesIssuedClientAfterInterruptedExchange() {
        oauth.exchangeError = new ApiException(502, "OAUTH_UNAVAILABLE", "模拟换码中断");
        assertThrows(ApiException.class, this::login);
        auth = restart("");
        assertEquals("NOT_LOGGED_IN", auth.status().get("status"));
        assertTrue(auth.beginLogin(17860).get("authorizationUrl").toString().contains("client_id=oaiapp_test"));
        var wrong = Map.of("state", oauth.login.state(), "code", "example", "client_id", "oaiapp_other");
        assertEquals("INVALID_CALLBACK", assertThrows(ApiException.class, () -> auth.completeLogin(wrong)).code());
    }

    /** scope 取自换码响应；只有身份的账户不得发起模型请求。 */
    @Test
    @EnabledOnOs(OS.WINDOWS)
    void requiresPlanPermissionFromTokenResponse() {
        oauth.next = tokens("openid", 3600);
        auth.beginLogin(17860);
        auth.completeLogin(Map.of("state", oauth.login.state(), "code", "example", "scope", PLAN,
            "client_id", "oaiapp_test"));
        assertEquals("PLAN_DENIED", assertThrows(ApiException.class, () -> auth.lease(true)).code());
        assertEquals(true, auth.status().get("loggedIn"));
        assertEquals(false, auth.status().get("planAuthorized"));
        assertTrue(auth.beginLogin(17860).get("authorizationUrl").toString().contains("prompt=consent"));
    }

    /** 模型验证记录按账号加密持久化，旧授权的迟到回调不能向新会话写入验证结果。 */
    @Test
    @EnabledOnOs(OS.WINDOWS)
    void keepsIndependentModelChecksAcrossRestart() {
        login();
        long generation = auth.generation();
        auth.verified(generation, "alpha");
        assertEquals("UNVERIFIED", assertThrows(ApiException.class, () -> auth.lease(false, "beta")).code());
        auth.verified(generation, "beta");
        auth = restart("");
        assertEquals(java.util.Set.of("alpha", "beta"), auth.verifiedModels());
        assertTrue(auth.isVerified("alpha"));
        assertEquals("mock-access", auth.lease(false, "beta").token());
        long previous = auth.generation();
        login();
        assertTrue(auth.verifiedModels().isEmpty());
        assertEquals("AUTH_CHANGED", assertThrows(ApiException.class, () -> auth.verified(previous, "alpha")).code());
    }

    /** 明确拒绝和短暂故障按模型独立保存，不使其他模型或已登录账号一起失效。 */
    @Test
    @EnabledOnOs(OS.WINDOWS)
    void tracksIndividualModelFailuresUntilSuccessOrNewLogin() {
        login();
        auth.verified(auth.generation(), "alpha");
        auth.verified(auth.generation(), "beta");
        auth.rejected(auth.generation(), "MODEL_UNAVAILABLE", "alpha");
        auth.rejected(auth.generation(), "VERIFY_TIMEOUT", "gamma");
        auth = restart("");
        assertEquals("READY", auth.status().get("status"));
        assertEquals("UNAVAILABLE", auth.modelFailure("alpha"));
        assertEquals("TEMPORARILY_UNAVAILABLE", auth.modelFailure("gamma"));
        assertThrows(ApiException.class, () -> auth.lease(false, "alpha"));
        assertEquals("mock-access", auth.lease(false, "beta").token());
        auth.verified(auth.generation(), "alpha");
        assertNull(auth.modelFailure("alpha"));
        assertTrue(auth.isVerified("alpha"));
        long oldGeneration = auth.generation();
        login();
        auth.rejected(oldGeneration, "MODEL_UNAVAILABLE", "beta");
        assertNull(auth.modelFailure("beta"));
        assertNull(auth.modelFailure("gamma"));
    }

    /** 模型验证需成功回复，换模型或额度不足后须显式验证。退出后保留绑定的客户端。 */
    @Test
    @EnabledOnOs(OS.WINDOWS)
    void restoresEncryptedCredentialsAndChecksModelAndIdentity() {
        login();
        byte[] blob = jdbc.queryForObject("SELECT credential FROM account_profile WHERE id=1", byte[].class);
        assertFalse(new String(blob, ISO_8859_1).contains("mock-access"));
        assertEquals("UNVERIFIED", assertThrows(ApiException.class, () -> auth.lease(false)).code());
        var lease = auth.lease(true);
        assertFalse(lease.toString().contains("mock-access"));
        auth.verified(lease.generation());
        auth = restart("");
        assertEquals("mock-access", auth.lease(false).token());
        assertEquals("UNVERIFIED", restart("other-model").status().get("status"));
        auth.rejected(auth.generation(), "USAGE_LIMIT");
        assertEquals(429, assertThrows(ApiException.class, () -> auth.lease(false)).status());
        auth.verified(auth.lease(true).generation());
        oauth.next = new Tokens("subject-b", "b", "b", PLAN, 1);
        assertEquals("ACCOUNT_MISMATCH", assertThrows(ApiException.class, this::login).code());
        assertEquals("mock-access", auth.lease(false).token());
        assertEquals("UNCONFIRMED", auth.logout().get("revocation"));
        assertInstanceOf(AccountReset.class, resets.getFirst());
        assertEquals("NOT_LOGGED_IN", restart("").status().get("status"));
        String url = (String) auth.beginLogin(17860).get("authorizationUrl");
        assertTrue(url.contains("client_id=oaiapp_test"));
        assertFalse(url.contains("agent_name_hint"));
    }

    /** 两角色同步遇到过期凭据时只允许一次续期；晚到旧请求不能覆盖新会话。 */
    @Test
    @EnabledOnOs(OS.WINDOWS)
    void refreshesOnlyOnceAndPersistsTheRotatedCredential() throws Exception {
        oauth.next = tokens(PLAN, 30);
        login();
        long oldGeneration = auth.generation();
        CountDownLatch start = new CountDownLatch(1);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = workers.submit(() -> {
                start.await();
                return auth.lease(true);
            });
            var second = workers.submit(() -> {
                start.await();
                return auth.lease(true);
            });
            start.countDown();
            assertEquals(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
        }
        assertEquals(1, oauth.renewals.get());
        assertTrue(auth.generation() > oldGeneration);
        auth.verified(auth.generation());
        auth.rejected(oldGeneration, "AUTH_EXPIRED");
        assertEquals("new-access", auth.lease(false).token());
        restart("").logout();
        assertEquals("new-refresh", oauth.revoked);
    }

    /** 临时网络失败不清理凭据，确认失效才要求重新授权。 */
    @Test
    @EnabledOnOs(OS.WINDOWS)
    void preservesRecoverableCredentialsAndClearsTerminalFailures() {
        oauth.next = tokens(PLAN, 30);
        login();
        oauth.refreshError = new ApiException(502, "OAUTH_UNAVAILABLE", "模拟网络中断");
        assertThrows(ApiException.class, () -> auth.lease(true));
        assertEquals(true, restart("").status().get("loggedIn"));
        oauth.refreshError = new ApiException(401, "AUTH_EXPIRED", "模拟续期失效");
        assertThrows(ApiException.class, () -> auth.lease(true));
        assertEquals("AUTH_EXPIRED", auth.status().get("status"));
        assertEquals("NOT_LOGGED_IN", restart("").status().get("status"));
    }
}
