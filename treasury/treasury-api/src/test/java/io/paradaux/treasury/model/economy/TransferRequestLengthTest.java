package io.paradaux.treasury.model.economy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class TransferRequestLengthTest {

    private static TransferRequest request(String message, String pluginSystem) {
        return new TransferRequest(1, 2, BigDecimal.ONE, message, UUID.randomUUID(), null, pluginSystem, null);
    }

    @Test
    void acceptsValuesAtTheColumnLimits() {
        TransferRequest request = request("m".repeat(255), "p".repeat(64));

        assertThat(request.message()).hasSize(255);
        assertThat(request.pluginSystem()).hasSize(64);
    }

    @Test
    void rejectsAMessageOverTheColumnLimit() {
        assertThatThrownBy(() -> request("m".repeat(256), null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("message");
    }

    @Test
    void rejectsAPluginSystemOverTheColumnLimit() {
        assertThatThrownBy(() -> request("ok", "p".repeat(65)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("pluginSystem");
    }
}
