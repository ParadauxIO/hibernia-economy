package io.paradaux.business.guice;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.paradaux.business.internal.model.config.DatabaseConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class DatabaseModuleTest {

    @ParameterizedTest
    @ValueSource(strings = {"abc", "", "33o6", "99999999999"})
    void invalidPortIsReportedByName(String port) {
        DatabaseConfiguration config = mock(DatabaseConfiguration.class);
        when(config.getHost()).thenReturn("localhost");
        when(config.getPort()).thenReturn(port);

        assertThatThrownBy(() -> new DatabaseModule(config).provideDataSource())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("database.port");
    }

    @Test
    void nullPortIsReportedByName() {
        DatabaseConfiguration config = mock(DatabaseConfiguration.class);
        assertThatThrownBy(() -> new DatabaseModule(config).provideDataSource())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("database.port");
    }
}
