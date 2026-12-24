package io.paradaux.chestshop.services.impl;

import javax.annotation.Nullable;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

/**
 * The session a player is in now. A trade's later stages run after the click that started it, and
 * the {@link Player} it was prepared with is the one who clicked: a player who has left and come
 * back since is online again as another {@code Player}, holding another inventory.
 */
final class LiveSession {

    private LiveSession() {}

    /** The player as the server has them now, or {@code null} if they are offline. */
    @Nullable
    static Player of(Player clicked) {
        if (!clicked.isOnline()) {
            return null;
        }
        return Bukkit.getPlayer(clicked.getUniqueId());
    }

    /** Whether {@code clicked} is still in the session they clicked in. */
    @SuppressWarnings("ReferenceEquality") // one session is one Player object; equals() compares ids
    static boolean isCurrent(Player clicked) {
        return of(clicked) == clicked;
    }
}
