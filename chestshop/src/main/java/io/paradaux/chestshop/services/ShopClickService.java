package io.paradaux.chestshop.services;

import org.bukkit.block.Block;
import org.bukkit.block.Sign;
import org.bukkit.entity.Player;
import org.bukkit.event.block.Action;

/**
 * What a click on a shop sign does, decided without a database round-trip on the main thread (PAR-590).
 *
 * <p>Whether the clicker owns the shop, may open it, or is just a customer takes live Treasury and
 * Business reads (firm staff permissions, the firm's account, whether it is closed), so it is answered on
 * a worker. The click handler cannot wait for that to decide whether to cancel the event, so the caller
 * cancels it up front and this service finishes the job once the answer is back: it reopens the sign
 * editor, applies a dye or ink, opens the shop's chest, explains why the click is refused, or starts the
 * trade, exactly as the clicker's role would have decided had it been known at the time.
 */
public interface ShopClickService {

    /**
     * Handle a click on a valid shop sign. Call on the main thread, after cancelling the interaction.
     *
     * <p>Clicks are throttled per player first; the rest of each player's clicks, and each shop's, are then
     * handled strictly in order, so a player's trades reach the trade queue in the order they were clicked.
     */
    void click(Player player, Block block, Sign sign, Action action);

    /**
     * Take the player's per-player click throttle slot, as {@link #click} does first. Other sign
     * interactions that need a ledger read call this before asking for one.
     *
     * @return whether the interaction may go ahead; false when the player clicked too recently
     */
    boolean admit(Player player);
}
