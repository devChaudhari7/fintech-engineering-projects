package com.example.payments.api;

import com.example.payments.processing.PaymentService;
import com.example.payments.processing.SubmissionResult;
import jakarta.validation.Valid;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The HTTP edge of the service. It only translates: HTTP in (token, header, JSON) to a service call,
 * and the result back to HTTP. No business rule lives here, so the rules can be tested without HTTP.
 */
@RestController
@RequestMapping("/payments")
public class PaymentController {

    public static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";
    public static final String IDEMPOTENT_REPLAYED_HEADER = "Idempotent-Replayed";

    /**
     * 8 to 64 characters, letters, digits and . _ : -. A UUID (36 characters) is the usual choice. The
     * minimum length catches clients that send a counter or "1", which would collide with their own
     * earlier payments.
     */
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9._:-]{8,64}");

    private final PaymentService payments;

    public PaymentController(PaymentService payments) {
        this.payments = payments;
    }

    /**
     * 201 BOOKED, 202 accepted but not booked yet (VALIDATED or RECEIVED), 422 REJECTED as a problem
     * detail. Every one of them carries Location: the payment exists, even when it was rejected.
     */
    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> submit(@AuthenticationPrincipal Jwt token,
                                         @RequestHeader(name = IDEMPOTENCY_KEY_HEADER, required = false)
                                         String idempotencyKey,
                                         @Valid @RequestBody PaymentRequest request) {
        requireValidKey(idempotencyKey);
        SubmissionResult result = payments.submit(clientId(token), idempotencyKey, request.toInstruction());
        // The service rendered the body and stored it with the key; it goes out byte for byte, so a replay
        // is identical to the first answer.
        ResponseEntity.BodyBuilder response = ResponseEntity.status(result.status())
                // A relative Location ("/payments/{id}") is valid HTTP and stays correct behind any proxy.
                .location(URI.create("/payments/" + result.paymentId()))
                .contentType(result.isProblem() ? MediaType.APPLICATION_PROBLEM_JSON : MediaType.APPLICATION_JSON);
        if (result.replayed()) {
            // Tells the client (and whoever reads its logs) that this request created nothing new.
            response.header(IDEMPOTENT_REPLAYED_HEADER, "true");
        }
        return response.body(result.body());
    }

    @GetMapping("/{id}")
    public PaymentResponse get(@AuthenticationPrincipal Jwt token, @PathVariable String id) {
        return payments.find(clientId(token), parseId(id))
                .map(PaymentResponse::from)
                .orElseThrow(PaymentController::notFound);
    }

    /** The OAuth2 client that asked for the token ("authorized party"). Payments belong to it. */
    static String clientId(Jwt token) {
        return token.getClaimAsString("azp");
    }

    private static void requireValidKey(String key) {
        if (key == null || key.isBlank()) {
            throw new ApiProblemException(Problem.IDEMPOTENCY_KEY_INVALID,
                    "POST /payments needs an Idempotency-Key header (a UUID is a good choice), so that a retry "
                            + "after a timeout cannot create the payment twice.");
        }
        if (!IDEMPOTENCY_KEY.matcher(key).matches()) {
            throw new ApiProblemException(Problem.IDEMPOTENCY_KEY_INVALID,
                    "Idempotency-Key must be 8 to 64 characters: letters, digits, '.', '_', ':' or '-'.");
        }
    }

    /** A malformed id cannot belong to any payment: same answer as an unknown one. */
    private static UUID parseId(String id) {
        try {
            return UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            throw notFound();
        }
    }

    private static ApiProblemException notFound() {
        return new ApiProblemException(Problem.PAYMENT_NOT_FOUND, "No payment with this id exists for this client.");
    }
}
