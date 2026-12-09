package com.example.payments.api;

import com.example.payments.support.TestData;
import com.example.payments.support.TestIssuer;
import com.nimbusds.jwt.PlainJWT;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.time.Instant;
import java.util.Date;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Stream;

import static com.example.payments.support.TestIssuer.READER;
import static com.example.payments.support.TestIssuer.READ_WRITE;
import static com.example.payments.support.TestIssuer.WRITER;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The whole application (on H2) with real signed tokens from {@link TestIssuer}: this checks the
 * production token rules (signature, expiry, issuer, audience, azp) and payment ownership end to end.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("h2")
class TokenValidationTest {

    private static final TestIssuer ISSUER = TestIssuer.shared();

    @DynamicPropertySource
    static void trustTheTestIssuer(DynamicPropertyRegistry registry) {
        registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", () -> TestIssuer.ISSUER);
        registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri", ISSUER::jwkSetUri);
    }

    @Autowired
    MockMvc mvc;

    @Test
    void aPaymentIsVisibleToTheClientThatSubmittedItAndToNoOtherClient() throws Exception {
        String location = submit(ISSUER.token(WRITER, READ_WRITE))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getHeader("Location");

        mvc.perform(get(location).header(HttpHeaders.AUTHORIZATION, "Bearer " + ISSUER.token(WRITER, READ_WRITE)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RECEIVED"));
        // A valid token of another client of the same realm: the payment exists, but not for this client.
        mvc.perform(get(location).header(HttpHeaders.AUTHORIZATION, "Bearer " + ISSUER.token(READER, "payments:read")))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PAY-404-PAYMENT-NOT-FOUND"));
    }

    static Stream<Arguments> rejectedTokens() {
        return Stream.of(
                rejected("expired two minutes ago (more than the 60 s clock tolerance)",
                        i -> i.token(i.claims(WRITER, READ_WRITE).expirationTime(Date.from(Instant.now().minusSeconds(120))))),
                rejected("issued for another API (aud)",
                        i -> i.token(i.claims(WRITER, READ_WRITE).audience("another-api"))),
                rejected("issued by another realm (iss)",
                        i -> i.token(i.claims(WRITER, READ_WRITE).issuer("http://issuer.test/realms/other"))),
                rejected("without the client id (azp)",
                        i -> i.token(i.claims(WRITER, READ_WRITE).claim("azp", null))),
                rejected("signed by a key the issuer never published",
                        i -> i.tokenFromStranger(WRITER, READ_WRITE)),
                rejected("not signed at all (alg none)",
                        i -> new PlainJWT(i.claims(WRITER, READ_WRITE).build()).serialize()));
    }

    private static Arguments rejected(String why, Function<TestIssuer, String> token) {
        return Arguments.of(why, token);
    }

    @ParameterizedTest(name = "a token {0} is 401")
    @MethodSource("rejectedTokens")
    void rejectsTokensThatAreNotForUs(String why, Function<TestIssuer, String> token) throws Exception {
        submit(token.apply(ISSUER))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, containsString("invalid_token")))
                .andExpect(jsonPath("$.code").value("PAY-401-UNAUTHENTICATED"));
    }

    @Test
    void aValidTokenWithoutTheWriteScopeIs403() throws Exception {
        submit(ISSUER.token(READER, "payments:read"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("PAY-403-FORBIDDEN"));
    }

    private ResultActions submit(String token) throws Exception {
        return mvc.perform(post("/payments")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(TestData.validRequestJson()));
    }
}
