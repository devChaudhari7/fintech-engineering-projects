package com.example.payments.support;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;

/**
 * A tiny stand-in for Keycloak in tests: it owns an RSA key pair, publishes the public key as a JWK set
 * over HTTP (like Keycloak's /protocol/openid-connect/certs), and signs tokens with the private key.
 *
 * <p>Pointing the service's {@code jwk-set-uri} here means tests exercise the REAL token checks:
 * signature, expiry, issuer, audience and azp, exactly as configured for production. One instance per
 * test JVM (started on first use), so Spring can reuse its test contexts.
 */
public final class TestIssuer {

    public static final String ISSUER = "http://issuer.test/realms/payments";
    public static final String AUDIENCE = "payments-api";
    public static final String WRITER = "payments-client";
    public static final String READER = "payments-reader";
    public static final String[] READ_WRITE = {"payments:read", "payments:write"};

    private static final TestIssuer SHARED = start();

    private final RSAKey signingKey;
    private final HttpServer server;

    private TestIssuer(RSAKey signingKey, HttpServer server) {
        this.signingKey = signingKey;
        this.server = server;
    }

    public static TestIssuer shared() {
        return SHARED;
    }

    private static TestIssuer start() {
        try {
            RSAKey key = new RSAKeyGenerator(2048).keyID("test-key-1").generate();
            byte[] jwks = new JWKSet(key.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/jwks", exchange -> {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, jwks.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(jwks);
                }
            });
            server.start();
            Runtime.getRuntime().addShutdownHook(new Thread(() -> server.stop(0)));
            return new TestIssuer(key, server);
        } catch (Exception e) {
            throw new IllegalStateException("could not start the test token issuer", e);
        }
    }

    public String jwkSetUri() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/jwks";
    }

    /** Claims of a valid token, ready to be changed by a test before signing. */
    public JWTClaimsSet.Builder claims(String clientId, String... scopes) {
        Instant now = Instant.now();
        return new JWTClaimsSet.Builder()
                .issuer(ISSUER)
                .audience(AUDIENCE)
                .subject("service-account-" + clientId)
                .claim("azp", clientId)
                .claim("scope", String.join(" ", scopes))
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(300)))
                .jwtID(UUID.randomUUID().toString());
    }

    public String token(String clientId, String... scopes) {
        return token(claims(clientId, scopes));
    }

    public String token(JWTClaimsSet.Builder claims) {
        return sign(claims.build(), signingKey);
    }

    /** A well-formed token with the same key id, signed by a key this issuer never published. */
    public String tokenFromStranger(String clientId, String... scopes) {
        try {
            RSAKey stranger = new RSAKeyGenerator(2048).keyID(signingKey.getKeyID()).generate();
            return sign(claims(clientId, scopes).build(), stranger);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String sign(JWTClaimsSet claims, RSAKey key) {
        try {
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256)
                    .keyID(key.getKeyID()).type(JOSEObjectType.JWT).build(), claims);
            jwt.sign(new RSASSASigner(key));
            return jwt.serialize();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
