package dev.bored.stream.config;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * The resource-server setup end to end with real signed tokens: what is accepted, what is refused, and which role may
 * write. The auth service is replaced by a local key set and a local revoked-session list.
 */
@SpringBootTest(properties = {
        "spring.cache.type=simple",
        "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration,"
                + "org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration"
})
@AutoConfigureMockMvc
class ResourceServerSecurityTest {

    private static final String ISSUER = "http://auth.test";
    private static final ECKey KEY = generateKey("test-key");
    /** Valid for every write: bodies are validated before method security runs, so an empty one would give 400. */
    private static final String VALID_BODY = "{\"caption\":\"hello\"}";
    private static final HttpServer AUTH = startFakeAuthService();

    /** Every write the service exposes. */
    static Stream<Arguments> writes() {
        return Stream.of(
                Arguments.of("POST", "/api/v1/feed"),
                Arguments.of("PUT", "/api/v1/feed/1"),
                Arguments.of("DELETE", "/api/v1/feed/1"),
                Arguments.of("POST", "/api/v1/feed/v2"),
                Arguments.of("DELETE", "/api/v1/feed/v2/1"));
    }

    @Autowired
    private MockMvc mockMvc;

    @DynamicPropertySource
    static void fakeAuthService(DynamicPropertyRegistry registry) {
        String base = "http://127.0.0.1:" + AUTH.getAddress().getPort();
        registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", () -> ISSUER);
        registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri", () -> base + "/oauth2/jwks");
        registry.add("bored.security.revocation.url", () -> base + "/api/revoked-sessions");
    }

    @AfterAll
    static void stop() {
        AUTH.stop(0);
    }

    @ParameterizedTest
    @MethodSource("writes")
    void theOwnerMayWrite(String method, String path) throws Exception {
        assertThat(status(method, path, "Authorization", bearer(token(claims("bored-api", ISSUER, "OWNER", "USER")))))
                .isNotIn(401, 403);
    }

    @ParameterizedTest
    @MethodSource("writes")
    void aPlainUserIsForbiddenToWrite(String method, String path) throws Exception {
        assertThat(status(method, path, "Authorization", bearer(token(claims("bored-api", ISSUER, "USER"))))).isEqualTo(403);
    }

    @ParameterizedTest
    @MethodSource("writes")
    void anonymousCallersAreUnauthorizedToWrite(String method, String path) throws Exception {
        assertThat(status(method, path, null, null)).isEqualTo(401);
    }

    @Test
    void readsStayPublic() throws Exception {
        assertThat(status("GET", "/api/v1/feed", null, null)).isNotIn(401, 403);
    }

    @Test
    void aTokenIssuedForTheWebClientIsRefused() throws Exception {
        assertThat(status("PUT", "/api/v1/feed/1", "Authorization",
                bearer(token(claims("bored-web", ISSUER, "OWNER"))))).isEqualTo(401);
    }

    @Test
    void aTokenFromAnotherIssuerIsRefused() throws Exception {
        assertThat(status("PUT", "/api/v1/feed/1", "Authorization",
                bearer(token(claims("bored-api", "https://supabase.example/auth/v1", "OWNER"))))).isEqualTo(401);
    }

    @Test
    void anExpiredTokenIsRefused() throws Exception {
        JWTClaimsSet expired = new JWTClaimsSet.Builder(claims("bored-api", ISSUER, "OWNER"))
                .expirationTime(Date.from(Instant.now().minusSeconds(300))).build();

        assertThat(status("PUT", "/api/v1/feed/1", "Authorization", bearer(token(expired)))).isEqualTo(401);
    }

    @Test
    void aTokenSignedWithAnotherKeyIsRefused() throws Exception {
        String forged = sign(claims("bored-api", ISSUER, "OWNER"), generateKey("test-key"));

        assertThat(status("PUT", "/api/v1/feed/1", "Authorization", bearer(forged))).isEqualTo(401);
    }

    @Test
    void aSymmetricallySignedTokenIsRefused() throws Exception {
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.HS256).keyID("test-key").build(),
                claims("bored-api", ISSUER, "OWNER"));
        jwt.sign(new MACSigner("0123456789abcdef0123456789abcdef"));

        assertThat(status("PUT", "/api/v1/feed/1", "Authorization", bearer(jwt.serialize()))).isEqualTo(401);
    }

    @Test
    void aRevokedSessionIsRefused() throws Exception {
        JWTClaimsSet revoked = new JWTClaimsSet.Builder(claims("bored-api", ISSUER, "OWNER"))
                .claim("sid", "revoked-session").build();

        assertThat(status("PUT", "/api/v1/feed/1", "Authorization", bearer(token(revoked)))).isEqualTo(401);
    }

    @Test
    void theGatewayForwardsTheUsersTokenNextToCloudRunsOwn() throws Exception {
        MockHttpServletRequestBuilder put = request(HttpMethod.PUT, "/api/v1/feed/1")
                .contentType(MediaType.APPLICATION_JSON).content(VALID_BODY)
                .header("Authorization", "Bearer google-id-token-meant-for-cloud-run")
                .header("X-Forwarded-Authorization", bearer(token(claims("bored-api", ISSUER, "OWNER"))));

        assertThat(mockMvc.perform(put).andReturn().getResponse().getStatus()).isNotIn(401, 403);
    }

    private int status(String method, String path, String header, String value) throws Exception {
        MockHttpServletRequestBuilder builder = request(HttpMethod.valueOf(method), path)
                .contentType(MediaType.APPLICATION_JSON).content(VALID_BODY);
        if (header != null) {
            builder.header(header, value);
        }
        MvcResult result = mockMvc.perform(builder).andReturn();
        return result.getResponse().getStatus();
    }

    private static String bearer(String token) {
        return "Bearer " + token;
    }

    private static JWTClaimsSet claims(String audience, String issuer, String... roles) {
        Instant now = Instant.now();
        return new JWTClaimsSet.Builder()
                .issuer(issuer).audience(audience).subject("70031ffb-41f0-48ff-b5f6-6150253f5c63")
                .claim("roles", new java.util.ArrayList<>(List.of(roles)))
                .claim("sid", UUID.randomUUID().toString())
                .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(900))).build();
    }

    private static String token(JWTClaimsSet claims) throws JOSEException {
        return sign(claims, KEY);
    }

    private static String sign(JWTClaimsSet claims, ECKey key) throws JOSEException {
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).keyID(key.getKeyID()).build(), claims);
        jwt.sign(new ECDSASigner(key));
        return jwt.serialize();
    }

    private static ECKey generateKey(String id) {
        try {
            return new ECKeyGenerator(Curve.P_256).keyID(id).generate();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    private static HttpServer startFakeAuthService() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/oauth2/jwks", exchange -> respond(exchange, new JWKSet(KEY.toPublicJWK()).toString()));
            server.createContext("/api/revoked-sessions", exchange -> respond(exchange, "{\"sids\":[\"revoked-session\"]}"));
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
