package io.paradaux.common.mybatis;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.sql.ParameterMetaData;
import org.apache.ibatis.executor.parameter.ParameterHandler;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.scripting.defaults.DefaultParameterHandler;
import org.apache.ibatis.scripting.xmltags.XMLLanguageDriver;

/**
 * MyBatis's default language driver, except that parameters are bound without asking the
 * JDBC driver for parameter metadata (PAR-610).
 *
 * <p>For every parameter without an explicit {@code jdbcType}, MyBatis 3.6.0 calls
 * {@code PreparedStatement.getParameterMetaData()} and then
 * {@code ParameterMetaData.getParameterType(i)}. MariaDB Connector/J answers the first with a
 * {@code PREPARE} round trip to the server and always throws from the second. MyBatis catches
 * that exception and carries on with no JDBC type, but only remembers a failure of the first
 * call, so the round trip and the exception repeat for every parameter of every statement.
 *
 * <p>This driver builds MyBatis's own {@link DefaultParameterHandler} and starts it in the
 * "metadata unavailable" state MyBatis falls back to when {@code getParameterMetaData()}
 * fails. Type handlers then resolve exactly as they already did on MariaDB (no JDBC type from
 * metadata), without the round trip or the exception. Only use it where the driver cannot
 * report parameter types; SQLite, for one, can.
 *
 * <p>The handler's private fields are reached through a {@link VarHandle}. If a MyBatis upgrade
 * renames them, loading this class fails with a message saying so; the {@code :common} tests
 * load it against the catalogued MyBatis version, so CI catches that before a release.
 */
public final class NoParameterMetadataLanguageDriver extends XMLLanguageDriver {
    private static final VarHandle PARAM_META_DATA;
    private static final ParameterMetaData UNAVAILABLE;

    static {
        try {
            MethodHandles.Lookup lookup =
                    MethodHandles.privateLookupIn(DefaultParameterHandler.class, MethodHandles.lookup());
            PARAM_META_DATA =
                    lookup.findVarHandle(DefaultParameterHandler.class, "paramMetaData", ParameterMetaData.class);
            UNAVAILABLE = (ParameterMetaData) lookup.findStaticVarHandle(
                            DefaultParameterHandler.class, "NULL_PARAM_METADATA", ParameterMetaData.class)
                    .get();
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(new IllegalStateException(
                    "This MyBatis version no longer has DefaultParameterHandler.paramMetaData/NULL_PARAM_METADATA."
                            + " Check whether it still looks up parameter metadata per parameter (PAR-610);"
                            + " if not, remove NoParameterMetadataLanguageDriver.",
                    e));
        }
    }

    @Override
    public ParameterHandler createParameterHandler(
            MappedStatement mappedStatement, Object parameterObject, BoundSql boundSql) {
        DefaultParameterHandler handler = new DefaultParameterHandler(mappedStatement, parameterObject, boundSql);
        PARAM_META_DATA.set(handler, UNAVAILABLE);
        return handler;
    }
}
