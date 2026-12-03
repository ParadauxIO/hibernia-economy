package com.Acrobot.ChestShop.Events;

import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/**
 * Compatibility event for the installed ChestShop 3/4 add-ons. Shop registration resolves items
 * on a worker (PAR-586), so the event is asynchronous when raised off the server thread, as Paper
 * requires; the installed listeners (Utilities aliases) only read their alias tables and items.
 */
public class ItemStringQueryEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }

    private final org.bukkit.inventory.ItemStack item;
    private String itemString;

    public ItemStringQueryEvent(org.bukkit.inventory.ItemStack value) {
        // Off the server thread (registry worker) the event must be async; no server in unit tests.
        super(org.bukkit.Bukkit.getServer() != null && !org.bukkit.Bukkit.isPrimaryThread());
        this.item = value;
    }

    public org.bukkit.inventory.ItemStack getItem() {
        return item;
    }

    public String getItemString() {
        return itemString;
    }

    public void setItemString(String value) {
        this.itemString = value;
    }
}
