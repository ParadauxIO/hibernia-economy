package io.paradaux.treasuryapi.model.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ApiConfigurationTest {

    private static ApiConfiguration withConfigSecret(String secret) {
        return new ApiConfiguration() {
            @Override
            public String getJwtSecret() {
                return secret;
            }
        };
    }

    @Test
    void environmentSecretTakesPrecedenceOverConfig() {
        ApiConfiguration cfg = withConfigSecret("from-config");
        assertThat(cfg.jwtSecret(name -> ApiConfiguration.JWT_SECRET_ENV.equals(name) ? " from-env " : null))
                .isEqualTo("from-env");
    }

    @Test
    void blankOrMissingEnvironmentFallsBackToConfig() {
        ApiConfiguration cfg = withConfigSecret("from-config");
        assertThat(cfg.jwtSecret(name -> null)).isEqualTo("from-config");
        assertThat(cfg.jwtSecret(name -> "  ")).isEqualTo("from-config");
    }
}
