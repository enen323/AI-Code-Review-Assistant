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
 * Reads each application YAML file separately as plain YAML (no Spring context,
 * no database) and asserts the P0 configuration is portable: environment-variable
 * placeholders, a localhost datasource default, no private-address host, no GitHub.
 */
class ConfigurationTest {

    private static final String APPLICATION = "application.yml";
    private static final String CI = "application-ci.yml";

    /** RFC 1918 private ranges and the link-local range. */
    private static final Pattern PRIVATE_HOST = Pattern.compile(
            "\\b(?:10\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}"
                    + "|172\\.(?:1[6-9]|2\\d|3[01])\\.\\d{1,3}\\.\\d{1,3}"
                    + "|192\\.168\\.\\d{1,3}\\.\\d{1,3}"
                    + "|169\\.254\\.\\d{1,3}\\.\\d{1,3})\\b");

    private Map<String, Map<String, Object>> propertiesByFile;

    @BeforeEach
    void loadApplicationYaml() throws IOException {
        propertiesByFile = new LinkedHashMap<>();
        propertiesByFile.put(APPLICATION, load(APPLICATION));
        propertiesByFile.put(CI, load(CI));
    }

    private static Map<String, Object> load(String resource) throws IOException {
        Map<String, Object> properties = new LinkedHashMap<>();
        List<PropertySource<?>> sources = new YamlPropertySourceLoader()
                .load(resource, new ClassPathResource(resource));
        for (PropertySource<?> source : sources) {
            Map<?, ?> sourceMap = (Map<?, ?>) source.getSource();
            sourceMap.forEach((key, value) ->
                    properties.put(String.valueOf(key), unwrap(value)));
        }
        return properties;
    }

    @Test
    void noPrivateAddressHostRemains() {
        propertiesByFile.forEach((resource, properties) -> {
            for (Map.Entry<String, Object> entry : properties.entrySet()) {
                assertFalse(PRIVATE_HOST.matcher(String.valueOf(entry.getValue())).find(),
                        resource + " must not embed a private host at " + entry.getKey()
                                + ": " + entry.getValue());
            }
        });
    }

    @Test
    void secretsComeFromCiEnvironmentVariableNames() {
        Map<String, Object> application = propertiesByFile.get(APPLICATION);
        assertEquals("${DB_USERNAME:}", application.get("spring.datasource.username"));
        assertEquals("${DB_PASSWORD:}", application.get("spring.datasource.password"));
        assertEquals("${AI_API_KEY:}", application.get("spring.ai.openai.api-key"));
        assertEquals("${AI_BASE_URL:}", application.get("spring.ai.openai.base-url"));
        assertEquals("${GITLAB_BASE_URL:}", application.get("gitlab.base-url"));
        assertEquals("${GITLAB_TOKEN:}", application.get("gitlab.token"));
        assertEquals("${GITLAB_WEBHOOK_SECRET:}", application.get("gitlab.webhook-secret"));
    }

    @Test
    void datasourceUrlDefaultsToLocalhost() {
        assertEquals("${SPRING_DATASOURCE_URL:jdbc:postgresql://localhost:5432/ai_code_review}",
                propertiesByFile.get(APPLICATION).get("spring.datasource.url"));
    }

    @Test
    void ciProfileIsLoadedWithTheSameEnvironmentNames() {
        Map<String, Object> ci = propertiesByFile.get(CI);
        assertEquals(5, ci.get("spring.datasource.hikari.maximum-pool-size"),
                "application-ci.yml must be read as its own file");
        assertEquals("${DB_USERNAME:}", ci.get("spring.datasource.username"));
        assertEquals("${AI_API_KEY:}", ci.get("spring.ai.openai.api-key"));
    }

    @Test
    void githubSettingsAreGone() {
        propertiesByFile.forEach((resource, properties) -> {
            assertFalse(properties.containsKey("github"), resource + " must not contain the github block");
            assertTrue(properties.keySet().stream().noneMatch(key -> key.startsWith("github.")),
                    resource + " must not contain github.* settings");
        });
    }

    private static Object unwrap(Object value) {
        return value instanceof OriginTrackedValue tracked ? tracked.getValue() : value;
    }
}
