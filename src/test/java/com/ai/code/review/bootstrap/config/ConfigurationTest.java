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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reads {@code application.yml} as a plain YAML file (no Spring context, no
 * database) and asserts the P0 configuration is portable: environment-variable
 * placeholders, a localhost datasource default, no private address, no GitHub.
 */
class ConfigurationTest {

    private Map<String, Object> properties;

    @BeforeEach
    void loadApplicationYaml() throws IOException {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader()
                .load("application", new ClassPathResource("application.yml"));
        properties = new LinkedHashMap<>();
        for (PropertySource<?> source : sources) {
            Map<?, ?> sourceMap = (Map<?, ?>) source.getSource();
            sourceMap.forEach((key, value) ->
                    properties.put(String.valueOf(key), unwrap(value)));
        }
    }

    @Test
    void noHardcodedPrivateAddressRemains() {
        assertTrue(properties.values().stream()
                        .noneMatch(value -> String.valueOf(value).contains("192.168.100.128")),
                "application.yml must not hardcode the private database address");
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
    void githubSettingsAreGone() {
        assertFalse(properties.containsKey("github"), "the github block must be removed");
        assertTrue(properties.keySet().stream().noneMatch(key -> key.startsWith("github.")),
                "no github.* settings may remain");
    }

    private static Object unwrap(Object value) {
        return value instanceof OriginTrackedValue tracked ? tracked.getValue() : value;
    }
}
