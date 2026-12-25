package io.paradaux.hibernia.testsupport.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class DisposableDatabaseTest {

    @ParameterizedTest
    @ValueSource(
            strings = {
                "jdbc:mariadb://127.0.0.1:3306/treasury_test?sslMode=disable",
                "jdbc:mariadb://localhost/economy_test",
                "jdbc:mysql://127.0.0.1:33617/adt290_test_db?x=y",
                "jdbc:mariadb://[::1]:3306/Business_Test"
            })
    void acceptsATestSchemaOnThisMachine(String url) {
        assertNull(DisposableDatabase.refusal(url));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "jdbc:mariadb://127.0.0.1:3306/economy?sslMode=disable",
                "jdbc:mariadb://db.internal:3306/economy_test",
                "jdbc:mariadb://10.0.0.5/economy_test",
                "jdbc:mariadb://127.0.0.1:3306/",
                "jdbc:mariadb://127.0.0.1:3306",
                "jdbc:postgresql://127.0.0.1/economy_test",
                "not a url",
                ""
            })
    void refusesAnythingElse(String url) {
        assertNotNull(DisposableDatabase.refusal(url));
    }

    @Test
    void refusesWhenThereIsNoUrl() {
        assertNotNull(DisposableDatabase.refusal(null));
    }

    @Test
    void requireThrowsForARefusedUrl() {
        IllegalStateException e = assertThrows(
                IllegalStateException.class, () -> DisposableDatabase.require("jdbc:mariadb://127.0.0.1:3306/economy"));
        assertEquals(
                "Refusing to use an external test database: schema 'economy' does not contain 'test'", e.getMessage());
    }

    @Test
    void schemaRefusalFailsClosedOnNull() {
        assertNotNull(DisposableDatabase.schemaRefusal(null));
        assertNull(DisposableDatabase.schemaRefusal("economy_TEST"));
    }
}
