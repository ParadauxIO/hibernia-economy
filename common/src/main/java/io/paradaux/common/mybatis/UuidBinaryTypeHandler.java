package io.paradaux.common.mybatis;

import io.paradaux.common.UuidBin;
import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;
import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;
import org.apache.ibatis.type.MappedJdbcTypes;
import org.apache.ibatis.type.MappedTypes;
import org.jetbrains.annotations.Nullable;

/**
 * Maps a Java {@link UUID} to a MariaDB {@code BINARY(16)} column (ADT-299).
 * The byte layout is {@link UuidBin}'s, so every module that reads or writes
 * the account and player columns agrees on one encoding. Register it with
 * {@code addTypeHandlerClass} (plugins) or as a Spring bean (REST API).
 */
@MappedJdbcTypes(JdbcType.BINARY)
@MappedTypes(UUID.class)
public class UuidBinaryTypeHandler extends BaseTypeHandler<UUID> {

    @Override
    public void setNonNullParameter(PreparedStatement ps, int i, UUID parameter, @Nullable JdbcType jdbcType)
            throws SQLException {
        ps.setBytes(i, UuidBin.toBytes(parameter));
    }

    @Override
    public @Nullable UUID getNullableResult(ResultSet rs, String columnName) throws SQLException {
        return UuidBin.fromBytes(rs.getBytes(columnName));
    }

    @Override
    public @Nullable UUID getNullableResult(ResultSet rs, int columnIndex) throws SQLException {
        return UuidBin.fromBytes(rs.getBytes(columnIndex));
    }

    @Override
    public @Nullable UUID getNullableResult(CallableStatement cs, int columnIndex) throws SQLException {
        return UuidBin.fromBytes(cs.getBytes(columnIndex));
    }
}
