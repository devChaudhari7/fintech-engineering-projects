package com.example.payments.validation;

import jakarta.validation.Constraint;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import jakarta.validation.Payload;

import java.lang.annotation.Documented;
import java.lang.annotation.Retention;
import java.lang.annotation.Target;

import static java.lang.annotation.ElementType.FIELD;
import static java.lang.annotation.ElementType.PARAMETER;
import static java.lang.annotation.RetentionPolicy.RUNTIME;

/**
 * Bean Validation constraint: the text is an IBAN (spaces allowed, as in the printed form).
 *
 * <p>A custom constraint is an annotation plus a {@link ConstraintValidator}. Spring runs it for every
 * {@code @Valid} request body, together with the standard ones such as {@code @NotNull}. Null is
 * accepted here on purpose; {@code @NotNull} says whether the field is required. The rules themselves
 * live in {@link Iban}, so the annotation and the domain type can never disagree.
 */
@Documented
@Retention(RUNTIME)
@Target({FIELD, PARAMETER})
@Constraint(validatedBy = ValidIban.Validator.class)
public @interface ValidIban {

    String message() default "not a valid IBAN";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};

    class Validator implements ConstraintValidator<ValidIban, String> {

        @Override
        public boolean isValid(String value, ConstraintValidatorContext context) {
            if (value == null) {
                return true;
            }
            String problem = Iban.problemWith(Iban.compact(value));
            if (problem == null) {
                return true;
            }
            // Replace the generic message with the precise reason (length, country, checksum).
            context.disableDefaultConstraintViolation();
            context.buildConstraintViolationWithTemplate(escape(problem)).addConstraintViolation();
            return false;
        }

        /** Message templates treat { } $ \ as syntax; the reasons are plain text, so escape them. */
        static String escape(String text) {
            return text.replaceAll("([{}$\\\\])", "\\\\$1");
        }
    }
}
