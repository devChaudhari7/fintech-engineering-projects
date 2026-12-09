package com.example.payments.config;

import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Makes JSON reading strict, on top of the settings in application.yml (unknown fields, duplicate keys
 * and trailing garbage are refused there).
 *
 * <p>By default Jackson quietly turns a JSON number into a Java String: {@code "value": 10.1} would be
 * read as "10.1". For money that is a trap. Many JSON libraries (JavaScript's, for one) hold numbers as
 * binary floating point, so the sender may already have turned 0.1 + 0.2 into 0.30000000000000004 before
 * the request left. The API therefore requires amounts as JSON strings and refuses numbers (and true or
 * false) wherever it expects text, instead of guessing.
 */
@Configuration(proxyBeanMethods = false)
public class JacksonConfig {

    @Bean
    Jackson2ObjectMapperBuilderCustomizer noNumbersOrBooleansAsText() {
        return builder -> builder.postConfigurer(mapper -> mapper.coercionConfigFor(LogicalType.Textual)
                .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail));
    }
}
