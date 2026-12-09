package com.example.payments.api;

import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.exc.InvalidFormatException;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.lang.Nullable;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Turns every exception that leaves a controller into an RFC 9457 problem detail.
 *
 * <p>Extending {@link ResponseEntityExceptionHandler} gives problem details for all of Spring MVC's own
 * errors too (wrong method 405, wrong content type 415, unknown URL 404 ...). Two of them are
 * overridden below to say exactly which field is wrong. Every problem then gets a {@code code} and the
 * request's {@code correlationId} in {@link #createResponseEntity}.
 */
@RestControllerAdvice
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    /**
     * One invalid field, in the shape RFC 9457's own example uses: a JSON Pointer to the field and what
     * is wrong with it. The rejected value is NOT echoed back: for an IBAN it is personal data, and
     * problem details tend to end up in logs.
     */
    public record InvalidField(String pointer, String detail) {
    }

    @ExceptionHandler(ApiProblemException.class)
    ResponseEntity<Object> handleApiProblem(ApiProblemException e, WebRequest request) {
        return handleExceptionInternal(e, e.toProblemDetail(), e.headers(), e.problem().status(), request);
    }

    /** Last resort. The client gets no internals, only the correlation id that leads to the stack trace. */
    @ExceptionHandler(Exception.class)
    ResponseEntity<Object> handleUnexpected(Exception e, WebRequest request) {
        log.error("unexpected error while handling {}", request.getDescription(false), e);
        ProblemDetail problem = Problem.INTERNAL_ERROR.toProblemDetail(
                "Something went wrong on our side. Quote the correlationId when you report it.");
        return handleExceptionInternal(e, problem, new HttpHeaders(), HttpStatus.INTERNAL_SERVER_ERROR, request);
    }

    /** Bean Validation failed on the request body: list every invalid field. */
    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException ex,
                                                                  HttpHeaders headers, HttpStatusCode status,
                                                                  WebRequest request) {
        List<InvalidField> errors = ex.getBindingResult().getFieldErrors().stream()
                .map(error -> new InvalidField(pointer(error), error.getDefaultMessage()))
                .distinct()
                .sorted(Comparator.comparing(InvalidField::pointer).thenComparing(InvalidField::detail))
                .toList();
        ProblemDetail problem = Problem.VALIDATION.toProblemDetail(
                errors.size() == 1 ? "1 field is invalid." : errors.size() + " fields are invalid.");
        problem.setProperty("errors", errors);
        return handleExceptionInternal(ex, problem, headers, HttpStatus.BAD_REQUEST, request);
    }

    /** The body is not JSON, or JSON of the wrong shape (unknown field, number where text is expected ...). */
    @Override
    protected ResponseEntity<Object> handleHttpMessageNotReadable(HttpMessageNotReadableException ex,
                                                                  HttpHeaders headers, HttpStatusCode status,
                                                                  WebRequest request) {
        Throwable cause = ex.getCause();
        ProblemDetail problem;
        if (cause instanceof JsonMappingException mapping && !mapping.getPath().isEmpty()) {
            InvalidField field = new InvalidField(pointer(mapping), describe(mapping));
            problem = Problem.MALFORMED_BODY.toProblemDetail("The JSON has a field this API cannot accept.");
            problem.setProperty("errors", List.of(field));
        } else if (cause instanceof JsonParseException parse && parse.getOriginalMessage().startsWith("Duplicate field")) {
            problem = Problem.MALFORMED_BODY.toProblemDetail("The JSON contains the same field twice.");
        } else if (cause instanceof JsonParseException || cause instanceof JsonMappingException) {
            problem = Problem.MALFORMED_BODY.toProblemDetail("The body is not valid JSON.");
        } else {
            problem = Problem.MALFORMED_BODY.toProblemDetail("The request body is missing or unreadable.");
        }
        return handleExceptionInternal(ex, problem, headers, HttpStatus.BAD_REQUEST, request);
    }

    /** Adds the stable code and the correlation id to every problem detail, ours and Spring's. */
    @Override
    protected ResponseEntity<Object> createResponseEntity(@Nullable Object body, HttpHeaders headers,
                                                          HttpStatusCode statusCode, WebRequest request) {
        if (body instanceof ProblemDetail problem) {
            Map<String, Object> properties = problem.getProperties();
            if (properties == null || !properties.containsKey("code")) {
                // Spring's built-in errors (405, 415 ...): a generic code per status.
                problem.setProperty("code", "PAY-" + statusCode.value() + "-HTTP");
            }
            String correlationId = MDC.get(CorrelationIdFilter.MDC_KEY);
            if (correlationId != null) {
                problem.setProperty("correlationId", correlationId);
            }
        }
        return super.createResponseEntity(body, headers, statusCode, request);
    }

    /** "debtor.iban" becomes the JSON Pointer "#/debtor/iban" (RFC 6901). */
    static String pointer(FieldError error) {
        return "#/" + error.getField().replace("[", ".").replace("]", "").replace('.', '/');
    }

    static String pointer(JsonMappingException e) {
        return e.getPath().stream()
                .map(ref -> ref.getFieldName() != null ? ref.getFieldName() : String.valueOf(ref.getIndex()))
                .collect(Collectors.joining("/", "#/", ""));
    }

    /** Short, fixed messages: Jackson's own text names Java classes and repeats the input. */
    private static String describe(JsonMappingException e) {
        if (e instanceof UnrecognizedPropertyException) {
            return "unknown field: this API accepts only the documented fields";
        }
        if (e instanceof MismatchedInputException mismatch) {
            Class<?> target = mismatch.getTargetType();
            if (target == String.class) {
                return "must be a JSON string (amounts too: \"125.50\", not 125.50)";
            }
            if (target == LocalDate.class) {
                return "must be a date written as YYYY-MM-DD";
            }
            if (e instanceof InvalidFormatException) {
                return "has an invalid value";
            }
            return target != null && target.isRecord() ? "must be a JSON object" : "has the wrong JSON type";
        }
        return "cannot be read";
    }
}
