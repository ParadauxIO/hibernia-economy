package io.paradaux.treasury.mappers;

import static org.assertj.core.api.Assertions.assertThat;

import io.paradaux.common.mybatis.NoParameterMetadataLanguageDriver;
import io.paradaux.treasury.testsupport.IntegrationTestBase;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import org.apache.ibatis.session.SqlSessionManager;
import org.junit.jupiter.api.Test;

/**
 * Mapper calls through the production {@code DatabaseModule} must not send MariaDB a
 * {@code PREPARE} per statement just to look up parameter types (PAR-610).
 */
class ParameterBindingIT extends IntegrationTestBase {

    @Test
    void productionMappersUseTheMetadataFreeDriver() {
        var configuration = injector.getInstance(SqlSessionManager.class).getConfiguration();
        assertThat(configuration
                        .getMappedStatement(EconomyPlayerMapper.class.getName() + ".findLastLogin")
                        .getLang())
                .isInstanceOf(NoParameterMetadataLanguageDriver.class);
    }

    @Test
    void mapperCallsSendNoMetadataPrepareToTheServer() throws SQLException {
        SqlSessionManager sessions = injector.getInstance(SqlSessionManager.class);
        EconomyPlayerMapper mapper = injector.getInstance(EconomyPlayerMapper.class);
        sessions.startManagedSession();
        try {
            Connection connection = sessions.getConnection();

            // The counter does see a metadata lookup on this driver, so zero below is meaningful.
            long beforeProbe = serverPrepares(connection);
            try (PreparedStatement probe = connection.prepareStatement(
                    "SELECT last_login_epoch FROM economy_players WHERE player_uuid_bin = ?")) {
                probe.getParameterMetaData();
            }
            assertThat(serverPrepares(connection)).isGreaterThan(beforeProbe);

            long before = serverPrepares(connection);
            for (int i = 0; i < 5; i++) {
                assertThat(mapper.findLastLogin(UUID.randomUUID())).isNull();
            }
            assertThat(serverPrepares(connection)).isEqualTo(before);
        } finally {
            sessions.close();
        }
    }

    /** Server-side PREPAREs this connection has sent (COM_QUERY, so not counted itself). */
    private static long serverPrepares(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery("SHOW SESSION STATUS LIKE 'Com_stmt_prepare'")) {
            rows.next();
            return rows.getLong(2);
        }
    }
}
