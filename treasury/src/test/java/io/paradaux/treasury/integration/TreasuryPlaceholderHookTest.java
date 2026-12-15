package io.paradaux.treasury.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import io.paradaux.treasury.api.BalanceDisplayApi;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;

class TreasuryPlaceholderHookTest {
    @Test
    void registersOnceAndReturnsTheRegisteredExpansionForCleanup() {
        JavaPlugin plugin = plugin();
        BalanceDisplayApi api = mock(BalanceDisplayApi.class);
        try (var constructions = mockConstruction(TreasuryPlaceholderExpansion.class, (expansion, context) -> {
            assertThat(context.arguments()).hasSize(2);
            assertThat(context.arguments().get(0)).isSameAs(api);
            assertThat(context.arguments().get(1)).isEqualTo("2.3.0");
            when(expansion.register()).thenReturn(true);
        })) {
            Runnable cleanup = TreasuryPlaceholderHook.register(plugin, api);
            assertThat(constructions.constructed()).hasSize(1);
            TreasuryPlaceholderExpansion expansion = constructions.constructed().getFirst();
            verify(expansion).register();
            assertThat(cleanup).isSameAs(expansion);
        }
    }

    @Test
    void failedRegistrationDoesNotUnregisterAnotherExpansion() {
        JavaPlugin plugin = plugin();
        try (var constructions = mockConstruction(TreasuryPlaceholderExpansion.class)) {
            TreasuryPlaceholderHook.register(plugin, mock(BalanceDisplayApi.class))
                    .run();
            verify(constructions.constructed().getFirst()).register();
            verify(constructions.constructed().getFirst(), never()).unregister();
            verify(plugin.getLogger()).warning(anyString());
        }
    }

    @Test
    void cleanupUnregistersTheExpansion() {
        TreasuryPlaceholderExpansion expansion =
                spy(new TreasuryPlaceholderExpansion(mock(BalanceDisplayApi.class), "2.3.0"));
        doReturn(true).when(expansion).unregister();
        expansion.run();
        verify(expansion).unregister();
    }

    private static JavaPlugin plugin() {
        JavaPlugin plugin = mock(JavaPlugin.class, RETURNS_DEEP_STUBS);
        when(plugin.getServer().getPluginManager().isPluginEnabled("PlaceholderAPI"))
                .thenReturn(true);
        when(plugin.getPluginMeta().getVersion()).thenReturn("2.3.0");
        return plugin;
    }
}
