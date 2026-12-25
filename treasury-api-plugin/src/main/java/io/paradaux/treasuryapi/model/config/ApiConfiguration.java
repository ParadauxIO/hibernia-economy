package io.paradaux.treasuryapi.model.config;

import io.paradaux.hibernia.framework.configurator.annotations.ConfigurationComponent;
import io.paradaux.hibernia.framework.configurator.annotations.ConfigurationValue;
import java.util.function.UnaryOperator;
import lombok.Getter;

@ConfigurationComponent
@Getter
public class ApiConfiguration {

    @ConfigurationValue(path = "api.jwt-secret", defaultValue = "change-me-please-use-a-long-random-secret-key")
    private String jwtSecret;

    /** Environment variable that overrides {@code api.jwt-secret}. */
    public static final String JWT_SECRET_ENV = "TREASURYAPI_JWT_SECRET";

    /**
     * The signing secret in use: {@value #JWT_SECRET_ENV} when set and non-blank, otherwise
     * {@code api.jwt-secret} from config.yml. Every consumer reads the secret through this.
     */
    public String jwtSecret() {
        return jwtSecret(System::getenv);
    }

    String jwtSecret(UnaryOperator<String> env) {
        String fromEnv = env.apply(JWT_SECRET_ENV);
        return fromEnv != null && !fromEnv.isBlank() ? fromEnv.strip() : getJwtSecret();
    }
}
