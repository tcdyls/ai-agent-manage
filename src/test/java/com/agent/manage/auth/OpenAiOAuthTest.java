package com.agent.manage.auth;

import com.agent.manage.common.ApiException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.Test;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.Date;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 使用临时测试签名和模拟 HTTP 响应，验证真正的 OIDC 验签及字段约束，不接触用户账号。 */
class OpenAiOAuthTest {
    private static final String CLIENT = "oaiapp_mock";

    @SuppressWarnings("unchecked")
    private static HttpResponse<String> response(int status, String body) {
        HttpResponse<String> result = mock(HttpResponse.class);
        when(result.statusCode()).thenReturn(status);
        when(result.body()).thenReturn(body);
        return result;
    }

    /** 签名正确的 ID token 也不能用于另一客户端或另一轮登录。 */
    @Test
    void checksSigningKeyNonceAudienceAndExpiration() throws Exception {
        RSAKey signingKey = new RSAKeyGenerator(2048).keyID("test-id").generate();
        class Stub extends OpenAiOAuth {
            String reply;
            RSAKey publicKey = signingKey.toPublicJWK();

            @Override
            HttpResponse<String> send(HttpRequest request) {
                assertEquals("auth.openai.com", request.uri().getHost());
                return switch (request.uri().getPath()) {
                    case "/.well-known/jwks.json" -> response(200, new JWKSet(publicKey).toString());
                    case "/api/accounts/oauth/token" -> response(200, reply);
                    default -> throw new AssertionError("未知认证接口");
                };
            }
        }
        var oauth = new Stub();
        var login = oauth.createLogin(17860, null);
        oauth.reply = tokenReply(signingKey, login.nonce(), 600);
        var valid = oauth.exchange(login, CLIENT, "test-code");
        assertEquals("test-subject", valid.subject());
        assertTrue(valid.planAuthorized());
        assertThrows(ApiException.class, () -> oauth.exchange(login, "different", "test-code"));
        assertThrows(ApiException.class, () -> oauth.exchange(oauth.createLogin(17860, null), CLIENT, "test-code"));
        oauth.reply = tokenReply(signingKey, login.nonce(), -1);
        assertThrows(ApiException.class, () -> oauth.exchange(login, CLIENT, "test-code"));
        oauth.reply = tokenReply(signingKey, login.nonce(), 600);
        oauth.publicKey = new RSAKeyGenerator(2048).keyID("test-id").generate().toPublicJWK();
        assertThrows(ApiException.class, () -> oauth.exchange(login, CLIENT, "test-code"));
    }

    /** 生成只在当前测试生命周期内有效的签名身份声明。 */
    private static String tokenReply(RSAKey key, String nonce, int validitySeconds) throws Exception {
        var claims = new JWTClaimsSet.Builder().issuer(OpenAiOAuth.ISSUER).subject("test-subject").audience(CLIENT)
            .claim("nonce", nonce).expirationTime(Date.from(Instant.now().plusSeconds(validitySeconds))).build();
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), claims);
        jwt.sign(new RSASSASigner(key));
        return new ObjectMapper().writeValueAsString(Map.of("access_token", "example", "token_type", "Bearer",
            "refresh_token", "example-refresh", "expires_in", 3600, "id_token", jwt.serialize(),
            "scope", "openid chatgpt.tokens.use.direct"));
    }

    /** 失效的刷新凭据与短暂的 OAuth 服务器异常采用不同错误码。 */
    @Test
    void distinguishesRefreshErrors() {
        class Stub extends OpenAiOAuth {
            String error;

            @Override
            HttpResponse<String> send(HttpRequest request) {
                return response(400, error);
            }
        }
        var oauth = new Stub();
        var previous = new OpenAiOAuth.Tokens("test-subject", "test", "example", "openid", 1);
        oauth.error = "{\"error\":\"invalid_grant\"}";
        assertEquals("AUTH_EXPIRED", assertThrows(ApiException.class, () -> oauth.refresh(CLIENT, previous)).code());
        oauth.error = "{\"error\":{\"code\":\"server_error\"}}";
        assertEquals("OAUTH_REJECTED", assertThrows(ApiException.class, () -> oauth.refresh(CLIENT, previous)).code());
    }
}
