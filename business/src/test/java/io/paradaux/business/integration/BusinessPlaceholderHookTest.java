package io.paradaux.business.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import io.paradaux.business.api.BusinessApi;
import java.util.logging.Logger;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;

class BusinessPlaceholderHookTest {
    @Test
    void registersOnceAndReturnsTheRegisteredExpansionForCleanup() {
        JavaPlugin plugin = plugin();
        BusinessApi api = mock(BusinessApi.class);
        try (var constructions = mockConstruction(BusinessPlaceholderExpansion.class, (expansion, context) -> {
            assertThat(context.arguments()).hasSize(5);
            assertThat(context.arguments().get(0)).isSameAs(api);
            assertThat(context.arguments().get(1)).isEqualTo("2.3.0");
            when(expansion.register()).thenReturn(true);
        })) {
            Runnable cleanup = BusinessPlaceholderHook.register(plugin, api);
            assertThat(constructions.constructed()).hasSize(1);
            BusinessPlaceholderExpansion expansion = constructions.constructed().getFirst();
            verify(expansion).register();
            assertThat(cleanup).isSameAs(expansion);
        }
    }

    @Test
    void failedRegistrationDoesNotUnregisterAnotherExpansion() {
        JavaPlugin plugin = plugin();
        try (var constructions = mockConstruction(BusinessPlaceholderExpansion.class)) {
            BusinessPlaceholderHook.register(plugin, mock(BusinessApi.class)).run();
            verify(constructions.constructed().getFirst()).register();
            verify(constructions.constructed().getFirst(), never()).unregister();
            verify(plugin.getLogger()).warning(anyString());
        }
    }

    @Test
    void cleanupUnregistersTheExpansion() {
        BusinessPlaceholderExpansion expansion = spy(new BusinessPlaceholderExpansion(
                mock(BusinessApi.class), "2.3.0", Runnable::run, () -> false, mock(Logger.class)));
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
