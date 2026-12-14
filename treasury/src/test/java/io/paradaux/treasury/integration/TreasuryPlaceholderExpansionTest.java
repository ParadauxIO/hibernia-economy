package io.paradaux.treasury.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import io.paradaux.treasury.api.BalanceDisplayApi;
import java.math.BigDecimal;
import java.util.UUID;
import org.bukkit.OfflinePlayer;
import org.junit.jupiter.api.Test;

class TreasuryPlaceholderExpansionTest {
    @Test
    void formatsTheSharedSnapshotAndHandlesUnknownAndColdRequests() {
        BalanceDisplayApi api = mock(BalanceDisplayApi.class);
        OfflinePlayer player = mock(OfflinePlayer.class);
        UUID uuid = UUID.randomUUID();
        when(player.getUniqueId()).thenReturn(uuid);
        var expansion = new TreasuryPlaceholderExpansion(api, "test");
        assertThat(expansion.onRequest(player, "unknown")).isNull();
        assertThat(expansion.onRequest(null, "balance")).isEmpty();
        verifyNoInteractions(api);
        assertThat(expansion.onRequest(player, "balance")).isEmpty();
        when(api.getCachedBalance(uuid)).thenReturn(new BigDecimal("1234567.895"));
        assertThat(expansion.onRequest(player, "balance")).isEqualTo("1234567.90");
        assertThat(expansion.onRequest(player, "balance_commas")).isEqualTo("1,234,567.90");
        when(api.getCachedBalance(uuid)).thenReturn(BigDecimal.ZERO);
        assertThat(expansion.onRequest(player, "balance")).isEqualTo("0.00");
    }
}
