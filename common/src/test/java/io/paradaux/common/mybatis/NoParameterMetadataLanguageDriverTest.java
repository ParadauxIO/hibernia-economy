package io.paradaux.common.mybatis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.ParameterMetaData;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.scripting.LanguageDriver;
import org.apache.ibatis.scripting.xmltags.XMLLanguageDriver;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;

class NoParameterMetadataLanguageDriverTest {

    interface Probe {
        @Select("SELECT 1 FROM t WHERE name = #{name} AND amount = #{amount} AND note = #{note}")
        List<Integer> find(Map<String, Object> params);
    }

    private static final Map<String, Object> PARAMS = new HashMap<>();

    static {
        PARAMS.put("name", "acme");
        PARAMS.put("amount", 5L);
        PARAMS.put("note", null);
    }

    @Test
    void annotatedStatementsUseTheDriverWhenItIsTheDefault() {
        MappedStatement statement = statement(NoParameterMetadataLanguageDriver.class);
        assertInstanceOf(NoParameterMetadataLanguageDriver.class, statement.getLang());
    }

    @Test
    void bindsParametersWithoutAskingForMetadata() throws SQLException {
        PreparedStatement ps = mock(PreparedStatement.class);

        bind(NoParameterMetadataLanguageDriver.class, ps);

        verify(ps, never()).getParameterMetaData();
        verify(ps).setString(1, "acme");
        verify(ps).setLong(2, 5L);
        verify(ps).setNull(3, java.sql.Types.OTHER);
    }

    @Test
    void bindsExactlyLikeTheDefaultDriverDoesOnMariaDb() throws SQLException {
        // MariaDB Connector/J: metadata needs a PREPARE round trip, then every type lookup throws.
        PreparedStatement mariaDb = mock(PreparedStatement.class);
        ParameterMetaData metadata = mock(ParameterMetaData.class);
        when(mariaDb.getParameterMetaData()).thenReturn(metadata);
        when(metadata.getParameterType(anyInt()))
                .thenThrow(new SQLException("Getting parameter type metadata are not supported"));
        PreparedStatement direct = mock(PreparedStatement.class);

        bind(XMLLanguageDriver.class, mariaDb);
        bind(NoParameterMetadataLanguageDriver.class, direct);

        // The upstream behaviour this works around: one metadata fetch, then a throwing lookup
        // per parameter. If a MyBatis upgrade changes this, revisit the driver.
        verify(mariaDb, times(1)).getParameterMetaData();
        verify(metadata, times(3)).getParameterType(anyInt());
        assertEquals(bindings(mariaDb), bindings(direct));
    }

    private static void bind(Class<? extends LanguageDriver> driver, PreparedStatement ps) throws SQLException {
        MappedStatement statement = statement(driver);
        statement
                .getLang()
                .createParameterHandler(statement, PARAMS, statement.getBoundSql(PARAMS))
                .setParameters(ps);
    }

    private static MappedStatement statement(Class<? extends LanguageDriver> driver) {
        Configuration configuration = new Configuration();
        configuration.setDefaultScriptingLanguage(driver);
        configuration.addMapper(Probe.class);
        return configuration.getMappedStatement(Probe.class.getName() + ".find");
    }

    /** Every set* call the handler made, in order. */
    private static List<String> bindings(PreparedStatement ps) {
        return mockingDetails(ps).getInvocations().stream()
                .filter(i -> i.getMethod().getName().startsWith("set"))
                .map(i -> i.getMethod().getName() + java.util.Arrays.asList(i.getArguments()))
                .toList();
    }
}
