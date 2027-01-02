package io.paradaux.treasuryrestapi.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.common.DataSourceProvider;
import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySourcesPropertyResolver;
import org.springframework.core.io.FileSystemResource;

/**
 * The application must connect with the same session settings as the plugins. Reads the files
 * under src/main directly, because the test application.yaml hides the real one.
 */
class ConnectionInitSqlTest {

    @ParameterizedTest
    @ValueSource(strings = {"application", "application-prod", "application-uat"})
    void everyProfileUsesThePluginsConnectionSettings(String profile) throws IOException {
        MutablePropertySources sources = new MutablePropertySources();
        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
        // The profile's own file wins over application.yaml, as in Spring Boot.
        for (String file : new LinkedHashSet<>(List.of(profile, "application"))) {
            loader.load(file, new FileSystemResource("src/main/resources/" + file + ".yaml"))
                    .forEach(sources::addLast);
        }

        assertThat(new PropertySourcesPropertyResolver(sources)
                        .getProperty("spring.datasource.hikari.connection-init-sql"))
                .isEqualTo(DataSourceProvider.CONNECTION_INIT_SQL);
    }
}
