package com.example.payments.api;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;

import java.lang.annotation.Documented;
import java.lang.annotation.Retention;
import java.lang.annotation.Target;

import static java.lang.annotation.ElementType.TYPE;
import static java.lang.annotation.RetentionPolicy.RUNTIME;

/**
 * Class-level constraint on {@link PaymentRequest}: the rules that need more than one field, the
 * configuration or the clock. See {@link PaymentRulesValidator}.
 */
@Documented
@Retention(RUNTIME)
@Target(TYPE)
@Constraint(validatedBy = PaymentRulesValidator.class)
public @interface PaymentRules {

    String message() default "payment rules violated";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
