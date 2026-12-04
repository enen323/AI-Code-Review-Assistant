package com.ai.code.review.bootstrap.config;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.origin.OriginTrackedValue;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reads {@code application.yml} and {@code application-ci.yml} as plain YAML
 * files (no Spring context, no database) and asserts the P0 configuration is
 * portable: environment-variable placeholders, a localhost datasource default,
 * no private-address host, no GitHub.
 */
class ConfigurationTest {

    /** RFC 1918 private ranges and the link-local range. */
    private static final Pattern PRIVATE_HOST = Pattern.compile(
            "\\b(?:10\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}"
                    + "|172\\.(?:1[6-9]|2\\d|3[01])\\.\\d{1,3}\\.\\d{1,3}"
                    + "|192\\.168\\.\\d{1,3}\\.\\d{1,3}"
                    + "|169\\.254\\.\\d{1,3}\\.\\d{1,3})\\b");

    private Map<String, Object> properties;

    @BeforeEach
    void loadApplicationYaml() throws IOException {
        properties = new LinkedHashMap<>();
        load("application.yml");
        load("application-ci.yml");
    }

    private void load(String resource) throws IOException {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader()
                .load(resource, new ClassPathResource(resource));
        for (PropertySource<?> source : sources) {
            Map<?, ?> sourceMap = (Map<?, ?>) source.getSource();
            sourceMap.forEach((key, value) ->
                    properties.put(String.valueOf(key), unwrap(value)));
        }
    }

    @Test
    void noPrivateAddressHostRemains() {
        for (Map.Entry<String, Object> entry : properties.entrySet()) {
            assertFalse(PRIVATE_HOST.matcher(String.valueOf(entry.getValue())).find(),
                    resource() + " must not embed a private host at " + entry.getKey()
                            + ": " + entry.getValue());
        }
    }

    @Test
    void secretsComeFromCiEnvironmentVariableNames() {
        assertEquals("${DB_USERNAME:}", properties.get("spring.datasource.username"));
        assertEquals("${DB_PASSWORD:}", properties.get("spring.datasource.password"));
        assertEquals("${AI_API_KEY:}", properties.get("spring.ai.openai.api-key"));
        assertEquals("${AI_BASE_URL:}", properties.get("spring.ai.openai.base-url"));
        assertEquals("${GITLAB_BASE_URL:}", properties.get("gitlab.base-url"));
        assertEquals("${GITLAB_TOKEN:}", properties.get("gitlab.token"));
        assertEquals("${GITLAB_WEBHOOK_SECRET:}", properties.get("gitlab.webhook-secret"));
    }

    @Test
    void datasourceUrlDefaultsToLocalhost() {
        assertEquals("${SPRING_DATASOURCE_URL:jdbc:postgresql://localhost:5432/ai_code_review}",
                properties.get("spring.datasource.url"));
    }

    @Test
    void ciProfileIsLoadedWithTheSameEnvironmentNames() {
        assertEquals(5, properties.get("spring.datasource.hikari.maximum-pool-size"),
                "application-ci.yml must contribute the CI-specific datasource settings");
        assertEquals("${DB_USERNAME:}", properties.get("spring.datasource.username"));
        assertEquals("${AI_API_KEY:}", properties.get("spring.ai.openai.api-key"));
    }

    @Test
    void githubSettingsAreGone() {
        assertFalse(properties.containsKey("github"), "the github block must be removed");
        assertTrue(properties.keySet().stream().noneMatch(key -> key.startsWith("github.")),
                "no github.* settings may remain");
    }

    private static String resource() {
        return "application.yml and application-ci.yml";
    }

    private static Object unwrap(Object value) {
        return value instanceof OriginTrackedValue tracked ? tracked.getValue() : value;
    }
}
