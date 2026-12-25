package io.paradaux.common.mybatis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.paradaux.common.UuidBin;
import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.UUID;
import org.apache.ibatis.type.JdbcType;
import org.junit.jupiter.api.Test;

class UuidBinaryTypeHandlerTest {

    private static final UUID ID = UUID.fromString("00112233-4455-6677-8899-aabbccddeeff");

    private final UuidBinaryTypeHandler handler = new UuidBinaryTypeHandler();

    @Test
    void bindsTheBigEndianBytes() throws Exception {
        PreparedStatement ps = mock(PreparedStatement.class);
        handler.setNonNullParameter(ps, 3, ID, JdbcType.BINARY);
        verify(ps).setBytes(3, UuidBin.toBytes(ID));
    }

    @Test
    void readsByNameIndexAndCallable() throws Exception {
        byte[] bytes = UuidBin.toBytes(ID);
        ResultSet rs = mock(ResultSet.class);
        when(rs.getBytes("id")).thenReturn(bytes);
        when(rs.getBytes(2)).thenReturn(bytes);
        CallableStatement cs = mock(CallableStatement.class);
        when(cs.getBytes(1)).thenReturn(bytes);

        assertEquals(ID, handler.getNullableResult(rs, "id"));
        assertEquals(ID, handler.getNullableResult(rs, 2));
        assertEquals(ID, handler.getNullableResult(cs, 1));
    }

    @Test
    void nullColumnReadsAsNull() throws Exception {
        ResultSet rs = mock(ResultSet.class);
        assertNull(handler.getNullableResult(rs, "id"));
        assertNull(handler.getNullableResult(rs, 1));
        assertNull(handler.getNullableResult(mock(CallableStatement.class), 1));
    }
}
