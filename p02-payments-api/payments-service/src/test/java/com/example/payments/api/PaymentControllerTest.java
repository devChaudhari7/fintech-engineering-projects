package com.example.payments.api;

import com.example.ledger.model.Money;
import com.example.payments.config.JacksonConfig;
import com.example.payments.config.PaymentsProperties;
import com.example.payments.config.SecurityConfig;
import com.example.payments.domain.Payment;
import com.example.payments.domain.PaymentInstruction;
import com.example.payments.processing.PaymentService;
import com.example.payments.processing.SubmissionResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.example.payments.support.TestData;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static com.example.payments.support.TestData.CREDITOR_IBAN;
import static com.example.payments.support.TestData.DEBTOR_IBAN;
import static com.example.payments.support.TestData.validRequest;
import static com.example.payments.support.TestData.with;
import static com.example.payments.support.TestData.without;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The web layer alone: controller, validation, error handling, security rules and the correlation
 * filter, with the service replaced by a Mockito mock. {@code jwt()} plays an already-verified token;
 * the token checks themselves are tested in TokenValidationTest.
 */
@WebMvcTest(PaymentController.class)
@Import({SecurityConfig.class, SecurityProblemHandler.class, JacksonConfig.class, PaymentControllerTest.Config.class})
class PaymentControllerTest {

    /** Wednesday 9 December 2026, 10:00 in Paris: a business day, before the cut-off. */
    static final Instant NOW = Instant.parse("2026-12-09T09:00:00Z");
    static final UUID PAYMENT_ID = UUID.fromString("0b9f3c2e-5d1a-4c6b-9e7f-2a3b4c5d6e7f");

    @TestConfiguration(proxyBeanMethods = false)
    @EnableConfigurationProperties(PaymentsProperties.class)
    static class Config {
        @Bean
        Clock clock() {
            return Clock.fixed(NOW, ZoneId.of("Europe/Paris"));
        }
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    ObjectMapper json;

    @MockitoBean
    PaymentService payments;

    // ---------------------------------------------------------------- the happy path

    @Test
    void acceptsAValidPaymentAndNormalisesIt() throws Exception {
        when(payments.submit(any(), any(), any())).thenAnswer(call -> new SubmissionResult(202, PAYMENT_ID,
                json.writeValueAsString(PaymentResponse.from(storedPayment(call.getArgument(0), call.getArgument(2)))), false));

        submit(with(validRequest(), "debtor.iban", TestData.DEBTOR_IBAN_PRINTED), writer())
                .andExpect(status().isAccepted())
                .andExpect(header().string("Location", "/payments/" + PAYMENT_ID))
                .andExpect(jsonPath("$.paymentId").value(PAYMENT_ID.toString()))
                .andExpect(jsonPath("$.status").value("RECEIVED"))
                .andExpect(jsonPath("$.instructedAmount.value").value("125.50"))
                .andExpect(jsonPath("$.debtorIban").value("FR76****0115"))
                .andExpect(jsonPath("$.creditorIban").value("DE59****1001"))
                .andExpect(jsonPath("$.statusReason").doesNotExist());

        ArgumentCaptor<PaymentInstruction> instruction = ArgumentCaptor.forClass(PaymentInstruction.class);
        verify(payments).submit(eq("payments-client"), any(), instruction.capture());
        assertThat(instruction.getValue().debtor().iban().value()).isEqualTo(DEBTOR_IBAN);
        assertThat(instruction.getValue().amount()).isEqualTo(Money.of("125.5", "EUR"));
        assertThat(instruction.getValue().requestedExecutionDate()).isNull();
    }

    // ---------------------------------------------------------------- validation: 400 with every problem listed

    @Test
    void listsEveryInvalidFieldInOneResponse() throws Exception {
        ObjectNode body = validRequest();
        with(body, "debtor.iban", "FR7699999000010000000000116");
        with(body, "creditor.bic", "TESTDE");
        with(body, "instructedAmount.value", "0");
        with(body, "remittanceInformation", "line one\nline two");
        with(body, "requestedExecutionDate", "2026-12-08");

        submit(body, writer())
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.type").value("https://example.com/problems/validation-error"))
                .andExpect(jsonPath("$.code").value("PAY-400-VALIDATION"))
                .andExpect(jsonPath("$.detail").value("5 fields are invalid."))
                .andExpect(jsonPath("$.instance").value("/payments"))
                .andExpect(jsonPath("$.errors[*].pointer").value(contains("#/creditor/bic", "#/debtor/iban",
                        "#/instructedAmount/value", "#/remittanceInformation", "#/requestedExecutionDate")))
                .andExpect(jsonPath("$.errors[1].detail").value(containsString("mod-97")))
                .andExpect(jsonPath("$.errors[4].detail").value("must not be in the past (today is 2026-12-09 in Europe/Paris)"));
        verify(payments, never()).submit(any(), any(), any());
    }

    @ParameterizedTest(name = "{0} = {1}")
    @CsvSource(delimiter = '|', value = {
            "debtor.iban            | FR76999990000100000000001150 | #/debtor/iban            | has 27 characters, this one has 28",
            "debtor.iban            | US64999990000100000000001    | #/debtor/iban            | country code US are not accepted",
            "debtor.bic             | LEDGZZPPXXX                  | #/debtor/bic             | ZZ is not an ISO 3166 country",
            "debtor.name            | '   '                        | #/debtor/name            | must not be blank",
            "instructedAmount.value | 10.505                       | #/instructedAmount/value | EUR allows at most 2 decimal place(s)",
            "instructedAmount.value | -5                           | #/instructedAmount/value | must be a JSON string holding a decimal number",
            "instructedAmount.value | 1e3                          | #/instructedAmount/value | must be a JSON string holding a decimal number",
            "instructedAmount.value | 0.00                         | #/instructedAmount/value | must be greater than 0",
            "instructedAmount.currency | SEK                       | #/instructedAmount/currency | currency SEK is not supported; supported: EUR, USD, GBP, CHF, JPY",
            "instructedAmount.currency | eur                       | #/instructedAmount/currency | 3-letter ISO 4217 code",
            "creditor.iban          | FR76 9999 9000 0100 0000 0000 115 | #/creditor/iban     | must be a different account from the debtor's",
            "requestedExecutionDate | 2027-03-10                   | #/requestedExecutionDate | must be at most 90 days ahead (latest 2027-03-09)"})
    void explainsEachRule(String field, String value, String pointer, String message) throws Exception {
        submit(with(validRequest(), field, value), writer())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors", hasSize(1)))
                .andExpect(jsonPath("$.errors[0].pointer").value(pointer))
                .andExpect(jsonPath("$.errors[0].detail").value(containsString(message)));
    }

    @Test
    void japaneseYenHasNoDecimals() throws Exception {
        ObjectNode body = with(with(validRequest(), "instructedAmount.currency", "JPY"), "instructedAmount.value", "100.5");
        submit(body, writer())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].detail").value("JPY allows at most 0 decimal place(s), got 100.5"));
    }

    @Test
    void aMissingPartyIsReported() throws Exception {
        submit(without(validRequest(), "creditor"), writer())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].pointer").value("#/creditor"))
                .andExpect(jsonPath("$.errors[0].detail").value("must not be null"));
    }

    @Test
    void aNameLongerThan140CharactersIsRefused() throws Exception {
        submit(with(validRequest(), "creditor.name", "x".repeat(141)), writer())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].pointer").value("#/creditor/name"));
    }

    // ---------------------------------------------------------------- JSON that cannot be read

    @Test
    void anAmountSentAsAJsonNumberIsRefused() throws Exception {
        String body = TestData.validRequestJson().replace("\"125.50\"", "125.50");
        submitRaw(body, writer())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PAY-400-MALFORMED-BODY"))
                .andExpect(jsonPath("$.errors[0].pointer").value("#/instructedAmount/value"))
                .andExpect(jsonPath("$.errors[0].detail").value(containsString("must be a JSON string")));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "unknown field   | \"remittanceInformation\"        | \"remittanceInfo\"                      | #/remittanceInfo         | unknown field",
            "bad date        | \"remittanceInformation\"        | \"requestedExecutionDate\":\"2026-13-01\",\"remittanceInformation\" | #/requestedExecutionDate | YYYY-MM-DD",
            "object as text  | {\"name\":\"Bob Schmidt\",\"iban\":\"DE59999999990000001001\",\"bic\":\"TESTDEFFXXX\"} | \"Bob\" | #/creditor | must be a JSON object"})
    void pointsAtTheFieldJacksonCouldNotRead(String scenario, String find, String replace, String pointer, String message)
            throws Exception {
        submitRaw(TestData.validRequestJson().replace(find, replace), writer())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PAY-400-MALFORMED-BODY"))
                .andExpect(jsonPath("$.errors[0].pointer").value(pointer))
                .andExpect(jsonPath("$.errors[0].detail").value(containsString(message)));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "not JSON at all      | hello                                      | The body is not valid JSON.",
            "trailing garbage     | {}{}                                       | The body is not valid JSON.",
            "empty body           | ''                                         | The request body is missing or unreadable.",
            "duplicate key        | {\"remittanceInformation\":\"a\",\"remittanceInformation\":\"b\"} | The JSON contains the same field twice."})
    void refusesBodiesThatAreNotJsonOfTheRightShape(String scenario, String body, String detail) throws Exception {
        submitRaw(body, writer())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PAY-400-MALFORMED-BODY"))
                .andExpect(jsonPath("$.detail").value(detail));
    }

    @Test
    void anotherContentTypeIs415AsAProblemDetail() throws Exception {
        mvc.perform(post("/payments").with(writer()).header("Idempotency-Key", newKey())
                        .contentType(MediaType.TEXT_PLAIN).content("pay Bob 10 EUR"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("PAY-415-HTTP"));
    }

    // ---------------------------------------------------------------- the Idempotency-Key header

    @ParameterizedTest(name = "key \"{0}\"")
    @CsvSource(value = {"''", "short", "has spaces in it", "äöü-not-ascii"})
    void needsAWellFormedIdempotencyKey(String key) throws Exception {
        MockHttpServletRequestBuilder request = post("/payments").with(writer())
                .contentType(MediaType.APPLICATION_JSON).content(TestData.validRequestJson());
        if (!key.isEmpty()) {
            request.header("Idempotency-Key", key);
        }
        mvc.perform(request)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("PAY-400-IDEMPOTENCY-KEY"));
        verify(payments, never()).submit(any(), any(), any());
    }

    // ---------------------------------------------------------------- security: 401 and 403 as problem details

    @Test
    void withoutATokenIs401WithTheBearerChallenge() throws Exception {
        mvc.perform(post("/payments").header("Idempotency-Key", newKey())
                        .contentType(MediaType.APPLICATION_JSON).content(TestData.validRequestJson()))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", "Bearer"))
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("PAY-401-UNAUTHENTICATED"))
                .andExpect(jsonPath("$.instance").value("/payments"))
                .andExpect(jsonPath("$.correlationId").isNotEmpty());
    }

    @Test
    void aTokenThatIsNotAJwtIs401InvalidToken() throws Exception {
        mvc.perform(get("/payments/" + PAYMENT_ID).header("Authorization", "Bearer not-a-jwt"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", containsString("error=\"invalid_token\"")))
                .andExpect(jsonPath("$.code").value("PAY-401-UNAUTHENTICATED"));
    }

    @Test
    void aReadOnlyClientCannotSubmit() throws Exception {
        submit(validRequest(), reader())
                .andExpect(status().isForbidden())
                .andExpect(header().string("WWW-Authenticate", containsString("insufficient_scope")))
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("PAY-403-FORBIDDEN"));
        verify(payments, never()).submit(any(), any(), any());
    }

    @Test
    void aWriteOnlyClientCannotRead() throws Exception {
        mvc.perform(get("/payments/" + PAYMENT_ID).with(jwt().jwt(j -> j.claim("azp", "w"))
                        .authorities(new SimpleGrantedAuthority(SecurityConfig.WRITE))))
                .andExpect(status().isForbidden());
    }

    @Test
    void anythingNotListedIsDenied() throws Exception {
        mvc.perform(get("/payments").with(reader())).andExpect(status().isForbidden());
        mvc.perform(get("/accounts/1").with(reader())).andExpect(status().isForbidden());
    }

    // ---------------------------------------------------------------- GET /payments/{id}

    @Test
    void returnsTheClientsOwnPayment() throws Exception {
        Payment stored = storedPayment("payments-reader", validInstruction());
        when(payments.find("payments-reader", PAYMENT_ID)).thenReturn(Optional.of(stored));

        mvc.perform(get("/payments/" + PAYMENT_ID).with(reader()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RECEIVED"))
                .andExpect(jsonPath("$.executionDate").value("2026-12-09"));
    }

    @Test
    void anUnknownOrMalformedIdIs404() throws Exception {
        when(payments.find(any(), any())).thenReturn(Optional.empty());
        mvc.perform(get("/payments/" + UUID.randomUUID()).with(reader()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PAY-404-PAYMENT-NOT-FOUND"));
        mvc.perform(get("/payments/not-a-uuid").with(reader()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value(not(containsString("not-a-uuid"))));
    }

    @Test
    void anUnexpectedErrorIs500WithoutInternals() throws Exception {
        when(payments.find(any(), any())).thenThrow(new IllegalStateException("connection refused to db-host-7"));
        mvc.perform(get("/payments/" + PAYMENT_ID).with(reader()))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("PAY-500-INTERNAL"))
                .andExpect(jsonPath("$.detail").value(not(containsString("db-host-7"))));
    }

    // ---------------------------------------------------------------- correlation id

    @Test
    void echoesAWellFormedCorrelationIdEverywhere() throws Exception {
        when(payments.find(any(), any())).thenReturn(Optional.empty());
        mvc.perform(get("/payments/" + PAYMENT_ID).with(reader()).header("X-Correlation-Id", "support-case-42"))
                .andExpect(header().string("X-Correlation-Id", "support-case-42"))
                .andExpect(jsonPath("$.correlationId").value("support-case-42"));
    }

    @Test
    void replacesACorrelationIdThatCouldForgeLogLines() throws Exception {
        when(payments.find(any(), any())).thenReturn(Optional.empty());
        mvc.perform(get("/payments/" + PAYMENT_ID).with(reader()).header("X-Correlation-Id", "x\r\nERROR forged"))
                .andExpect(header().string("X-Correlation-Id", matchesPattern("[0-9a-f-]{36}")))
                .andExpect(header().string("X-Correlation-Id", not(startsWith("x"))));
    }

    // ---------------------------------------------------------------- outcomes and idempotency answers

    @Test
    void aBookedPaymentIs201AndAReplayIsMarkedAsOne() throws Exception {
        when(payments.submit(any(), any(), any()))
                .thenReturn(new SubmissionResult(201, PAYMENT_ID, "{\"status\":\"BOOKED\"}", true));

        submit(validRequest(), writer())
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", "/payments/" + PAYMENT_ID))
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(content().json("{\"status\":\"BOOKED\"}", true));
    }

    @Test
    void aRejectedPaymentIs422ProblemDetailWithItsLocation() throws Exception {
        String problem = "{\"status\":422,\"code\":\"PAY-422-REJECTED\",\"statusReason\":\"AM04: insufficient funds\"}";
        when(payments.submit(any(), any(), any())).thenReturn(new SubmissionResult(422, PAYMENT_ID, problem, false));

        submit(validRequest(), writer())
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string("Location", "/payments/" + PAYMENT_ID))
                .andExpect(header().doesNotExist("Idempotent-Replayed"))
                .andExpect(jsonPath("$.statusReason").value("AM04: insufficient funds"));
    }

    @Test
    void aKeyStillInProgressIs409WithRetryAfter() throws Exception {
        HttpHeaders retry = new HttpHeaders();
        retry.set(HttpHeaders.RETRY_AFTER, "1");
        when(payments.submit(any(), any(), any())).thenThrow(new ApiProblemException(Problem.REQUEST_IN_PROGRESS,
                "still being processed", Map.of("paymentId", PAYMENT_ID), retry));

        submit(validRequest(), writer())
                .andExpect(status().isConflict())
                .andExpect(header().string("Retry-After", "1"))
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("PAY-409-IN-PROGRESS"))
                .andExpect(jsonPath("$.paymentId").value(PAYMENT_ID.toString()));
    }

    @Test
    void aKeyReusedForAnotherPaymentIs409() throws Exception {
        when(payments.submit(any(), any(), any())).thenThrow(new ApiProblemException(
                Problem.IDEMPOTENCY_KEY_REUSED, "This Idempotency-Key was already used for a different payment."));

        submit(validRequest(), writer())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAY-409-KEY-REUSED"))
                .andExpect(jsonPath("$.correlationId").exists());
    }

    // ---------------------------------------------------------------- helpers

    private ResultActions submit(ObjectNode body, RequestPostProcessor auth) throws Exception {
        return submitRaw(body.toString(), auth);
    }

    private ResultActions submitRaw(String body, RequestPostProcessor auth) throws Exception {
        return mvc.perform(post("/payments").with(auth).header("Idempotency-Key", newKey())
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static String newKey() {
        return UUID.randomUUID().toString();
    }

    private static RequestPostProcessor writer() {
        return jwt().jwt(j -> j.claim("azp", "payments-client"))
                .authorities(new SimpleGrantedAuthority(SecurityConfig.READ), new SimpleGrantedAuthority(SecurityConfig.WRITE));
    }

    private static RequestPostProcessor reader() {
        return jwt().jwt(j -> j.claim("azp", "payments-reader")).authorities(new SimpleGrantedAuthority(SecurityConfig.READ));
    }

    private static PaymentInstruction validInstruction() {
        return new PaymentRequestReader().read(TestData.validRequestJson()).toInstruction();
    }

    private static Payment storedPayment(String clientId, PaymentInstruction instruction) {
        LocalDate today = LocalDate.of(2026, 12, 9);
        return Payment.received(PAYMENT_ID, clientId, instruction, today, today, "test", NOW);
    }

    /** Reads a request body the way the API does, for building test fixtures. */
    private static final class PaymentRequestReader {
        private final com.fasterxml.jackson.databind.ObjectMapper mapper =
                new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();

        PaymentRequest read(String json) {
            try {
                return mapper.readValue(json, PaymentRequest.class);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
