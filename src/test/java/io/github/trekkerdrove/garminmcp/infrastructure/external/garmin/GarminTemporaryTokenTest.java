package io.github.trekkerdrove.garminmcp.infrastructure.external.garmin;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Date;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import io.github.trekkerdrove.garminmcp.application.port.out.GarminActivityProbe.Outcome;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

class GarminTemporaryTokenTest {
    @TempDir
    Path temporaryDirectory;

    @ParameterizedTest
    @CsvSource({"test-key, 3600, ACTIVITY_FOUND", "different-key, 3600, RATE_LIMITED", "test-key, -60, RATE_LIMITED"})
    void acceptsOnlyAnUnexpiredTokenForTheConfiguredKey(String fileKey, long validitySeconds, Outcome outcome)
            throws Exception {
        var claims = new JWTClaimsSet.Builder()
                .expirationTime(Date.from(Instant.now().plusSeconds(validitySeconds))).build();
        var jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
        jwt.sign(new MACSigner(new byte[32]));
        String accessToken = jwt.serialize();
        String keyFingerprint = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(fileKey.getBytes(StandardCharsets.UTF_8)));
        Path secret = temporaryDirectory.resolve("garmin_access_token.json");
        Files.writeString(secret, JsonMapper.builder().build().writeValueAsString(
                Map.of("apiKeySha256", keyFingerprint, "accessToken", accessToken)));

        var tokenExchanges = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/personalapitoken-service/personal-api/personal-api-key/token", exchange -> {
            tokenExchanges.incrementAndGet();
            exchange.sendResponseHeaders(429, -1);
            exchange.close();
        });
        server.createContext("/activitylist-service/activities/search/activities", exchange -> {
            if (("Bearer " + accessToken).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                byte[] activities = "[{}]".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, activities.length);
                try (var body = exchange.getResponseBody()) {
                    body.write(activities);
                }
            } else {
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
            }
        });
        server.start();
        try {
            var client = new GarminHttpClient("test-key", "http://127.0.0.1:" + server.getAddress().getPort(), secret);
            assertThat(client.probeActivity()).isEqualTo(outcome);
            assertThat(tokenExchanges).hasValue(outcome == Outcome.ACTIVITY_FOUND ? 0 : 1);
        } finally {
            server.stop(0);
        }
    }
}
