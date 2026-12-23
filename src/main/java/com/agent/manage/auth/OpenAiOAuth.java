package com.agent.manage.auth;

import com.agent.manage.common.ApiException;
import com.agent.manage.common.SafeLog;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.SignedJWT;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.text.ParseException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static java.nio.charset.StandardCharsets.UTF_8;

/** 个人本机客户端的 OAuth 公共客户端流程，端点固定为 OpenAI 生产环境。 */
@Component
class OpenAiOAuth {
    private static final Logger LOG = LoggerFactory.getLogger(OpenAiOAuth.class);
    static final String ISSUER = "https://auth.openai.com";
    static final String REGISTER = "dynamic_agent_client";
    static final int LOGIN_SECONDS = 600;
    private static final String RESOURCE = "https://api.openai.com/v1";
    private static final String PLAN_SCOPE = "chatgpt.tokens.use.direct";
    private static final Set<String> TERMINAL_ERRORS = Set.of("invalid_grant", "invalid_refresh_token",
        "token_expired", "refresh_token_expired", "refresh_token_invalidated", "refresh_token_reused");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder BASE64 = Base64.getUrlEncoder().withoutPadding();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();

    /** 每次授权独立保存 state、nonce 和 PKCE 校验值。 */
    record Login(String state, String nonce, String verifier, String callback, String clientId, long expiresAt) {
        @Override
        public String toString() {
            return "Login[redacted]";
        }
    }

    /** 身份由已验证的 ID token 确定，后续请求只用 access token。 */
    record Tokens(String subject, String access, String refresh, String scope, long expiresAt) {
        boolean planAuthorized() {
            return Arrays.asList(scope.split("\\s+")).contains(PLAN_SCOPE);
        }

        @Override
        public String toString() {
            return "Tokens[redacted]";
        }
    }

    /** 只使用本机回环地址，换码时复用完全相同的 redirect_uri。 */
    Login createLogin(int port, String clientId) {
        return new Login(randomValue(), randomValue(), randomValue(), "http://127.0.0.1:" + port + "/auth/callback",
            clientId, Instant.now().getEpochSecond() + LOGIN_SECONDS);
    }

    /** 授权入口不携带任何已保存的令牌，回调时会核对账户身份。 */
    String authorizationUrl(Login login, String hostId, boolean requestConsent) {
        Map<String, String> params = new LinkedHashMap<>();
        if (login.clientId() == null) {
            params.put("client_id", REGISTER);
            params.put("agent_name_hint", "ai_agent_manage");
        } else {
            params.put("client_id", login.clientId());
            if (requestConsent) {
                params.put("prompt", "consent");
            }
        }
        params.put("ext_agent_host_id", hostId);
        params.put("scope", "openid profile email offline_access resource.invoke " + PLAN_SCOPE);
        params.put("resource", RESOURCE);
        params.put("response_type", "code");
        params.put("redirect_uri", login.callback());
        params.put("state", login.state());
        params.put("nonce", login.nonce());
        params.put("code_challenge_method", "S256");
        try {
            var digest = MessageDigest.getInstance("SHA-256").digest(login.verifier().getBytes(UTF_8));
            params.put("code_challenge", BASE64.encodeToString(digest));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("JDK 缺少 PKCE S256", ex);
        }
        return ISSUER + "/api/accounts/authorize?" + form(params);
    }

    /** 只接受已签发的客户端 ID，浏览器回调的 scope 不能作为套餐权限依据。 */
    Tokens exchange(Login login, String clientId, String code) {
        JsonNode data = requestTokens(Map.of("grant_type", "authorization_code", "client_id", clientId,
            "code", code, "code_verifier", login.verifier(), "redirect_uri", login.callback(), "resource", RESOURCE));
        String subject = validateIdentity(data.path("id_token").asText(""), clientId, login.nonce());
        return tokens(data, subject, "");
    }

    /** 不传 scope 保留原授权；成功后刷新令牌必须整体替换。 */
    Tokens refresh(String clientId, Tokens previous) {
        JsonNode data = requestTokens(Map.of("grant_type", "refresh_token", "client_id", clientId,
            "refresh_token", previous.refresh(), "resource", RESOURCE));
        if (data.hasNonNull("id_token")
            && !previous.subject().equals(validateIdentity(data.path("id_token").asText(""), clientId, null))) {
            throw invalidIdentity();
        }
        Tokens next = tokens(data, previous.subject(), previous.scope());
        if (next.planAuthorized() && !StringUtils.hasText(next.refresh())) {
            throw new ApiException(401, "AUTH_EXPIRED", "续期响应缺少新凭据，请重新授权");
        }
        return next;
    }

    /** 退出时对瞬时故障退避一次。返回 false 时调用方仍需清理本机凭据。 */
    boolean revoke(String clientId, String refresh) {
        var request = post("/api/accounts/oauth/revoke", Map.of("client_id", clientId,
            "token_type_hint", "refresh_token", "token", refresh));
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                if (attempt > 0) {
                    Thread.sleep(500);
                }
                int status = send(request).statusCode();
                if (status < 500) {
                    return status == 200;
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                SafeLog.error(LOG, "撤销授权时请求中断", ex);
                return false;
            } catch (IOException ex) {
                SafeLog.error(LOG, "远端会话撤销未确认", ex);
            }
        }
        return false;
    }

    /** 身份授权和套餐授权独立，只有已获套餐权限的响应才要求提供可用访问令牌。 */
    private Tokens tokens(JsonNode data, String subject, String defaultScope) {
        long lifetime = data.path("expires_in").asLong();
        Tokens result = new Tokens(subject, data.path("access_token").asText(""),
            data.path("refresh_token").asText(""), data.path("scope").asText(defaultScope),
            Instant.now().getEpochSecond() + lifetime);
        if (result.planAuthorized() && (!StringUtils.hasText(result.access()) || lifetime <= 0
            || !"Bearer".equalsIgnoreCase(data.path("token_type").asText()))) {
            throw new ApiException(502, "INVALID_OAUTH_RESPONSE", "授权服务返回的凭据不完整");
        }
        return result;
    }

    /** 只信任固定签发方的密钥和 RS256，不根据 JWT 头部访问外部地址。 */
    private String validateIdentity(String value, String clientId, String nonce) {
        try {
            SignedJWT jwt = SignedJWT.parse(value);
            String keyId = jwt.getHeader().getKeyID();
            if (!JWSAlgorithm.RS256.equals(jwt.getHeader().getAlgorithm()) || !StringUtils.hasText(keyId)) {
                throw invalidIdentity();
            }
            var request = HttpRequest.newBuilder(URI.create(ISSUER + "/.well-known/jwks.json"))
                .timeout(Duration.ofSeconds(10)).GET().build();
            var response = send(request);
            if (response.statusCode() != 200) {
                throw new ApiException(502, "OIDC_KEYS_UNAVAILABLE", "无法读取身份验证公钥");
            }
            var key = JWKSet.parse(response.body()).getKeyByKeyId(keyId);
            if (!(key instanceof RSAKey rsa) || !jwt.verify(new RSASSAVerifier(rsa.toRSAPublicKey()))) {
                throw invalidIdentity();
            }
            var claims = jwt.getJWTClaimsSet();
            var now = Instant.now();
            if (!ISSUER.equals(claims.getIssuer()) || !claims.getAudience().contains(clientId)
                || (claims.getAudience().size() > 1 && !clientId.equals(claims.getClaim("azp")))
                || claims.getExpirationTime() == null || !claims.getExpirationTime().toInstant().isAfter(now)
                || (claims.getNotBeforeTime() != null && claims.getNotBeforeTime().toInstant().isAfter(now))
                || (nonce != null && !nonce.equals(claims.getClaim("nonce")))
                || !StringUtils.hasText(claims.getSubject())) {
                throw invalidIdentity();
            }
            return claims.getSubject();
        } catch (ParseException | JOSEException ex) {
            SafeLog.error(LOG, "身份签名或声明无效", ex);
            throw invalidIdentity();
        } catch (IOException | InterruptedException ex) {
            throw unavailable(ex);
        }
    }

    /** 只有确定的刷新失效才清除本机凭据，网络和基础设施故障允许稍后重试。 */
    private JsonNode requestTokens(Map<String, String> fields) {
        try {
            var response = send(post("/api/accounts/oauth/token", fields));
            JsonNode data = JSON.readTree(response.body());
            if (response.statusCode() == 200 && data != null && data.isObject()) {
                return data;
            }
            if (data != null && "refresh_token".equals(fields.get("grant_type"))) {
                var error = data.path("error");
                String code = error.isObject() ? error.path("code").asText() : error.asText();
                if (TERMINAL_ERRORS.contains(code)) {
                    throw new ApiException(401, "AUTH_EXPIRED", "套餐授权已失效，请重新登录");
                }
            }
            throw new ApiException(502, "OAUTH_REJECTED", "获取凭据失败，请检查授权状态后重试");
        } catch (IOException | InterruptedException ex) {
            throw unavailable(ex);
        }
    }

    /** 仅发送固定 HTTPS 请求，测试时替换网络边界。 */
    HttpResponse<String> send(HttpRequest request) throws IOException, InterruptedException {
        return http.send(request, HttpResponse.BodyHandlers.ofString(UTF_8));
    }

    private static HttpRequest post(String path, Map<String, String> params) {
        return HttpRequest.newBuilder(URI.create(ISSUER + path)).timeout(Duration.ofSeconds(15))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(form(params))).build();
    }

    private static String form(Map<String, String> fields) {
        return fields.entrySet().stream()
            .map(field -> field.getKey() + "=" + URLEncoder.encode(field.getValue(), UTF_8))
            .collect(Collectors.joining("&"));
    }

    private static String randomValue() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return BASE64.encodeToString(bytes);
    }

    private static ApiException invalidIdentity() {
        return new ApiException(401, "INVALID_IDENTITY", "身份验证失败，请重新登录");
    }

    private static ApiException unavailable(Exception ex) {
        if (ex instanceof InterruptedException) {
            Thread.currentThread().interrupt();
        }
        SafeLog.error(LOG, "授权服务请求失败", ex);
        return new ApiException(502, "OAUTH_UNAVAILABLE", "暂时无法访问授权服务，请稍后重试");
    }
}
