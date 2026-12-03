package io.paradaux.chestshop.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;

import com.Acrobot.ChestShop.Events.ItemParseEvent;
import com.Acrobot.ChestShop.Events.ItemStringQueryEvent;
import java.util.function.Supplier;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

/** Compat events raised on the registry worker must be asynchronous; on the server thread they stay sync. */
class CompatEventThreadingTest {

    private static void withBukkit(Server server, boolean primary, Runnable body) {
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getServer).thenReturn(server);
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(primary);
            body.run();
        }
    }

    private static boolean[] flags(Supplier<Boolean> parse, Supplier<Boolean> query) {
        return new boolean[] {parse.get(), query.get()};
    }

    private static boolean[] asyncFlags() {
        return flags(
                () -> new ItemParseEvent("Diamond").isAsynchronous(),
                () -> new ItemStringQueryEvent(mock(ItemStack.class)).isAsynchronous());
    }

    @Test
    void offTheServerThread_eventsAreAsynchronous() {
        withBukkit(mock(Server.class), false, () -> assertThat(asyncFlags()).containsExactly(true, true));
    }

    @Test
    void onTheServerThread_eventsAreSynchronous() {
        withBukkit(mock(Server.class), true, () -> assertThat(asyncFlags()).containsExactly(false, false));
    }

    @Test
    void withoutAServer_eventsAreSynchronous() {
        withBukkit(null, false, () -> assertThat(asyncFlags()).containsExactly(false, false));
    }
}
