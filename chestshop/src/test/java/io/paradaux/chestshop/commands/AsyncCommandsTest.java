package io.paradaux.chestshop.commands;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.paradaux.hibernia.framework.commander.annotations.Async;
import java.lang.reflect.Method;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

/**
 * Guards the thread each command route runs on (PAR-586): database-only routes are
 * {@code @Async}; routes touching live Bukkit state or firing Bukkit events stay on the server thread.
 */
class AsyncCommandsTest {

    private static Method route(Class<?> type, String name, Class<?>... params) throws Exception {
        return type.getMethod(name, params);
    }

    @Test
    void databaseOnlyRoutesRunAsync() throws Exception {
        assertTrue(route(ToggleCommand.class, "toggle", Player.class).isAnnotationPresent(Async.class));
        assertTrue(route(MetricsCommand.class, "metrics", CommandSender.class).isAnnotationPresent(Async.class));
    }

    @Test
    void routesWithLiveBukkitStateStayOnServerThread() throws Exception {
        assertFalse(route(FindCommand.class, "heldItem", CommandSender.class).isAnnotationPresent(Async.class));
        assertFalse(
                route(ShopInfoCommand.class, "shopInfo", CommandSender.class).isAnnotationPresent(Async.class));
    }
}
